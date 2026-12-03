package com.pocketnode.server.engine.litert

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.BackendLoadException
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.Usage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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

    override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean): LoadedModel =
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
                    val opened = runtime.open(model.path, accelerator, cpuThreads, cacheDir, maxTokens, npuLibraryDir, log)
                    session = opened
                    modelId = model.id
                    log.log(ServerLog.Level.INFO, "Model '${model.id}' loaded on $accelerator", null)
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
        val active = session ?: throw IllegalStateException("No model loaded")
        val model = modelId ?: "?"
        var plan = request.toConversationPlan(onWarning = { log.log(ServerLog.Level.WARN, "Model '$model': $it", null) })
        var usage: Usage? = null
        var chunks = 0
        var outputs = 0
        val calls = mutableListOf<ToolCall>()
        var brokenOff = false
        suspend fun run(plan: ConversationPlan) {
            active.generate(plan) { prompt, completion ->
                if (prompt != null && completion != null) usage = Usage(prompt, completion)
            }.collect { output ->
                outputs++
                when (output) {
                    is SessionOutput.Text -> {
                        chunks++
                        emit(GenerationEvent.Token(output.text))
                    }
                    is SessionOutput.ToolCalls -> calls += output.calls
                }
            }
        }
        try {
            run(plan)
        } catch (e: ToolsRejectedException) {
            if (outputs > 0) {
                // Output already reached the client: a second answer cannot be appended. The answer ends with
                // what was streamed instead of breaking off with an error.
                log.log(ServerLog.Level.WARN, "Model '$model' failed on the tools (${e.message}); ending the answer with the output so far", e.cause)
                brokenOff = true
            } else {
                log.log(ServerLog.Level.WARN, "Model '$model' rejected the tools (${e.message}); answering without tools", e.cause)
                plan = plan.withoutTools(seed = Random.nextInt(1, Int.MAX_VALUE))
                run(plan)
            }
        }
        if (calls.isNotEmpty() && plan.tools.isNotEmpty()) {
            emit(GenerationEvent.ToolCalls(calls.toList()))
            emit(GenerationEvent.Done(FinishReason.TOOL_CALLS, usage))
            return@flow
        }
        if (calls.isNotEmpty()) {
            // No tools were offered ('none' or the fallback), so the calls cannot be answered by the client.
            log.log(ServerLog.Level.WARN, "Model '$model' returned ${calls.size} tool call(s) although no tools were offered; dropped", null)
        }
        val produced = usage?.completionTokens ?: chunks
        val limit = plan.maxOutputTokens
        val reason = if (!brokenOff && limit != null && produced >= limit) FinishReason.LENGTH else FinishReason.STOP
        emit(GenerationEvent.Done(reason, usage))
    }.flowOn(dispatcher)

    override suspend fun unload() = withContext(dispatcher) { closeSession() }

    private fun closeSession() {
        session?.let { runCatching { it.close() } }
        session = null
        modelId = null
    }
}
