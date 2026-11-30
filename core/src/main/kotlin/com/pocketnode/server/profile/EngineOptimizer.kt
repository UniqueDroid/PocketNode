package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.Sampling
import com.pocketnode.server.engine.withLimits
import com.pocketnode.server.hardware.DEFAULT_MEMORY_FACTOR
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.hardware.requiredMemoryBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File

/**
 * Fester Mess-Prompt mit etwa 256 Eingabe-Token. Bleibt unverändert, damit Messungen
 * verschiedener Geräte und Versionen vergleichbar sind.
 */
val BENCHMARK_PROMPT: String = """
    Lies den folgenden Text aufmerksam und fasse ihn anschließend in drei kurzen Sätzen auf Deutsch zusammen.

    Der Leuchtturm am Roten Kliff steht seit über hundert Jahren an der Nordspitze einer kleinen Insel. Früher
    lebte dort ein Wärter mit seiner Familie, der jede Nacht die Lampe entzündete, die Linse putzte und das Wetter
    in ein dickes Buch schrieb. Bei Sturm stieg er alle zwei Stunden die einhundertzwölf Stufen hinauf, um zu
    prüfen, ob das Licht noch gleichmäßig brannte. Im Winter brachte ein Postboot einmal pro Woche Briefe, Mehl,
    Petroleum und Zeitungen, wenn die Wellen es erlaubten. Die Kinder lernten zu Hause lesen und rechnen und
    kannten jeden Vogel, der an den Felsen brütete. Später wurde die Lampe elektrisch, und eine Uhr schaltete sie
    zuverlässig ein und aus. Der Wärter zog aufs Festland, doch die Fischer erzählten noch lange von ihm. Heute
    ist der Turm ein kleines Museum. Besucher sehen dort alte Karten, das Logbuch mit seinen sorgfältigen
    Einträgen und die große Linse, die das Licht über zwanzig Seemeilen weit trug. Ein Verein pflegt das Gebäude,
    repariert das Dach nach jedem Winter und führt im Sommer Gruppen hinauf. Von oben reicht der Blick bei klarem
    Wetter bis zu den Nachbarinseln, über Sandbänke, Muschelfelder und die Fahrrinne, in der täglich Fähren,
    Frachter und Segelboote vorbeiziehen.
""".trimIndent()

/** Ausgabe-Token je Messlauf. */
private const val BENCHMARK_MAX_TOKENS = 64

/** Höchstlänge eines gespeicherten Fehlertexts. */
private const val MAX_ERROR_LENGTH = 200

private const val MIB = 1024L * 1024
private const val NANOS_PER_MS = 1_000_000L
private const val NANOS_PER_SECOND = 1_000_000_000.0

private val BENCHMARK_REQUEST = GenerationRequest(
    messages = listOf(ChatMessage(Role.USER, BENCHMARK_PROMPT)),
    maxTokens = BENCHMARK_MAX_TOKENS,
    sampling = Sampling(topK = 1),
)

/** Ersatz, wenn das Backend keine Token-Zahl der Eingabe meldet: Wörter des Mess-Prompts. */
private val ESTIMATED_PROMPT_TOKENS = BENCHMARK_PROMPT.split(Regex("\\s+")).count(String::isNotBlank)

/** Fortschritt: Kandidat [index] (ab 1) von [total]. */
data class OptimizationProgress(val index: Int, val total: Int, val candidate: Candidate)

/** Ausgang von [EngineOptimizer.optimize]. Ein Abbruch durch den Nutzer ist eine CancellationException. */
sealed interface OptimizationResult {
    /** Ein Gewinner steht fest: [ModelMeasurement.choice] ist gesetzt. */
    data class Done(val measurement: ModelMeasurement) : OptimizationResult

    /** Kein Kandidat lieferte ein brauchbares Ergebnis: [ModelMeasurement.choice] ist `null`. */
    data class AllFailed(val measurement: ModelMeasurement) : OptimizationResult

    /** Das Gerät kühlte nicht rechtzeitig ab. [partial] enthält die bis dahin gesammelten Ergebnisse. */
    data class TooWarm(val partial: List<CandidateResult>) : OptimizationResult
}

/**
 * Misst für ein Modell jeden Kandidaten nacheinander (Laden, Aufwärmlauf, Messlauf, Entladen)
 * und wählt mit [pickWinner] den Gewinner. Läuft komplett in [EngineManager.exclusive];
 * Anfragen werden währenddessen abgewiesen.
 */
