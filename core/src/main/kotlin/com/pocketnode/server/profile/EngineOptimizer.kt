package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.EngineOptions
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

/** Output tokens per measurement run. */
private const val BENCHMARK_MAX_TOKENS = 64

/** The long prompt only measures reading, so its answer stays short. */
private const val LONG_PROMPT_MAX_TOKENS = 8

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

private fun benchmarkRequest(prompt: String, maxTokens: Int = BENCHMARK_MAX_TOKENS) = GenerationRequest(
    messages = listOf(ChatMessage(Role.USER, prompt)),
    maxTokens = maxTokens,
    sampling = Sampling(topK = 1),
)

/** Fallback when the backend reports no input token count: words of the prompt. */
private fun estimatedTokens(prompt: String) = prompt.split(Regex("\\s+")).count(String::isNotBlank)

/**
 * Progress: candidate [index] (starting at 1) of [total]. During the candidate pass [total] includes the refinements a
 * winner could get; once the winner is known it is exact.
 */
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
 * and picks the winner with [pickWinner]. Then refines the winner: measured again with each mode of speculative decoding, and
 * a CPU winner also with YNNPACK on top of what was kept so far. An option is kept only if [optionPaysOff]; an option
 * the model or device does not support is recorded as [CandidateOutcome.UNAVAILABLE] and changes nothing.
 * Runs entirely inside [EngineManager.exclusive]; requests are rejected in the meantime.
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

    /**
     * Refinement outcome: the measured rows, the options kept on top of the plain winner, and whether steps were
     * [skipped] because the device did not cool down.
     */
    private class Refinement(val rows: List<Measured>, val kept: EngineOptions, val skipped: Boolean = false)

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
        // Both modes of speculative decoding for any winner, YNNPACK only for a CPU winner.
        val planned = candidates.size + 2 + (if (candidates.any { it.accelerator == Accelerator.CPU }) 1 else 0)
        for ((i, candidate) in candidates.withIndex()) {
            onProgress(OptimizationProgress(i + 1, planned, candidate))
            if (!awaitCoolDown()) return@exclusive OptimizationResult.TooWarm(measured.map { it.result } + unavailable)
            measured += measure(backend, model, candidate)
        }
        val plain = pickWinner(measured.map { it.result }, DEFAULT_MEMORY_FACTOR)
        val refinement = plain?.let { refine(backend, model, it, measured, onProgress) } ?: Refinement(emptyList(), EngineOptions())
        // Memory share: every successful plain candidate (any of them may be forced in the settings) and the row of the
        // kept options (they may need more memory, e.g. a drafter). Options that were not kept are never loaded.
        val counted = measured.filter { it.result.outcome == CandidateOutcome.OK } +
            refinement.rows.filter { it.result.outcome == CandidateOutcome.OK && refinement.kept.any && it.result.options == refinement.kept }
        val factor = counted.mapNotNull { it.growthBytes }.maxOfOrNull { memoryFactor(it, model.sizeBytes) } ?: DEFAULT_MEMORY_FACTOR
        val results = measured.map { it.result } + refinement.rows.map { it.result } + unavailable
        val measurement = ModelMeasurement(
            modelName = File(model.path).name,
            sizeBytes = model.sizeBytes,
            measuredOn = today(),
            litertlmVersion = litertlmVersion,
            choice = plain?.copy(memoryFactor = factor)?.withOptions(refinement.kept),
            candidates = results,
            refinementSkipped = refinement.skipped,
        )
        if (measurement.choice != null) OptimizationResult.Done(measurement) else OptimizationResult.AllFailed(measurement)
    }

    /**
     * Measures the [winner] again with engine options: speculative decoding ON, then ADAPTIVE, then (CPU only) YNNPACK on top of what was
     * kept. Each step is compared with the best so far, starting with the plain winner's row in [measured]. Waits for
     * the device to cool down before each step like before a candidate; if it does not, the remaining steps are skipped
     * (not measured is not unavailable, so no rows), the options kept so far stay and [Refinement.skipped] is set.
     */
    private suspend fun refine(
        backend: InferenceBackend,
        model: ModelFile,
        winner: EngineChoice,
        measured: List<Measured>,
        onProgress: (OptimizationProgress) -> Unit,
    ): Refinement {
        val plainRow = measured.map { it.result }.firstOrNull {
            it.outcome == CandidateOutcome.OK && it.accelerator == winner.accelerator &&
                (it.accelerator != Accelerator.CPU || it.cpuThreads == winner.cpuThreads)
        } ?: return Refinement(emptyList(), EngineOptions())
        val adaptive: (EngineOptions) -> EngineOptions = { it.copy(speculativeDecoding = true, speculativeAdaptive = true) }
        val steps = mutableListOf<(EngineOptions) -> EngineOptions>().apply {
            add { it.copy(speculativeDecoding = true) }
            add(adaptive)
            if (winner.accelerator == Accelerator.CPU) add { it.copy(ynnpack = true) }
        }
        var best = plainRow
        var kept = EngineOptions()
        val rows = mutableListOf<Measured>()
        while (steps.isNotEmpty()) {
            val candidate = Candidate(winner.accelerator, winner.cpuThreads, steps.removeFirst()(kept))
            onProgress(OptimizationProgress(measured.size + rows.size + 1, measured.size + rows.size + 1 + steps.size, candidate))
            if (!awaitCoolDown()) return Refinement(rows, kept, skipped = true)
            val row = measure(backend, model, candidate).let { m ->
                // A load or run that fails with the option means the model or device does not support it. The memory of
                // an engine that could not run says nothing useful, so it is not shown either.
                if (m.result.outcome == CandidateOutcome.FAILED) {
                    Measured(m.result.copy(outcome = CandidateOutcome.UNAVAILABLE, memoryMb = null), null)
                } else {
                    m
                }
            }
            rows += row
            // Without a drafter (or without memory for it) the other mode cannot work either; do not load the model again.
            if (row.result.speculativeDecoding && row.result.outcome != CandidateOutcome.OK) steps.remove(adaptive)
            if (optionPaysOff(best, row.result)) {
                best = row.result
                kept = candidate.options
            }
        }
        return Refinement(rows, kept)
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
            return Measured(CandidateResult(candidate.accelerator, threads, CandidateOutcome.OUT_OF_MEMORY, error = error).with(candidate.options), null)
        }

        var loadMs: Long? = null
        var growth: Long? = null
        val measured = try {
            val start = nanoTime()
            backend.load(model, candidate.accelerator, candidate.cpuThreads, strict = true, options = candidate.options)
            loadMs = (nanoTime() - start) / NANOS_PER_MS
            val freeAfterLoad = availableMemoryBytes()
            growth = growthOf(freeBefore, freeAfterLoad, null)
            benchmarkRun(backend, BENCHMARK_PROMPT) // Warm-up (kernel caches), does not count.
            val rates = benchmarkRun(backend, BENCHMARK_PROMPT)
            val usable = rates.decodeTps != null
            val code = if (usable) benchmarkRun(backend, CODE_BENCHMARK_PROMPT) else null
            val long = if (usable) longPromptRun(backend) else null
            // LiteRT maps CPU weights lazily, so much of the memory is only touched during the run.
            growth = growthOf(freeBefore, freeAfterLoad, availableMemoryBytes())
            if (rates.decodeTps != null) {
                Measured(
                    CandidateResult(
                        candidate.accelerator, threads, CandidateOutcome.OK,
                        loadMs = loadMs, prefillTps = rates.prefillTps, decodeTps = rates.decodeTps, memoryMb = growth.toMb(),
                        longPrefillTps = long?.prefillTps, codeDecodeTps = code?.decodeTps,
                    ).with(candidate.options),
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
        CandidateResult(candidate.accelerator, threads, CandidateOutcome.FAILED, loadMs = loadMs, memoryMb = growth.toMb(), error = error)
            .with(candidate.options),
        null,
    )

    /** Reads the long prompt; `null` if it does not fit into the model's context. */
    private suspend fun longPromptRun(backend: InferenceBackend): Rates? = try {
        benchmarkRun(backend, LONG_BENCHMARK_PROMPT, LONG_PROMPT_MAX_TOKENS)
    } catch (_: EngineException.ContextLengthExceeded) {
        null
    }

    /**
     * One run with [prompt]. Time to the first token = prefill, the rest = decode. With speculative decoding one chunk
     * can hold several tokens, so the backend's token count is used when it is larger than the number of chunks.
     */
    private suspend fun benchmarkRun(backend: InferenceBackend, prompt: String, maxTokens: Int = BENCHMARK_MAX_TOKENS): Rates {
        val limit = if (backend.enforcesMaxTokens) null else maxTokens
        var tokens = 0
        var firstTokenAt = 0L
        var doneAt: Long? = null
        var promptTokens: Int? = null
        var completionTokens: Int? = null
        val start = nanoTime()
        backend.generate(benchmarkRequest(prompt, maxTokens)).withLimits(limit, emptyList()).collect { event ->
            when (event) {
                is GenerationEvent.Token -> if (++tokens == 1) firstTokenAt = nanoTime()
                is GenerationEvent.Done -> {
                    doneAt = nanoTime()
                    promptTokens = event.usage?.promptTokens
                    // Without a limit of its own the backend may have generated more than was collected here.
                    if (limit == null) completionTokens = event.usage?.completionTokens
                }
                is GenerationEvent.Started, is GenerationEvent.ToolCalls -> Unit
            }
        }
        if (tokens == 0) return Rates(null, null, 0)
        val end = doneAt ?: nanoTime()
        val inputTokens = promptTokens?.takeIf { it > 0 } ?: estimatedTokens(prompt)
        val prefillNanos = firstTokenAt - start
        val decodeNanos = end - firstTokenAt
        val written = maxOf(tokens, completionTokens ?: 0)
        return Rates(
            prefillTps = if (prefillNanos > 0) inputTokens * NANOS_PER_SECOND / prefillNanos else null,
            decodeTps = if (tokens >= 2 && decodeNanos > 0) (written - 1) * NANOS_PER_SECOND / decodeNanos else null,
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

private fun CandidateResult.with(options: EngineOptions) =
    copy(speculativeDecoding = options.speculativeDecoding, ynnpack = options.ynnpack, speculativeAdaptive = options.speculativeAdaptive)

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
