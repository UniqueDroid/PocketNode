package com.pocketnode.server.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Backend ohne echte Inferenz: für Tests und den Desktop-Lauf. */
class FakeBackend(
    val tokens: List<String> = listOf("Hallo", " von", " PocketNode", "."),
    val tokenDelayMs: Long = 0,
    val loadDelayMs: Long = 0,
    val failLoadFor: Set<String> = emptySet(),
    @Volatile var failAfterTokens: Int? = null,
    override val supported: Set<Accelerator> = setOf(Accelerator.CPU, Accelerator.GPU),
    override val enforcesMaxTokens: Boolean = false,
    /** Diese Beschleuniger schlagen beim Laden fehl. Ohne `strict` fällt das Backend auf die CPU zurück. */
    val failAccelerators: Set<Accelerator> = emptySet(),
    /** Token-Verzögerung je Beschleuniger des geladenen Modells; ersetzt [tokenDelayMs]. */
    val tokenDelayMsFor: Map<Accelerator, Long> = emptyMap(),
) : InferenceBackend {
    override val name: String = "Fake"

    private val recordedLoads = CopyOnWriteArrayList<String>()
    private val active = AtomicInteger(0)
    private val unloads = AtomicInteger(0)
    private val generations = AtomicInteger(0)

    /** Geladene Modell-IDs in Reihenfolge, auch fehlgeschlagene Versuche. */
    val loadCalls: List<String> get() = recordedLoads.toList()

    /** Anzahl der Aufrufe von [unload]. */
    val unloadCalls: Int get() = unloads.get()

    /** Anzahl der gestarteten Generierungen (eingesammelte Flows von [generate]). */
    val generateCalls: Int get() = generations.get()

    /** Anzahl der gerade laufenden Generierungen. */
    val activeGenerations: Int get() = active.get()

    /** Werte des letzten Aufrufs von [load], auch wenn er fehlschlug. */
    @Volatile var lastPreferred: Accelerator? = null
        private set

    @Volatile var lastCpuThreads: Int? = null
        private set

    @Volatile var lastStrict: Boolean? = null
        private set

    /** Beschleuniger des geladenen Modells, `null` ohne Modell. */
    @Volatile private var loadedAccelerator: Accelerator? = null

    override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean): LoadedModel {
        recordedLoads += model.id
        lastPreferred = preferred
        lastCpuThreads = cpuThreads
        lastStrict = strict
        loadedAccelerator = null
        if (loadDelayMs > 0) delay(loadDelayMs)
        check(model.id !in failLoadFor) { "Laden von '${model.id}' schlägt im FakeBackend absichtlich fehl" }
        val usable = preferred in supported && preferred !in failAccelerators
        check(usable || !strict) { "$preferred ist im FakeBackend nicht nutzbar" }
        val accelerator = if (usable) preferred else Accelerator.CPU
        check(accelerator !in failAccelerators) { "Auch die CPU ist im FakeBackend absichtlich kaputt" }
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
                check(failAfterTokens != index) { "FakeBackend bricht nach $index Tokens absichtlich ab" }
                if (delayMs > 0) delay(delayMs)
                emit(GenerationEvent.Token(token))
            }
            check(failAfterTokens != output.size) { "FakeBackend bricht nach ${output.size} Tokens absichtlich ab" }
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
