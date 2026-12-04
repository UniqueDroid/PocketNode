package com.pocketnode.server.engine.litert

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.BackendLoadException
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * Backend based on Google LiteRT-LM. Tries the requested tier (NPU → GPU → CPU) and falls back to the next one on failure,
 * except for strict loading used by measurements.
 * All calls into the engine run on [dispatcher], never on the caller's thread.
 */
class LiteRtLmBackend(
    private val runtime: LiteRtRuntime = RealLiteRtRuntime,
    private val cacheDir: String? = null,
    private val maxTokens: Int? = null,
    /** Directory with the vendor's NPU libraries. The NPU only counts as supported when this is set. */
    private val npuLibraryDir: String? = null,
    private val log: ServerLog = ServerLog.Stderr,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    /**
     * Setting "Reuse conversation", read per request. On: a conversation that ended naturally is kept, and the next
     * request whose history equals its content only sends the new message. Off: a new conversation per request.
     */
    private val conversationReuse: () -> Boolean = { true },
) : InferenceBackend {
    override val name: String = "LiteRT-LM"
    override val supported: Set<Accelerator> =
        if (npuLibraryDir != null) setOf(Accelerator.CPU, Accelerator.GPU, Accelerator.NPU) else setOf(Accelerator.CPU, Accelerator.GPU)

    /** maxTokens is passed to the engine as maxOutputToken. */
    override val enforcesMaxTokens: Boolean = true

    @Volatile
    private var session: LiteRtSession? = null

    /** Id of the loaded model, for log lines. */
    @Volatile
    private var modelId: String? = null

    /** The conversation kept after the last request, at most one. Only touched on [dispatcher]. */
    private var kept: KeptConversation? = null

    /** The last request's conversation was dropped because it did not end naturally. Only touched on [dispatcher]. */
    private var previousUnfinished = false

    /** [owner] identifies the request that kept it. */
    private class KeptConversation(val conversation: LiteRtConversation, val content: KeptContent, val owner: Any)

    /** A conversation ready to take [message]; [keptTokens] tokens of it were already there (0 for a fresh one). */
    private class Started(val conversation: LiteRtConversation, val message: LiteRtMessageSpec, val keptTokens: Int, val reused: Boolean)

    /**
     * Closes the loaded engine (and with it the kept conversation) before opening the new one: this is the only place
     * where [options] reach an engine, so an option change can never meet a conversation of the old engine.
     */
    override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel =
        withContext(dispatcher) {
            closeSession()
            val order = when {
                // For measurements: exactly this accelerator, otherwise an error.
                strict -> listOf(preferred)
                preferred == Accelerator.CPU -> listOf(Accelerator.CPU)
                preferred == Accelerator.NPU && npuLibraryDir != null -> listOf(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU)
                else -> listOf(Accelerator.GPU, Accelerator.CPU)
            }
            var lastError: Throwable? = null
            for (accelerator in order) {
                try {
                    val opened = runtime.open(model.path, accelerator, cpuThreads, cacheDir, maxTokens, npuLibraryDir, log, options)
                    session = opened
                    modelId = model.id
                    log.log(ServerLog.Level.INFO, "Model '${model.id}' loaded on $accelerator${optionsText(options)}", null)
                    return@withContext LoadedModel(model.id, accelerator, opened.contextTokens)
                } catch (e: Throwable) {
                    lastError = e
                    if (accelerator != order.last()) {
                        log.log(ServerLog.Level.WARN, "$accelerator not usable for '${model.id}', trying the next tier", e)
                    }
                }
            }
            // A single-entry order (strict, or CPU preferred) means nothing else was tried, so "either" would be wrong.
            throw if (order.size == 1) BackendLoadException(model.id, order.single(), strict = true, cause = lastError)
            else BackendLoadException(model.id, order.last(), strict = false, cause = lastError)
        }

    override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
        val ticket = Any()
        // Set when Done reaches this point: every token before it was taken by the collector, nothing was cut.
        var finished = false
        try {
            generateOnEngine(request, ticket).flowOn(dispatcher).collect { event ->
                if (event is GenerationEvent.Done) finished = true
                emit(event)
            }
        } finally {
            // A collector that stopped early (stop sequence, client gone, abort) got less than the engine generated:
            // the kept conversation no longer matches what the client will send back.
            if (!finished) withContext(NonCancellable + dispatcher) { dropKept(ticket) }
        }
    }

    private fun generateOnEngine(request: GenerationRequest, ticket: Any): Flow<GenerationEvent> = flow {
        val active = session ?: throw IllegalStateException("No model loaded")
        val model = modelId ?: "?"
        var plan = request.toConversationPlan(onWarning = { log.log(ServerLog.Level.WARN, "Model '$model': $it", null) })
        val reuse = conversationReuse()
        var usage: Usage? = null
        var chunks = 0
        var outputs = 0
        val text = StringBuilder()
        val calls = mutableListOf<ToolCall>()
        var brokenOff = false
        // The answer came from the retry without tools: its conversation is closed, never kept.
        var retriedWithoutTools = false
        // The conversation of the current attempt until it is kept or closed.
        var current: Started? = null
        suspend fun run(plan: ConversationPlan, allowReuse: Boolean, logDecision: Boolean) {
            val started = startConversation(active, plan, allowReuse, logDecision)
            current = started
            try {
                started.conversation.send(started.message, plan.toolChoice) { prompt, completion ->
                    // prompt_tokens is the whole prompt: what the kept conversation held plus what was read now.
                    if (prompt != null && completion != null) usage = Usage(started.keptTokens + prompt, completion)
                }.collect { output ->
                    outputs++
                    when (output) {
                        is SessionOutput.Text -> {
                            chunks++
                            text.append(output.text)
                            emit(GenerationEvent.Token(output.text))
                        }
                        is SessionOutput.ToolCalls -> calls += output.calls
                    }
                }
            } catch (e: Throwable) {
                current = null
                runCatching { started.conversation.close() }
                // The engine can refuse to continue a conversation although the context has room, e.g. LiteRT-LM
                // needs a whole prefill work group of free KV entries (1024 for granite-350m). Nothing went out yet,
                // so the request reads the full history in a new conversation instead.
                if (started.reused && outputs == 0 && e !is CancellationException && e !is ToolsRejectedException) {
                    log.log(ServerLog.Level.WARN, "Model '$model': conversation reuse refused by the engine (${e.message}); reading the full history again", e)
                    return run(plan, allowReuse = false, logDecision = false)
                }
                throw e
            }
        }
        val reason = try {
            try {
                run(plan, allowReuse = reuse, logDecision = true)
            } catch (e: ToolsRejectedException) {
                if (outputs > 0) {
                    // Output already reached the client: a second answer cannot be appended. The answer ends with
                    // what was streamed instead of breaking off with an error.
                    log.log(ServerLog.Level.WARN, "Model '$model' failed on the tools (${e.message}); ending the answer with the output so far", e.cause)
                    brokenOff = true
                } else {
                    log.log(ServerLog.Level.WARN, "Model '$model' rejected the tools (${e.message}); answering without tools", e.cause)
                    plan = plan.withoutTools(seed = Random.nextInt(1, Int.MAX_VALUE))
                    retriedWithoutTools = true
                    // Always a new conversation (the failed attempt's one is closed already); the request was logged.
                    run(plan, allowReuse = false, logDecision = false)
                }
            }
            val produced = usage?.completionTokens ?: chunks
            val limit = plan.maxOutputTokens
            val reason = when {
                calls.isNotEmpty() && plan.tools.isNotEmpty() -> FinishReason.TOOL_CALLS
                !brokenOff && limit != null && produced >= limit -> FinishReason.LENGTH
                else -> FinishReason.STOP
            }
            current?.let { finished ->
                current = null
                // Kept only after a natural end: not cut at max tokens, no calls dropped (the client never sees them),
                // and not the retry without tools (its settings differ from what the client asked for).
                val natural = reason != FinishReason.LENGTH && (calls.isEmpty() || plan.tools.isNotEmpty())
                if (reuse && natural && !retriedWithoutTools) {
                    val reply = LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, text.toString(), toolCalls = calls.map { it.toToolCallSpec() })
                    val content = KeptContent(plan.reuseKey(), plan.history + plan.last.toMessageSpec() + reply)
                    kept = KeptConversation(finished.conversation, content, ticket)
                } else {
                    runCatching { finished.conversation.close() }
                    // The retry did finish; it is just not kept.
                    if (reuse && !retriedWithoutTools) previousUnfinished = true
                }
            }
            if (brokenOff && reuse) previousUnfinished = true
            reason
        } catch (e: Throwable) {
            current?.let { runCatching { it.conversation.close() } }
            if (reuse) previousUnfinished = true
            throw e
        }
        if (reason == FinishReason.TOOL_CALLS) {
            emit(GenerationEvent.ToolCalls(calls.toList()))
            emit(GenerationEvent.Done(FinishReason.TOOL_CALLS, usage))
            return@flow
        }
        if (calls.isNotEmpty()) {
            // No tools were offered ('none' or the fallback), so the calls cannot be answered by the client.
            log.log(ServerLog.Level.WARN, "Model '$model' returned ${calls.size} tool call(s) although no tools were offered; dropped", null)
        }
        emit(GenerationEvent.Done(reason, usage))
    }

    /**
     * Takes the kept conversation if [plan] continues it, otherwise closes it and opens a new one.
     * [logDecision] is false for the retry without tools: one log line per request.
     */
    private fun startConversation(active: LiteRtSession, plan: ConversationPlan, allowReuse: Boolean, logDecision: Boolean): Started {
        val previous = kept
        kept = null
        val unfinished = previousUnfinished
        previousUnfinished = false
        var decision = decideReuse(previous?.content, plan, allowReuse)
        var keptTokens = 0
        if (decision is ReuseDecision.Reuse) {
            val tokens = previous!!.conversation.tokenCount()
            val room = active.contextTokens
            when {
                tokens == null -> decision = ReuseDecision.Fresh(FreshReason.TOKEN_COUNT_UNKNOWN)
                room > 0 && tokens + estimateTokens(plan.last) + (plan.maxOutputTokens ?: 0) > room ->
                    decision = ReuseDecision.Fresh(FreshReason.CONTEXT_FULL)
                else -> keptTokens = tokens
            }
        }
        if (decision == ReuseDecision.Fresh(FreshReason.FIRST_REQUEST) && unfinished) {
            decision = ReuseDecision.Fresh(FreshReason.PREVIOUS_UNFINISHED)
        }
        return when (decision) {
            is ReuseDecision.Reuse -> {
                if (logDecision) log.log(ServerLog.Level.INFO, "Conversation reused: $keptTokens history tokens not read again", null)
                Started(previous!!.conversation, decision.newMessage.toMessageSpec(), keptTokens, reused = true)
            }
            is ReuseDecision.Fresh -> {
                // Close first: never two conversations (two KV caches) alive at once.
                previous?.let { runCatching { it.conversation.close() } }
                if (logDecision) log.log(ServerLog.Level.INFO, "Conversation started fresh (${decision.reason.text})", null)
                Started(active.openConversation(plan), plan.last.toMessageSpec(), 0, reused = false)
            }
        }
    }

    /** Closes the kept conversation if the request [owner] kept it. Only on [dispatcher]. */
    private fun dropKept(owner: Any) {
        val current = kept ?: return
        if (current.owner !== owner) return
        kept = null
        previousUnfinished = true
        runCatching { current.conversation.close() }
    }

    override suspend fun unload() = withContext(dispatcher) { closeSession() }

    private fun closeSession() {
        kept?.let { runCatching { it.conversation.close() } }
        kept = null
        previousUnfinished = false
        session?.let { runCatching { it.close() } }
        session = null
        modelId = null
    }
}

/** " with speculative decoding, YNNPACK" for the load log line, empty without options. */
private fun optionsText(options: EngineOptions): String {
    val names = listOfNotNull("speculative decoding".takeIf { options.speculativeDecoding }, "YNNPACK".takeIf { options.ynnpack })
    return if (names.isEmpty()) "" else " with ${names.joinToString(", ")}"
}
