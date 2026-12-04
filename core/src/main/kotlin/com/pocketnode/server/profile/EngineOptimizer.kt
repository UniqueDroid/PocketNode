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
import com.pocketnode.server.hardware.BATTERY_REJECT_C
import com.pocketnode.server.hardware.DEFAULT_MEMORY_FACTOR
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.hardware.requiredMemoryBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File

/**
 * Fixed benchmark prompt with about 256 input tokens. It stays unchanged so that measurements
 * from different devices and versions remain comparable. The text is intentionally German (it is
 * model input, not code documentation), so it must not be translated.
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

/** Output tokens per measurement run. */
private const val BENCHMARK_MAX_TOKENS = 64

/** Maximum length of a stored error text. */
private const val MAX_ERROR_LENGTH = 200

private const val MIB = 1024L * 1024

/** Settle: at most this many readings, [SETTLE_DELAY_MS] apart (bounded to well below 1 s of waiting). */
private const val SETTLE_READINGS = 3
private const val SETTLE_DELAY_MS = 300L

/** Two consecutive free-memory readings closer than this count as settled. */
private const val SETTLE_TOLERANCE_BYTES = 32L * MIB
private const val NANOS_PER_MS = 1_000_000L
private const val NANOS_PER_SECOND = 1_000_000_000.0

private val BENCHMARK_REQUEST = GenerationRequest(
    messages = listOf(ChatMessage(Role.USER, BENCHMARK_PROMPT)),
    maxTokens = BENCHMARK_MAX_TOKENS,
    sampling = Sampling(topK = 1),
)

/** Fallback when the backend reports no input token count: words of the benchmark prompt. */
private val ESTIMATED_PROMPT_TOKENS = BENCHMARK_PROMPT.split(Regex("\\s+")).count(String::isNotBlank)

/** Progress: candidate [index] (starting at 1) of [total]. */
data class OptimizationProgress(val index: Int, val total: Int, val candidate: Candidate)

/** Outcome of [EngineOptimizer.optimize]. A cancellation by the user is a CancellationException. */
sealed interface OptimizationResult {
    /** A winner has been determined: [ModelMeasurement.choice] is set. */
    data class Done(val measurement: ModelMeasurement) : OptimizationResult

    /** No candidate produced a usable result: [ModelMeasurement.choice] is `null`. */
    data class AllFailed(val measurement: ModelMeasurement) : OptimizationResult

    /** The device did not cool down in time. [partial] holds the results collected until then. */
    data class TooWarm(val partial: List<CandidateResult>) : OptimizationResult
}

/**
 * Measures every candidate for a model one after another (load, warm-up run, measurement run, unload)
 * and picks the winner with [pickWinner]. Runs entirely inside [EngineManager.exclusive];
 * requests are rejected in the meantime.
 */
