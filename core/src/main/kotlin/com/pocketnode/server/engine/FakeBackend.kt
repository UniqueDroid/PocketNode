package com.pocketnode.server.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Backend without real inference: for tests and the desktop run. */
class FakeBackend(
    val tokens: List<String> = listOf("Hello", " from", " PocketNode", "."),
    val tokenDelayMs: Long = 0,
    val loadDelayMs: Long = 0,
    val failLoadFor: Set<String> = emptySet(),
    @Volatile var failAfterTokens: Int? = null,
    override val supported: Set<Accelerator> = setOf(Accelerator.CPU, Accelerator.GPU),
    override val enforcesMaxTokens: Boolean = false,
    /** These accelerators fail on load. Without `strict` the backend falls back to the CPU. */
    val failAccelerators: Set<Accelerator> = emptySet(),
    /** Token delay per accelerator of the loaded model; replaces [tokenDelayMs]. */
    val tokenDelayMsFor: Map<Accelerator, Long> = emptyMap(),
    /** Loads with options (any on) for which this is true fail, like a model or device that does not support them. */
    val failOptions: (EngineOptions) -> Boolean = { false },
    /** Token delay for a model loaded with these options (any option on); replaces the per-accelerator delay. */
    val tokenDelayMsWithOptions: (Accelerator, EngineOptions) -> Long? = { _, _ -> null },
    /**
     * The models read images. A generation with images then starts with a token `[images: N <first 8 hex of each
     * SHA-256>] ` (every image of the request, in order), so tests and the desktop run can see which images arrived.
     */
    val vision: Boolean = false,
    /** Models that cannot read images even with [vision] on. */
    val textOnlyModels: Set<String> = emptySet(),
) : InferenceBackend {
    override val name: String = "Fake"

    private val recordedLoads = CopyOnWriteArrayList<String>()
    private val active = AtomicInteger(0)
    private val unloads = AtomicInteger(0)
    private val generations = AtomicInteger(0)

    /** Loaded model IDs in order, including failed attempts. */
    val loadCalls: List<String> get() = recordedLoads.toList()

    /** Number of calls to [unload]. */
    val unloadCalls: Int get() = unloads.get()

    /** Number of started generations (collected flows of [generate]). */
    val generateCalls: Int get() = generations.get()

    /** Number of currently running generations. */
    val activeGenerations: Int get() = active.get()

    /** Values of the last call to [load], even if it failed. */
    @Volatile var lastPreferred: Accelerator? = null
        private set

    @Volatile var lastCpuThreads: Int? = null
        private set

    @Volatile var lastStrict: Boolean? = null
        private set

    private val recordedOptions = CopyOnWriteArrayList<EngineOptions>()

    /** Options of every call to [load] in order, including failed attempts. */
    val loadOptions: List<EngineOptions> get() = recordedOptions.toList()

    /** Accelerator of the loaded model, `null` without a model. */
    @Volatile private var loadedAccelerator: Accelerator? = null

    /** Options of the loaded model. */
    @Volatile private var loadedOptions = EngineOptions()

    override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel {
        recordedLoads += model.id
        recordedOptions += options
        lastPreferred = preferred
        lastCpuThreads = cpuThreads
        lastStrict = strict
        loadedAccelerator = null
        if (loadDelayMs > 0) delay(loadDelayMs)
        check(model.id !in failLoadFor) { "Loading '${model.id}' intentionally fails in the FakeBackend" }
        check(!options.any || !failOptions(options)) { "$options not supported in the FakeBackend" }
        val usable = preferred in supported && preferred !in failAccelerators
        check(usable || !strict) { "$preferred is not usable in the FakeBackend" }
        val accelerator = if (usable) preferred else Accelerator.CPU
        check(accelerator !in failAccelerators) { "The CPU is intentionally broken in the FakeBackend too" }
        loadedAccelerator = accelerator
        loadedOptions = options
        return LoadedModel(model.id, accelerator, contextTokens = 4096, vision = capabilities(model).vision)
    }

    override fun capabilities(model: ModelFile): ModelCapabilities = ModelCapabilities(vision = vision && model.id !in textOnlyModels)

    override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
        generations.incrementAndGet()
        active.incrementAndGet()
        try {
            val last = request.messages.lastOrNull()
            if (last != null && last.role == Role.TOOL) {
                // Answers the tool result, like a model that has understood the call.
                emit(GenerationEvent.Token("Tool result: ${last.text}"))
                emit(GenerationEvent.Done(FinishReason.STOP, Usage(promptTokens(request), 1)))
                return@flow
            }
            val images = request.messages.flatMap { it.images }
            if (images.isNotEmpty()) emit(GenerationEvent.Token("[images: ${images.size} ${images.joinToString(" ") { it.sha256.take(8) }}] "))
            val requested = requestedTool(request)
            if (requested != null) {
                emit(GenerationEvent.ToolCalls(listOf(ToolCall(newToolCallId(), requested, "{}"))))
                emit(GenerationEvent.Done(FinishReason.TOOL_CALLS, Usage(promptTokens(request), 0)))
                return@flow
            }
            val delayMs = loadedAccelerator?.let { a -> loadedOptions.takeIf { it.any }?.let { tokenDelayMsWithOptions(a, it) } ?: tokenDelayMsFor[a] }
                ?: tokenDelayMs
            val limit = request.maxTokens?.takeIf { enforcesMaxTokens }
            val output = if (limit != null) tokens.take(limit) else tokens
            output.forEachIndexed { index, token ->
                check(failAfterTokens != index) { "FakeBackend intentionally aborts after $index tokens" }
                if (delayMs > 0) delay(delayMs)
                emit(GenerationEvent.Token(token))
            }
            check(failAfterTokens != output.size) { "FakeBackend intentionally aborts after ${output.size} tokens" }
            val reason = if (limit != null && output.size < tokens.size) FinishReason.LENGTH else FinishReason.STOP
            emit(GenerationEvent.Done(reason, Usage(promptTokens(request), output.size)))
        } finally {
            active.decrementAndGet()
        }
    }

    private fun promptTokens(request: GenerationRequest): Int =
        request.messages.sumOf { it.text.split(Regex("\\s+")).count(String::isNotBlank) }

    /** `use tool <name>` in the last user text, if tools are on offer, the name is one of them and the choice is not `none`. */
    private fun requestedTool(request: GenerationRequest): String? {
        if (request.tools.isEmpty() || request.toolChoice == ToolChoiceSpec.None) return null
        val last = request.messages.lastOrNull()?.takeIf { it.role == Role.USER } ?: return null
        val name = USE_TOOL.find(last.text)?.groupValues?.get(1) ?: return null
        return name.takeIf { n -> request.tools.any { it.name == n } }
    }

    override suspend fun unload() {
        unloads.incrementAndGet()
        loadedAccelerator = null
    }
}

private val USE_TOOL = Regex("""use tool ([a-zA-Z0-9_-]+)""")