class EngineOptimizer(
    private val engine: EngineManager,
    private val thermal: () -> ThermalLevel,
    /** Freier Arbeitsspeicher in Bytes; `null` schaltet Speicherprüfung und -messung ab. */
    private val availableMemoryBytes: () -> Long?,
    private val litertlmVersion: String,
    /** Heutiges Datum im ISO-Format, z. B. "2026-11-30". */
    private val today: () -> String,
    private val nanoTime: () -> Long = System::nanoTime,
    private val thermalPollMs: Long = 5_000,
    private val thermalMaxWaitMs: Long = 120_000,
) {
    /** Ergebnis eines Kandidaten plus Speicherzuwachs beim Laden, falls gemessen. */
    private class Measured(val result: CandidateResult, val growthBytes: Long?)

    /** Raten eines Messlaufs; `null`, wenn sie sich nicht bestimmen ließen. */
    private class Rates(val prefillTps: Double?, val decodeTps: Double?)

    /**
     * Misst [candidates] in dieser Reihenfolge. [unavailable] wird unverändert in das Ergebnis übernommen.
     * [onProgress] meldet vor jedem Kandidaten, welcher gerade dran ist.
     */
    suspend fun optimize(
        model: ModelFile,
        candidates: List<Candidate>,
        unavailable: List<CandidateResult>,
        onProgress: (OptimizationProgress) -> Unit,
    ): OptimizationResult = engine.exclusive { backend ->
        // Nur das übergebene Backend benutzen: Die Sperre der Engine ist nicht wiedereintrittsfähig.
        val measured = mutableListOf<Measured>()
        for ((i, candidate) in candidates.withIndex()) {
            onProgress(OptimizationProgress(i + 1, candidates.size, candidate))
            if (!awaitCoolDown()) return@exclusive OptimizationResult.TooWarm(measured.map { it.result } + unavailable)
            measured += measure(backend, model, candidate)
        }
        val factor = measured.filter { it.result.outcome == CandidateOutcome.OK }
            .mapNotNull { it.growthBytes }
            .maxOfOrNull { memoryFactor(it, model.sizeBytes) }
            ?: DEFAULT_MEMORY_FACTOR
        val results = measured.map { it.result } + unavailable
        val measurement = ModelMeasurement(
            modelName = File(model.path).name,
            sizeBytes = model.sizeBytes,
            measuredOn = today(),
            litertlmVersion = litertlmVersion,
            choice = pickWinner(results, factor),
            candidates = results,
        )
        if (measurement.choice != null) OptimizationResult.Done(measurement) else OptimizationResult.AllFailed(measurement)
    }

    /** Wartet, bis die Thermik unter [ThermalLevel.MODERATE] liegt. `false`, wenn das nicht rechtzeitig geschieht. */
    private suspend fun awaitCoolDown(): Boolean {
        var waited = 0L
        while (thermal() >= ThermalLevel.MODERATE) {
            if (waited >= thermalMaxWaitMs) return false
            delay(thermalPollMs)
            waited += thermalPollMs
        }
        return true
    }

    private suspend fun measure(backend: InferenceBackend, model: ModelFile, candidate: Candidate): Measured {
        // Die Thread-Zahl ist nur für die CPU ein Messmerkmal.
        val threads = candidate.cpuThreads.takeIf { candidate.accelerator == Accelerator.CPU }
        val freeBefore = availableMemoryBytes()
        val required = requiredMemoryBytes(model)
        if (freeBefore != null && required > freeBefore) {
            val error = CandidateErrors.insufficientMemory(required / MIB, freeBefore / MIB)
            return Measured(CandidateResult(candidate.accelerator, threads, CandidateOutcome.OUT_OF_MEMORY, error = error), null)
        }

        var loadMs: Long? = null
        var growth: Long? = null
        val measured = try {
            val start = nanoTime()
            backend.load(model, candidate.accelerator, candidate.cpuThreads, strict = true)
            loadMs = (nanoTime() - start) / NANOS_PER_MS
            val freeAfter = availableMemoryBytes()
            growth = if (freeBefore != null && freeAfter != null) freeBefore - freeAfter else null
            benchmarkRun(backend) // Aufwärmen (Kernel-Caches), zählt nicht.
            val rates = benchmarkRun(backend)
            if (rates.decodeTps != null) {
                Measured(
                    CandidateResult(
                        candidate.accelerator, threads, CandidateOutcome.OK,
                        loadMs = loadMs, prefillTps = rates.prefillTps, decodeTps = rates.decodeTps, memoryMb = growth.toMb(),
                    ),
                    growth,
                )
            } else {
                failed(candidate, threads, loadMs, growth, CandidateErrors.TOO_FEW_TOKENS)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(candidate, threads, loadMs, growth, errorText(e))
        }
        unloadQuietly(backend)
        return measured
    }

    private fun failed(candidate: Candidate, threads: Int?, loadMs: Long?, growth: Long?, error: String) = Measured(
        CandidateResult(candidate.accelerator, threads, CandidateOutcome.FAILED, loadMs = loadMs, memoryMb = growth.toMb(), error = error),
        null,
    )

    /** Ein Lauf mit dem Mess-Prompt. Zeit bis zum ersten Token = Prefill, Rest = Decode. */
    private suspend fun benchmarkRun(backend: InferenceBackend): Rates {
        val limit = if (backend.enforcesMaxTokens) null else BENCHMARK_MAX_TOKENS
        var tokens = 0
        var firstTokenAt = 0L
        var doneAt: Long? = null
        var promptTokens: Int? = null
        val start = nanoTime()
        backend.generate(BENCHMARK_REQUEST).withLimits(limit, emptyList()).collect { event ->
            when (event) {
                is GenerationEvent.Token -> if (++tokens == 1) firstTokenAt = nanoTime()
                is GenerationEvent.Done -> {
                    doneAt = nanoTime()
                    promptTokens = event.usage?.promptTokens
                }
                is GenerationEvent.Started -> Unit
            }
        }
        if (tokens == 0) return Rates(null, null)
        val end = doneAt ?: nanoTime()
        val inputTokens = promptTokens?.takeIf { it > 0 } ?: ESTIMATED_PROMPT_TOKENS
        val prefillNanos = firstTokenAt - start
        val decodeNanos = end - firstTokenAt
        return Rates(
            prefillTps = if (prefillNanos > 0) inputTokens * NANOS_PER_SECOND / prefillNanos else null,
            decodeTps = if (tokens >= 2 && decodeNanos > 0) (tokens - 1) * NANOS_PER_SECOND / decodeNanos else null,
        )
    }

    /** Entlädt den Kandidaten vor dem nächsten. Ein Fehler dabei verhindert die weiteren Messungen nicht. */
    private suspend fun unloadQuietly(backend: InferenceBackend) {
        try {
            backend.unload()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Die Engine entlädt am Ende von exclusive ohnehin noch einmal.
        }
    }
}

private fun Long?.toMb(): Long? = this?.let { it.coerceAtLeast(0) / MIB }

private val IPV4 = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b""")
private val IPV6 = Regex("""(?<![\w.])[0-9A-Fa-f]*(?::[0-9A-Fa-f]*){2,7}(?:%\w+)?""")
private val PATH = Regex("""/[^\s'"`,;:()\[\]{}<>]+""")
private val REPEATED_ELLIPSIS = Regex("…{2,}")

/** Schutz vor Ursachen-Schleifen und sehr tiefen Ketten. */
private const val MAX_CAUSE_DEPTH = 16

/**
 * Kurzer Fehlertext für das Profil: Klassenname und Meldung der eigentlichen Ursache (innerste in der
 * cause-Kette, z. B. der Fehler der Engine unter der Hülle von LiteRtLmBackend), ohne Pfade und IP-Adressen,
 * höchstens [MAX_ERROR_LENGTH] Zeichen. Hat die innerste Ursache keine Meldung, gilt die nächste äußere.
 * Das Profil wird geteilt und darf nichts davon verraten.
 */
internal fun errorText(e: Throwable): String {
    val chain = generateSequence(e) { it.cause }.take(MAX_CAUSE_DEPTH).distinct().toList()
    val root = chain.last()
    val name = root::class.simpleName ?: "Error"
    val rawMessage = chain.asReversed().firstNotNullOfOrNull { it.message?.takeIf(String::isNotBlank) }
    // IPv4 zuerst: Sonst bliebe von einer IPv4-gemappten IPv6-Adresse (::ffff:a.b.c.d) ein Teil stehen.
    val message = rawMessage
        ?.replace(IPV4, "…")
        ?.replace(IPV6, "…")
        ?.replace(PATH, "…")
        ?.replace(REPEATED_ELLIPSIS, "…")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    val text = if (message != null) "$name: $message" else name
    return text.take(MAX_ERROR_LENGTH)
}
