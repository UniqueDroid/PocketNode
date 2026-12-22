package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.hardware.recommendedThreads

/** A candidate to measure: accelerator, (relevant for the CPU) thread count and engine options (refinement only). */
data class Candidate(val accelerator: Accelerator, val cpuThreads: Int, val options: EngineOptions = EngineOptions())

private const val NPU_TOLERANCE = 0.9
private const val GPU_OVER_CPU_TOLERANCE = 0.97
private const val DEFAULT_THREADS = 4
private const val MAX_THREAD_OPTION = 8

/** An engine option is kept only if the typical request takes at most this share of the plain winner's time. */
const val OPTION_MAX_TIME_SHARE = 0.95

/** Typical agent request (system prompt, history, tools): this many tokens in … */
const val REFERENCE_PROMPT_TOKENS = 1500

/** … and this many tokens of answer. */
const val REFERENCE_ANSWER_TOKENS = 300

/** Which measured rates count. Results are only comparable when all of them have the rate. */
private class RateBasis(results: List<CandidateResult>) {
    private val withLongPrefill = results.all { it.longPrefillTps.isRate() }
    private val withPrefill = withLongPrefill || results.all { it.prefillTps.isRate() }
    private val withCode = results.all { it.codeDecodeTps.isRate() }

    /**
     * Seconds for the typical request. Reading: the long prompt's rate if all have it, else the short prompt's, else
     * not counted. Writing: the mean of the times for prose and code (speculative decoding can speed up one and slow
     * down the other), or prose alone. [r] needs a decode rate.
     */
    fun seconds(r: CandidateResult): Double {
        val prose = REFERENCE_ANSWER_TOKENS / r.decodeTps!!
        val write = if (withCode) (prose + REFERENCE_ANSWER_TOKENS / r.codeDecodeTps!!) / 2 else prose
        val read = if (withPrefill) REFERENCE_PROMPT_TOKENS / (if (withLongPrefill) r.longPrefillTps!! else r.prefillTps!!) else 0.0
        return read + write
    }
}

private fun Double?.isRate() = this != null && this > 0

/** Seconds for the typical request, or null without a successful prefill and decode measurement. For display. */
fun typicalRequestSeconds(r: CandidateResult): Double? {
    if (r.outcome != CandidateOutcome.OK || !r.decodeTps.isRate()) return null
    if (!r.prefillTps.isRate() && !r.longPrefillTps.isRate()) return null
    return RateBasis(listOf(r)).seconds(r)
}

/**
 * Picks the best setting from a model's measurement results. The yardstick is the total time of a
 * typical request ([REFERENCE_PROMPT_TOKENS] read, [REFERENCE_ANSWER_TOKENS] written). If a successful
 * result lacks the prefill rate, only the write time counts for all. The NPU wins if its speed is at
 * most 10 % below the fastest; the GPU beats the CPU from 97 % of its speed.
 * Only plain results count: refinement results with engine options are decided by [optionPaysOff].
 * Without a successful result there is no winner. The returned choice has no engine options.
 */
fun pickWinner(results: List<CandidateResult>, memoryFactor: Double): EngineChoice? {
    val ok = results.filter { !it.options.any && it.outcome == CandidateOutcome.OK && it.decodeTps != null && it.decodeTps > 0 }
    val basis = RateBasis(ok)
    // Speed = 1 / time of the reference request; larger is better.
    fun speed(r: CandidateResult): Double = 1.0 / basis.seconds(r)
    fun best(a: Accelerator) = ok.filter { it.accelerator == a }.maxByOrNull { speed(it) }
    val cpu = best(Accelerator.CPU)
    val gpu = best(Accelerator.GPU)
    val npu = best(Accelerator.NPU)
    val top = listOfNotNull(cpu, gpu, npu).maxOfOrNull { speed(it) } ?: return null
    val threads = cpu?.cpuThreads ?: DEFAULT_THREADS
    return when {
        npu != null && speed(npu) >= NPU_TOLERANCE * top -> EngineChoice(Accelerator.NPU, threads, memoryFactor)
        gpu != null && (cpu == null || speed(gpu) >= GPU_OVER_CPU_TOLERANCE * speed(cpu)) ->
            EngineChoice(Accelerator.GPU, threads, memoryFactor)
        cpu != null -> EngineChoice(Accelerator.CPU, cpu.cpuThreads ?: DEFAULT_THREADS, memoryFactor)
        else -> null
    }
}

/**
 * Whether the refinement result [option] makes the typical request at least 5 % faster than the plain winner [plain]
 * (time at most [OPTION_MAX_TIME_SHARE] of the plain time). Like [pickWinner], the read time only counts when both
 * have a prefill rate; otherwise the write time alone decides. A result that is not OK never pays off.
 */
fun optionPaysOff(plain: CandidateResult, option: CandidateResult): Boolean {
    if (plain.outcome != CandidateOutcome.OK || option.outcome != CandidateOutcome.OK) return false
    if (!plain.decodeTps.isRate() || !option.decodeTps.isRate()) return false
    val basis = RateBasis(listOf(plain, option))
    return basis.seconds(option) <= OPTION_MAX_TIME_SHARE * basis.seconds(plain)
}

/**
 * Derives the device default from the measurements: accelerator by majority (on a tie the most recent
 * measurement wins), memory share as the maximum, threads from the most recent CPU measurement.
 * A model whose accelerator X failed for lack of memory and which therefore won with something else
 * does not vote against X if another model shows X as the winner. The default carries no engine options: they
 * depend on the model (speculative decoding needs a drafter), so they are never applied to another model.
 */
