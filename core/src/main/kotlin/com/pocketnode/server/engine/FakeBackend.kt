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

    /** Accelerator of the loaded model, `null` without a model. */
    @Volatile private var loadedAccelerator: Accelerator? = null

    override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean): LoadedModel {
        recordedLoads += model.id
        lastPreferred = preferred
        lastCpuThreads = cpuThreads
        lastStrict = strict
        loadedAccelerator = null
        if (loadDelayMs > 0) delay(loadDelayMs)
        check(model.id !in failLoadFor) { "Loading '${model.id}' intentionally fails in the FakeBackend" }
        val usable = preferred in supported && preferred !in failAccelerators
        check(usable || !strict) { "$preferred is not usable in the FakeBackend" }
        val accelerator = if (usable) preferred else Accelerator.CPU
        check(accelerator !in failAccelerators) { "The CPU is intentionally broken in the FakeBackend too" }
        loadedAccelerator = accelerator
        return LoadedModel(model.id, accelerator, contextTokens = 4096)
    }

    override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
        generations.incrementAndGet()
        active.incrementAndGet()
        try {
            val delayMs = loadedAccelerator?.let(tokenDelayMsFor::get) ?: tokenDelayMs
            val limit = request.maxTokens?.takeIf { enforcesMaxTokens }
            val output = if (limit != null) tokens.take(limit) else tokens
            output.forEachIndexed { index, token ->
                check(failAfterTokens != index) { "FakeBackend intentionally aborts after $index tokens" }
                if (delayMs > 0) delay(delayMs)
                emit(GenerationEvent.Token(token))
            }
            check(failAfterTokens != output.size) { "FakeBackend intentionally aborts after ${output.size} tokens" }
            val promptTokens = request.messages.sumOf { it.text.split(Regex("\\s+")).count(String::isNotBlank) }
            val reason = if (limit != null && output.size < tokens.size) FinishReason.LENGTH else FinishReason.STOP
            emit(GenerationEvent.Done(reason, Usage(promptTokens, output.size)))
        } finally {
            active.decrementAndGet()
        }
    }

    override suspend fun unload() {
        unloads.incrementAndGet()
        loadedAccelerator = null
    }
}