class EngineOptimizer(
    private val engine: EngineManager,
    /** Current heat sample; read on every poll while waiting for the device to cool down. */
    private val heat: () -> HeatReading,
    /** Free memory in bytes; `null` turns off the memory check and measurement. */
    private val availableMemoryBytes: () -> Long?,
    private val litertlmVersion: String,
    /** Today's date in ISO format, e.g. "2026-11-30". */
    private val today: () -> String,
    private val nanoTime: () -> Long = System::nanoTime,
    private val thermalPollMs: Long = 5_000,
    private val thermalMaxWaitMs: Long = 120_000,
    /** Free-memory readings taken before a candidate loads, to let the previous unload settle (at least 1). */
    private val settleReadings: Int = SETTLE_READINGS,
    /** Pause between two settle readings. */
    private val settleDelayMs: Long = SETTLE_DELAY_MS,
) {
    /** Result of a candidate plus memory growth on load, if measured. */
    private class Measured(val result: CandidateResult, val growthBytes: Long?)

    /** Rates of a measurement run; `null` if they could not be determined. */
    private class Rates(val prefillTps: Double?, val decodeTps: Double?, val tokens: Int)

    /**
     * Measures [candidates] in this order. [unavailable] is carried into the result unchanged.
     * [onProgress] reports before each candidate which one is up.
     */
    suspend fun optimize(
        model: ModelFile,
        candidates: List<Candidate>,
        unavailable: List<CandidateResult>,
        onProgress: (OptimizationProgress) -> Unit,
    ): OptimizationResult = engine.exclusive { backend ->
        // Use only the backend passed in: the engine's lock is not reentrant.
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

    /**
     * Waits until the device is cool enough to measure: the thermal level is below [ThermalLevel.MODERATE]
     * and the battery is below [BATTERY_REJECT_C] (an unknown battery temperature counts as cool, so only the
     * level decides). Polls every `thermalPollMs`. `false` if that does not happen within `thermalMaxWaitMs`.
     */
    private suspend fun awaitCoolDown(): Boolean {
        var waited = 0L
        while (!coolEnough(heat())) {
            if (waited >= thermalMaxWaitMs) return false
            delay(thermalPollMs)
            waited += thermalPollMs
        }
        return true
    }

    private fun coolEnough(reading: HeatReading): Boolean =
        reading.level < ThermalLevel.MODERATE && (reading.batteryC == null || reading.batteryC < BATTERY_REJECT_C)

    private suspend fun measure(backend: InferenceBackend, model: ModelFile, candidate: Candidate): Measured {
        // The thread count is only a measurement dimension for the CPU.
        val threads = candidate.cpuThreads.takeIf { candidate.accelerator == Accelerator.CPU }
        val freeBefore = settledFreeMemory()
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
            val freeAfterLoad = availableMemoryBytes()
            growth = growthOf(freeBefore, freeAfterLoad, null)
            benchmarkRun(backend) // Warm-up (kernel caches), does not count.
            val rates = benchmarkRun(backend)
            // LiteRT maps CPU weights lazily, so much of the memory is only touched during the run.
            growth = growthOf(freeBefore, freeAfterLoad, availableMemoryBytes())
            if (rates.decodeTps != null) {
                Measured(
                    CandidateResult(
                        candidate.accelerator, threads, CandidateOutcome.OK,
                        loadMs = loadMs, prefillTps = rates.prefillTps, decodeTps = rates.decodeTps, memoryMb = growth.toMb(),
                    ),
                    growth,
                )
            } else {
                failed(candidate, threads, loadMs, growth, CandidateErrors.tooFewTokens(rates.tokens))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(candidate, threads, loadMs, growth, errorText(e))
        }
        unloadQuietly(backend)
        return measured
    }

    /**
     * Memory growth: the larger of "before − after load" and "before − after the measured run", never negative;
     * `null` if [before] or [afterLoad] is missing. Without [afterRun] (run not reached) only the load counts.
     * With conversation reuse the benchmark conversation stays allocated after the run; that is intended,
     * because serving with reuse holds it too.
     */
    private fun growthOf(before: Long?, afterLoad: Long?, afterRun: Long?): Long? {
        if (before == null || afterLoad == null) return null
        val atLoad = before - afterLoad
        val atRun = afterRun?.let { before - it } ?: atLoad
        return maxOf(atLoad, atRun).coerceAtLeast(0)
    }

    /**
     * Free memory before a candidate loads. Right after the previous unload its pages may still be returning to
     * the system, so reads up to [settleReadings] times, [settleDelayMs] apart, until two consecutive readings
     * differ by less than [SETTLE_TOLERANCE_BYTES]. Returns the last reading; `null` if a reading is `null`.
     */
    private suspend fun settledFreeMemory(): Long? {
        var previous = availableMemoryBytes() ?: return null
        repeat(settleReadings - 1) {
            delay(settleDelayMs)
            val current = availableMemoryBytes() ?: return null
            val settled = kotlin.math.abs(current - previous) < SETTLE_TOLERANCE_BYTES
            previous = current
            if (settled) return current
        }
        return previous
    }

    private fun failed(candidate: Candidate, threads: Int?, loadMs: Long?, growth: Long?, error: String) = Measured(
        CandidateResult(candidate.accelerator, threads, CandidateOutcome.FAILED, loadMs = loadMs, memoryMb = growth.toMb(), error = error),
        null,
    )

    /** One run with the benchmark prompt. Time to the first token = prefill, the rest = decode. */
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
                is GenerationEvent.Started, is GenerationEvent.ToolCalls -> Unit
            }
        }
        if (tokens == 0) return Rates(null, null, 0)
        val end = doneAt ?: nanoTime()
        val inputTokens = promptTokens?.takeIf { it > 0 } ?: ESTIMATED_PROMPT_TOKENS
        val prefillNanos = firstTokenAt - start
        val decodeNanos = end - firstTokenAt
        return Rates(
            prefillTps = if (prefillNanos > 0) inputTokens * NANOS_PER_SECOND / prefillNanos else null,
            decodeTps = if (tokens >= 2 && decodeNanos > 0) (tokens - 1) * NANOS_PER_SECOND / decodeNanos else null,
            tokens = tokens,
        )
    }

    /** Unloads the candidate before the next one. A failure here does not prevent further measurements. */
    private suspend fun unloadQuietly(backend: InferenceBackend) {
        try {
            backend.unload()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The engine unloads once more at the end of exclusive anyway.
        }
    }
}

private fun Long?.toMb(): Long? = this?.let { it.coerceAtLeast(0) / MIB }

private val IPV4 = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b""")
private val IPV6 = Regex("""(?<![\w.])[0-9A-Fa-f]*(?::[0-9A-Fa-f]*){2,7}(?:%\w+)?""")
private val PATH = Regex("""/[^\s'"`,;:()\[\]{}<>]+""")
private val REPEATED_ELLIPSIS = Regex("…{2,}")

/** Guard against cause loops and very deep chains. */
private const val MAX_CAUSE_DEPTH = 16

/**
 * Short error text for the profile: class name and message of the actual cause (the innermost one in the
 * cause chain, e.g. the engine error beneath the LiteRtLmBackend wrapper), without paths and IP addresses,
 * at most [MAX_ERROR_LENGTH] characters. If the innermost cause has no message, the next outer one is used.
 * The profile is shared and must not reveal any of that.
 */
internal fun errorText(e: Throwable): String {
    val chain = generateSequence(e) { it.cause }.take(MAX_CAUSE_DEPTH).distinct().toList()
    val root = chain.last()
    val name = root::class.simpleName ?: "Error"
    val rawMessage = chain.asReversed().firstNotNullOfOrNull { it.message?.takeIf(String::isNotBlank) }
    // IPv4 first: otherwise part of an IPv4-mapped IPv6 address (::ffff:a.b.c.d) would remain.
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