fun deriveDefault(models: List<ModelMeasurement>): EngineChoice? {
    // Oldest first; equal timestamps keep the list order.
    val ordered = models.withIndex().sortedWith(compareBy({ it.value.measuredOn }, { it.index })).map { it.value }
    val voters = ordered.filter { it.choice != null }
    if (voters.isEmpty()) return null

    val counted = voters.filter { model ->
        val winner = model.choice!!.accelerator
        val oomOn = model.candidates.filter { it.outcome == CandidateOutcome.OUT_OF_MEMORY }.map { it.accelerator }.toSet()
        oomOn.none { x -> x != winner && voters.any { other -> other !== model && other.choice!!.accelerator == x } }
    }.ifEmpty { voters }

    val votes = counted.groupingBy { it.choice!!.accelerator }.eachCount()
    val top = votes.values.max()
    val tied = votes.filterValues { it == top }.keys
    val latestWinner = counted.last { it.choice!!.accelerator in tied }
    val accelerator = latestWinner.choice!!.accelerator

    val cpuThreads = ordered.lastOrNull { m -> m.candidates.any { it.isOkCpu() } }
        ?.candidates?.filter { it.isOkCpu() }?.maxByOrNull { it.decodeTps ?: 0.0 }?.cpuThreads
        ?: latestWinner.choice!!.cpuThreads
    val factor = voters.maxOf { it.choice!!.memoryFactor }
    return EngineChoice(accelerator, cpuThreads, factor)
}

private fun CandidateResult.isOkCpu() =
    accelerator == Accelerator.CPU && outcome == CandidateOutcome.OK && cpuThreads != null && !options.any

/**
 * Memory share from the measured growth relative to the model size, between [MIN_MEMORY_FACTOR] and
 * [MAX_MEMORY_FACTOR]: a profile with a larger factor would be discarded on reading.
 */
fun memoryFactor(growthBytes: Long, sizeBytes: Long): Double {
    if (sizeBytes <= 0) return MIN_MEMORY_FACTOR
    return (growthBytes.toDouble() / sizeBytes).coerceIn(MIN_MEMORY_FACTOR, MAX_MEMORY_FACTOR)
}

/**
 * Thread counts to measure, distinct and ascending, each within 1..8: the recommended count, the number of
 * cores above the slowest frequency (all cores if they are equal) and all cores (at most 8).
 */
fun cpuThreadOptions(maxFreqKhz: List<Long>): List<Int> {
    if (maxFreqKhz.isEmpty()) return listOf(1)
    val slowest = maxFreqKhz.min()
    val fast = maxFreqKhz.count { it > slowest }
    val fastOrAll = if (fast == 0) maxFreqKhz.size else fast
    return setOf(recommendedThreads(maxFreqKhz), fastOrAll, maxFreqKhz.size)
        .map { it.coerceIn(1, MAX_THREAD_OPTION) }
        .distinct()
        .sorted()
}

/** All candidates to measure: one CPU per thread option, plus GPU and NPU if present. */
fun candidates(gpuAvailable: Boolean, npuAvailable: Boolean, threadOptions: List<Int>): List<Candidate> {
    val threads = threadOptions.ifEmpty { listOf(1) }
    val cpu = threads.map { Candidate(Accelerator.CPU, it) }
    val gpu = if (gpuAvailable) listOf(Candidate(Accelerator.GPU, threads.max())) else emptyList()
    val npu = if (npuAvailable) listOf(Candidate(Accelerator.NPU, threads.max())) else emptyList()
    return cpu + gpu + npu
}

/** UNAVAILABLE entries for accelerators that cannot be measured. */
fun unavailableResults(gpuAvailable: Boolean, npuAvailable: Boolean): List<CandidateResult> = buildList {
    if (!gpuAvailable) add(CandidateResult(Accelerator.GPU, null, CandidateOutcome.UNAVAILABLE, error = CandidateErrors.GPU_UNAVAILABLE))
    if (!npuAvailable) add(CandidateResult(Accelerator.NPU, null, CandidateOutcome.UNAVAILABLE, error = CandidateErrors.NPU_LIBRARIES_MISSING))
}

/** Outcome of an optimization attempt. */
enum class AttemptOutcome { CANCELLED, TOO_WARM, INTERRUPTED, ALL_FAILED, SUCCESS }

/** Last attempt and how many there have been so far. */
data class AttemptRecord(val outcome: AttemptOutcome, val attempts: Int)

const val MAX_AUTO_ATTEMPTS = 3

/** Whether automatic optimization should (still) run: only without an attempt or after heat/interruption, at most 3 times. */
fun autoOptimizationDue(record: AttemptRecord?): Boolean {
    if (record == null) return true
    return when (record.outcome) {
        AttemptOutcome.TOO_WARM, AttemptOutcome.INTERRUPTED -> record.attempts < MAX_AUTO_ATTEMPTS
        else -> false
    }
}

/** Whether the major or minor version differs. Unparseable versions count as different unless they are equal. */
fun litertlmVersionDiffers(measured: String, current: String): Boolean {
    fun majorMinor(v: String): Pair<Int, Int>? {
        val parts = v.trim().split('.')
        val major = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: return null
        return major to minor
    }
    val a = majorMinor(measured)
    val b = majorMinor(current)
    return if (a == null || b == null) measured != current else a != b
}

/** Inserts a measurement (replacing the entry with the same name and size) and recomputes the default. */
fun withMeasurement(profile: TaskProfile?, measurement: ModelMeasurement): TaskProfile {
    val existing = profile?.models.orEmpty()
    val index = existing.indexOfFirst { it.modelName == measurement.modelName && it.sizeBytes == measurement.sizeBytes }
    val models = if (index >= 0) existing.toMutableList().also { it[index] = measurement } else existing + measurement
    return TaskProfile(deriveDefault(models), models)
}
