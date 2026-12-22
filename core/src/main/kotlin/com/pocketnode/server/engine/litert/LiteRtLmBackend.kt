package com.pocketnode.server.engine.litert

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.BackendLoadException
import com.pocketnode.server.engine.CONTEXT_SIZES
import com.pocketnode.server.engine.DEFAULT_CONTEXT_TOKENS
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.engine.ModelCapabilities
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.Usage
import com.pocketnode.server.engine.stepDown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Backend based on Google LiteRT-LM. Tries the requested tier (NPU → GPU → CPU) and falls back to the next one on failure,
 * except for strict loading used by measurements.
 * All calls into the engine run on [dispatcher], never on the caller's thread.
 */
class LiteRtLmBackend(
    private val runtime: LiteRtRuntime = RealLiteRtRuntime,
    private val cacheDir: String? = null,
    /** Directory with the vendor's NPU libraries. The NPU only counts as supported when this is set. */
    private val npuLibraryDir: String? = null,
    private val log: ServerLog = ServerLog.Stderr,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    /**
     * Setting "Reuse conversation", read per request. On: a conversation that ended naturally is kept, and the next
     * request whose history equals its content only sends the new message. Off: a new conversation per request.
     */
    private val conversationReuse: () -> Boolean = { true },
    /**
     * Setting "Context size", read per load. Applies to models with a dynamic context only; if the engine does not start
     * with it, smaller sizes from [CONTEXT_SIZES] are tried on the same accelerator first.
     */
    private val contextTokens: () -> Int = { DEFAULT_CONTEXT_TOKENS },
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

    /** The loaded session was opened with the vision backend: its conversations take images. */
    @Volatile
    private var sessionVision = false

    /** What each model file can do, by path, size and modification time: a replaced file is read again. */
    private val capabilityCache = ConcurrentHashMap<CapabilityKey, ModelCapabilities>()

    private data class CapabilityKey(val path: String, val size: Long, val lastModified: Long)

    /** The conversation kept after the last request that was not a side request, at most one. Only touched on [dispatcher]. */
    private var kept: KeptConversation? = null

    /**
     * Why the last request's conversation was not kept although reuse was on ([FreshReason.PREVIOUS_UNFINISHED] or
     * [FreshReason.PREVIOUS_REASONING]); `null` if it was kept or nothing happened. Only touched on [dispatcher].
     */
    private var previousNotKept: FreshReason? = null

    /**
     * The engine refused to continue a kept conversation of the loaded session. It does so again on every later turn
     * (seen with granite-350m), so nothing is kept until the next load. Only touched on [dispatcher].
     */
    private var reuseRefused = false

    /**
     * The engine could not apply the loaded model's chat template: every conversation uses [chatMlFallbackTemplate]
     * until the next load. Only touched on [dispatcher].
     */
    private var templateFallback = false

    /** Path of the loaded model file. Only touched on [dispatcher]. */
    private var modelPath: String? = null

    /** Context size in use, 0 if unknown. Lowered when the engine turns out to take less. Only touched on [dispatcher]. */
    private var contextLimit = 0

    /** Cached per load by [toolsAsText]. Only touched on [dispatcher]. */
    private var toolsAsText: Boolean? = null

    /** [owner] identifies the request that kept it. */
    private class KeptConversation(val conversation: LiteRtConversation, val content: KeptContent, val owner: Any)

    /** A conversation ready to take [message]; [keptTokens] tokens of it were already there (0 for a fresh one). */
    private class Started(val conversation: LiteRtConversation, val message: LiteRtMessageSpec, val keptTokens: Int, val reused: Boolean)

    /** Errors that are about the request or the template: another conversation would not help. */
    private fun handledElsewhere(e: Throwable) = e is ToolsRejectedException || e is TemplateRejectedException ||
        e is EngineException.ImageUnreadable || e is EngineException.ImagesNotSupported

    /**
     * Closes the loaded engine (and with it the kept conversation) before opening the new one: this is the only place
     * where [options] reach an engine, so an option change can never meet a conversation of the old engine.
     * A serving load (not [strict]) whose [options] fail on every tier is tried once more without options, so a stale
     * profile cannot keep a model from loading. Strict loads are measurements: they must see the failure.
     */
    override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel =
        withContext(dispatcher) {
            closeSession()
            try {
                loadTiers(model, preferred, cpuThreads, strict, options)
            } catch (e: BackendLoadException) {
                // A cancelled load is not retried; measurements (strict) must see the failure.
                if (strict || !options.any || e.cause is CancellationException) throw e
                log.log(ServerLog.Level.WARN, "Model '${model.id}' could not be loaded${optionsText(options)}; trying again without engine options", e.cause)
                try {
                    loadTiers(model, preferred, cpuThreads, strict = false, options = EngineOptions())
                } catch (plain: BackendLoadException) {
                    plain.addSuppressed(e)
                    throw plain
                }
            }
        }

    /**
     * Reads the model file's input modalities once per file version (path, size, modification time). A file that cannot
     * be read counts as without vision; that is logged once per file version.
     */
    override fun capabilities(model: ModelFile): ModelCapabilities {
        val file = File(model.path)
        val key = CapabilityKey(model.path, file.length(), file.lastModified())
        return capabilityCache.computeIfAbsent(key) {
            try {
                ModelCapabilities(vision = runtime.hasVision(model.path))
            } catch (e: Throwable) {
                log.log(ServerLog.Level.WARN, "Could not read what model '${model.id}' supports; treating it as text-only", e)
                ModelCapabilities()
            }
        }
    }

    /**
     * Opens [model] on [accelerator] with a context of [context] tokens (`null`: the model file's), with the vision
     * backend if [vision]. With [stepping] each open that fails is tried again with the next smaller context (WARN per
     * step), first with the vision backend; only when that fails even at the smallest size, the model is used text-only
     * (WARN), again starting at [context]. If it does not start at all, the vision error is thrown. Returns the session
     * and whether it reads images.
     */
    private fun openSession(
        model: ModelFile,
        accelerator: Accelerator,
        cpuThreads: Int,
        options: EngineOptions,
        vision: Boolean,
        context: Int?,
        stepping: Boolean,
    ): Pair<LiteRtSession, Boolean> {
        fun open(withVision: Boolean): LiteRtSession {
            var size = context
            while (true) {
                try {
                    return runtime.open(model.path, accelerator, cpuThreads, cacheDir, size, npuLibraryDir, log, options, withVision)
                } catch (e: Throwable) {
                    val smaller = if (stepping && e !is CancellationException) size?.let(::stepDown) else null
                    if (smaller == null) throw e
                    val what = if (withVision) " with image support and" else " with"
                    log.log(ServerLog.Level.WARN, "Model '${model.id}' did not start on $accelerator$what a context of $size tokens; trying $smaller", e)
                    size = smaller
                }
            }
        }
        if (!vision) return open(false) to false
        val visionError = try {
            return open(true) to true
        } catch (e: Throwable) {
            e
        }
        val textOnly = try {
            open(false)
        } catch (e: Throwable) {
            // Not a vision problem: the accelerator itself does not work.
            visionError.addSuppressed(e)
            throw visionError
        }
        log.log(ServerLog.Level.WARN, "Model '${model.id}': the vision backend did not start on $accelerator; loaded without image support", visionError)
        return textOnly to false
    }

    /**
     * Tries the tiers for [preferred] in order; throws [BackendLoadException] if none works. Only on [dispatcher].
     * A model with a dynamic context gets the context setting; when that fails, each smaller size down to the smallest is
     * tried on the same accelerator (WARN per step) before the next tier, except for [strict] loads: measurements compare
     * candidates at the configured context. A model with a fixed context is tried once per tier.
     */
    private fun loadTiers(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel {
        val order = when {
            // For measurements: exactly this accelerator, otherwise an error.
            strict -> listOf(preferred)
            preferred == Accelerator.CPU -> listOf(Accelerator.CPU)
            preferred == Accelerator.NPU && npuLibraryDir != null -> listOf(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU)
            else -> listOf(Accelerator.GPU, Accelerator.CPU)
        }
        val vision = capabilities(model).vision
        val knownLimit = knownContextLimit(model.path)
        val requested = if (runtime.isDynamicContext(model.path)) minOf(contextTokens(), knownLimit ?: Int.MAX_VALUE) else null
        var lastError: Throwable? = null
        for (accelerator in order) {
            try {
                val (opened, readsImages) = openSession(model, accelerator, cpuThreads, options, vision, requested, stepping = !strict)
                session = opened
                modelId = model.id
                modelPath = model.path
                contextLimit = opened.contextTokens
                val contextFixed = opened.contextFixed || knownLimit != null
                sessionVision = readsImages
                val visionText = if (readsImages) " with image support" else ""
                log.log(ServerLog.Level.INFO, "Model '${model.id}' loaded on $accelerator${optionsText(options)}$visionText${contextText(opened.contextTokens, contextFixed)}", null)
                return LoadedModel(model.id, accelerator, opened.contextTokens, vision = readsImages, contextFixed = contextFixed)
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
        // A session without the vision backend cannot take images: refuse them instead of answering as if they were not there.
        if (!sessionVision && request.messages.any { it.images.isNotEmpty() }) throw EngineException.ImagesNotSupported(modelId)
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
        if (templateFallback) plan = plan.copy(chatTemplate = chatMlFallbackTemplate())
        // Only what the engine sees changes; reuse and the finish reason go by the client's request.
        val textTools = plan.usesTools() && toolsAsText(active)
        fun ConversationPlan.forEngine() = if (textTools) withToolText() else this
        fun LiteRtMessageSpec.forEngine() = if (textTools) toToolText() else this
        val reuse = conversationReuse()
        // Runs next to the kept conversation, which stays untouched for the next turn of the chat.
        val side = reuse && plan.isSideRequest()
        var usage: Usage? = null
        var chunks = 0
        var outputs = 0
        val text = StringBuilder()
        val calls = mutableListOf<ToolCall>()
        var brokenOff = false
        // The reply carried channel content (reasoning) the client never gets: the kept conversation would hold it.
        var hiddenContent = false
        // The answer came from the retry without tools: its conversation is closed, never kept.
        var retriedWithoutTools = false
        // The conversation of the current attempt until it is kept or closed.
        var current: Started? = null
        suspend fun run(plan: ConversationPlan, allowReuse: Boolean, logDecision: Boolean) {
            val started = if (side) {
                startSideConversation(active, plan.forEngine(), logDecision)
            } else {
                startConversation(active, plan, plan.forEngine(), allowReuse, logDecision)
            }
            current = started
            try {
                val toolParser = if (textTools && plan.tools.isNotEmpty()) QwenToolParser(plan.tools) else null
                suspend fun emitText(part: String) {
                    if (part.isEmpty()) return
                    chunks++
                    text.append(part)
                    emit(GenerationEvent.Token(part))
                }
                started.conversation.send(started.message.forEngine(), plan.forEngine().toolChoice, plan.images) { prompt, completion ->
                    // prompt_tokens is the whole prompt: what the kept conversation held plus what was read now.
                    if (prompt != null && completion != null) {
                        usage = Usage(started.keptTokens + prompt, completion, reusedTokens = started.keptTokens)
                    }
                }.collect { output ->
                    // Channel content does not reach the client, so it is not output (see the retries below).
                    if (output != SessionOutput.ChannelContent) outputs++
                    when (output) {
                        is SessionOutput.Text -> emitText(toolParser?.feed(output.text) ?: output.text)
                        is SessionOutput.ToolCalls -> calls += output.calls
                        SessionOutput.ChannelContent -> hiddenContent = true
                    }
                }
                toolParser?.finish()?.let { rest ->
                    emitText(rest.text)
                    calls += rest.calls
                    if (rest.malformed) log.log(ServerLog.Level.WARN, "Model '$model' wrote a tool call that is incomplete or names no offered tool; passed on as text", null)
                }
            } catch (e: Throwable) {
                current = null
                runCatching { started.conversation.close() }
                // The engine can refuse to continue a conversation although the context has room, e.g. LiteRT-LM
                // needs a whole prefill work group of free KV entries (1024 for granite-350m). Nothing went out yet,
                // so the request reads the full history in a new conversation instead.
                // An image the engine cannot use is the request's fault, not a refusal to continue.
                // A template the engine cannot apply is handled by the ChatML fallback below.
                val otherConversationMayWork = outputs == 0 && e !is CancellationException && !handledElsewhere(e)
                if (side && otherConversationMayWork && e !is EngineException.ContextLengthExceeded && closeKeptForSideRequest(e)) {
                    hiddenContent = false
                    return run(plan, allowReuse = false, logDecision = false)
                }
                if (started.reused && otherConversationMayWork && e is EngineException.ContextLengthExceeded) {
                    // Only this conversation is full; the full history may fit again in a new one, and later turns can be reused.
                    if (logDecision) log.log(ServerLog.Level.INFO, "Conversation started fresh (${FreshReason.CONTEXT_FULL.text})", null)
                    hiddenContent = false
                    return run(plan, allowReuse = false, logDecision = false)
                }
                if (e is EngineException.ContextLengthExceeded && e.limitTokens > 0) {
                    contextLimit = if (contextLimit > 0) minOf(contextLimit, e.limitTokens) else e.limitTokens
                }
                if (started.reused && otherConversationMayWork) {
                    // It refuses again on later turns: one WARN per load, then every request starts fresh right away.
                    reuseRefused = true
                    log.log(
                        ServerLog.Level.WARN,
                        "Model '$model': conversation reuse refused by the engine (${e.message}); reading the full history again. " +
                            "Conversations are not kept for this model until it is loaded again",
                        e,
                    )
                    hiddenContent = false
                    return run(plan, allowReuse = false, logDecision = false)
                }
                throw e
            }
        }
        // Runs [plan]; if the engine cannot apply the model's chat template before any output, runs it once more with
        // the ChatML fallback, which the rest of the request (e.g. the retry without tools) and later requests keep.
        suspend fun runWithTemplateFallback(allowReuse: Boolean, logDecision: Boolean) {
            try {
                run(plan, allowReuse, logDecision)
            } catch (e: TemplateRejectedException) {
                // Output already sent cannot be taken back; a fallback that fails too is a real error.
                if (outputs > 0 || plan.chatTemplate != null) throw e
                templateFallback = true
                log.log(
                    ServerLog.Level.WARN,
                    "Model '$model': its chat template does not work with this runtime; using the built-in ChatML template until it is unloaded",
                    e.cause,
                )
                plan = plan.copy(chatTemplate = chatMlFallbackTemplate())
                hiddenContent = false
                // Always a new conversation (the failed attempt's one is closed already); the request was logged.
                run(plan, allowReuse = false, logDecision = false)
            }
        }
        val reason = try {
            try {
                runWithTemplateFallback(allowReuse = reuse, logDecision = true)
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
                    runWithTemplateFallback(allowReuse = false, logDecision = false)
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
                // no hidden channel content (the client cannot send it back, so the next history would match a
                // conversation that holds more than it), not the retry without tools (its settings differ from what
                // the client asked for), and not after the engine refused to continue a conversation of this session.
                val natural = reason != FinishReason.LENGTH && (calls.isEmpty() || plan.tools.isNotEmpty())
                val notKept = when {
                    !natural -> FreshReason.PREVIOUS_UNFINISHED
                    hiddenContent -> FreshReason.PREVIOUS_REASONING
                    else -> null
                }
                if (side) {
                    runCatching { finished.conversation.close() }
                } else if (reuse && notKept == null && !retriedWithoutTools && !reuseRefused) {
                    val reply = LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, text.toString(), toolCalls = calls.map { it.toToolCallSpec() })
                    val content = KeptContent(plan.reuseKey(), plan.history + plan.last.toMessageSpec() + reply)
                    kept = KeptConversation(finished.conversation, content, ticket)
                } else {
                    runCatching { finished.conversation.close() }
                    // The retry did finish; it is just not kept.
                    if (reuse && !retriedWithoutTools && notKept != null) previousNotKept = notKept
                }
            }
            if (brokenOff && reuse && !side) previousNotKept = FreshReason.PREVIOUS_UNFINISHED
            reason
        } catch (e: Throwable) {
            current?.let { runCatching { it.conversation.close() } }
            if (reuse && !side) previousNotKept = FreshReason.PREVIOUS_UNFINISHED
            if (e is EngineException.ImagesNotSupported) {
                // The engine has no working vision executor although the load started one (e.g. the encoder only
                // loads at the first image): the session is text-only from now on, until the next load.
                if (sessionVision) {
                    sessionVision = false
                    log.log(ServerLog.Level.WARN, "Model '$model': the engine cannot read images (${e.cause?.message ?: e.message}); text-only until it is loaded again", e)
                }
                throw EngineException.ImagesNotSupported(modelId)
            }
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
     * Takes the kept conversation if [plan] continues it, otherwise closes it and opens a new one with [enginePlan].
     * [logDecision] is false for the retry without tools: one log line per request.
     */
    private fun startConversation(active: LiteRtSession, plan: ConversationPlan, enginePlan: ConversationPlan, allowReuse: Boolean, logDecision: Boolean): Started {
        val previous = kept
        kept = null
        val notKept = previousNotKept
        previousNotKept = null
        var decision = if (allowReuse && reuseRefused) {
            ReuseDecision.Fresh(FreshReason.REUSE_UNSUPPORTED)
        } else {
            decideReuse(previous?.content, plan, allowReuse)
        }
        var keptTokens = 0
        // Extra text for the log line, e.g. the numbers behind "context full".
        var detail: String? = null
        if (decision is ReuseDecision.Reuse) {
            val tokens = previous!!.conversation.tokenCount()
            val room = contextLimit
            val newTokens = estimateTokens(plan.last)
            // Room for the whole answer is reserved, so a large max_tokens alone can make it "full".
            val reserved = plan.maxOutputTokens ?: 0
            when {
                tokens == null -> decision = ReuseDecision.Fresh(FreshReason.TOKEN_COUNT_UNKNOWN)
                room > 0 && tokens + newTokens + reserved > room -> {
                    decision = ReuseDecision.Fresh(FreshReason.CONTEXT_FULL)
                    detail = "$tokens kept + ~$newTokens new + $reserved max output tokens > $room context tokens"
                }
                else -> keptTokens = tokens
            }
        }
        if (decision == ReuseDecision.Fresh(FreshReason.FIRST_REQUEST) && notKept != null) {
            decision = ReuseDecision.Fresh(notKept)
        }
        return when (decision) {
            is ReuseDecision.Reuse -> {
                if (logDecision) log.log(ServerLog.Level.INFO, "Conversation reused: $keptTokens history tokens not read again", null)
                Started(previous!!.conversation, decision.newMessage.toMessageSpec(), keptTokens, reused = true)
            }
            is ReuseDecision.Fresh -> {
                // Close first: only a side request may run next to a kept conversation (two KV caches).
                previous?.let { runCatching { it.conversation.close() } }
                if (logDecision) log.log(ServerLog.Level.INFO, "Conversation started fresh (${decision.reason.text}${detail?.let { ": $it" }.orEmpty()})", null)
                Started(active.openConversation(enginePlan), plan.last.toMessageSpec(), 0, reused = false)
            }
        }
    }

    /**
     * Opens a conversation of its own for a side request; the kept one stays. If the engine cannot open a second one
     * (each has its own KV cache), the kept one is closed and it is tried once more.
     */
    private fun startSideConversation(active: LiteRtSession, plan: ConversationPlan, logDecision: Boolean): Started {
        if (logDecision) log.log(ServerLog.Level.INFO, "Conversation started separately (side request)", null)
        val conversation = try {
            active.openConversation(plan)
        } catch (e: Throwable) {
            if (e is CancellationException || handledElsewhere(e) || !closeKeptForSideRequest(e)) throw e
            active.openConversation(plan)
        }
        return Started(conversation, plan.last.toMessageSpec(), 0, reused = false)
    }

    /**
     * Whether tools go through the text of the conversation (see [withToolText]): a Qwen3.5 file whose chat template
     * ignores tools. Asked at the first request with tools, then known until the next load.
     */
    private fun toolsAsText(active: LiteRtSession): Boolean = toolsAsText ?: run {
        val asText = isQwen35(modelPath.orEmpty()) && !active.rendersTools()
        if (asText) log.log(ServerLog.Level.INFO, "Model '${modelId ?: "?"}': its chat template ignores tools; PocketNode describes them in the system message", null)
        asText.also { toolsAsText = it }
    }

    /** Closes the kept conversation because [cause] suggests there is no room for a second one; false without one. */
    private fun closeKeptForSideRequest(cause: Throwable): Boolean {
        val previous = kept ?: return false
        kept = null
        previousNotKept = FreshReason.CLOSED_FOR_SIDE_REQUEST
        runCatching { previous.conversation.close() }
        log.log(ServerLog.Level.WARN, "Model '${modelId ?: "?"}': no second conversation next to the kept one (${cause.message}); closed the kept one", cause)
        return true
    }

    /** Closes the kept conversation if the request [owner] kept it. Only on [dispatcher]. */
    private fun dropKept(owner: Any) {
        val current = kept ?: return
        if (current.owner !== owner) return
        kept = null
        previousNotKept = FreshReason.PREVIOUS_UNFINISHED
        runCatching { current.conversation.close() }
    }

    override suspend fun unload() = withContext(dispatcher) { closeSession() }

    private fun closeSession() {
        kept?.let { runCatching { it.conversation.close() } }
        kept = null
        previousNotKept = null
        reuseRefused = false
        templateFallback = false
        session?.let { runCatching { it.close() } }
        session = null
        modelId = null
        modelPath = null
        contextLimit = 0
        toolsAsText = null
        sessionVision = false
    }
}

/** The context in use for the "loaded" line; empty when the session does not know it. */
private fun contextText(tokens: Int, fixed: Boolean): String = when {
    tokens <= 0 -> ""
    fixed -> " with a fixed context of $tokens tokens"
    else -> " with a context of $tokens tokens"
}

/** " with speculative decoding, YNNPACK" for the load log line, empty without options. */
private fun optionsText(options: EngineOptions): String {
    val speculative = if (options.speculativeAdaptive) "adaptive speculative decoding" else "speculative decoding"
    val names = listOfNotNull(speculative.takeIf { options.speculativeDecoding }, "YNNPACK".takeIf { options.ynnpack })
    return if (names.isEmpty()) "" else " with ${names.joinToString(", ")}"
}
