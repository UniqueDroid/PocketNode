package com.pocketnode.server.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.pocketnode.server.R
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.profile.CandidateErrors
import com.pocketnode.server.profile.CandidateOutcome
import com.pocketnode.server.profile.CandidateResult
import com.pocketnode.server.profile.EngineChoice
import com.pocketnode.server.profile.ModelMeasurement
import com.pocketnode.server.profile.NpuImportProblem
import com.pocketnode.server.profile.OptimizationProblem
import java.util.Locale

/** Texts for profile and optimization. The data layer never yields prose, only values and codes. */
@Composable
fun profileLineText(line: ProfileLine): String = when (line) {
    is ProfileLine.Bundled -> stringResource(R.string.profile_bundled, line.deviceName)
    is ProfileLine.Measured -> stringResource(R.string.profile_measured, line.date)
    ProfileLine.None -> stringResource(R.string.profile_none)
    is ProfileLine.Optimizing -> stringResource(R.string.profile_optimizing, line.index, line.total)
}

@StringRes
fun optimizationProblemText(problem: OptimizationProblem): Int = when (problem) {
    OptimizationProblem.TOO_WARM -> R.string.opt_problem_too_warm
    OptimizationProblem.ALL_FAILED -> R.string.opt_problem_all_failed
    OptimizationProblem.CANCELLED -> R.string.opt_problem_cancelled
    OptimizationProblem.BACKGROUNDED -> R.string.opt_problem_backgrounded
    OptimizationProblem.FAILED -> R.string.opt_problem_failed
}

@StringRes
fun npuImportProblemText(problem: NpuImportProblem): Int = when (problem) {
    NpuImportProblem.NOT_ARM64 -> R.string.npu_problem_not_arm64
    NpuImportProblem.NO_LIBRARY_IN_ZIP -> R.string.npu_problem_no_library_in_zip
    NpuImportProblem.UNSAFE_ZIP_ENTRY -> R.string.npu_problem_unsafe_zip_entry
    NpuImportProblem.TOO_LARGE -> R.string.npu_problem_too_large
    NpuImportProblem.READ_FAILED -> R.string.npu_problem_read_failed
}

@StringRes
fun candidateOutcomeText(outcome: CandidateOutcome): Int = when (outcome) {
    CandidateOutcome.OK -> R.string.opt_outcome_ok
    CandidateOutcome.FAILED -> R.string.opt_outcome_failed
    CandidateOutcome.OUT_OF_MEMORY -> R.string.opt_outcome_oom
    CandidateOutcome.UNAVAILABLE -> R.string.opt_outcome_unavailable
}

/** Addition to the result of a candidate: a known code is translated, otherwise the (English) engine text unchanged. */
sealed interface CandidateErrorDetail {
    data class Localized(@StringRes val text: Int, val args: List<Long> = emptyList()) : CandidateErrorDetail
    data class Raw(val text: String) : CandidateErrorDetail
}

private val INSUFFICIENT_MEMORY_DETAIL = Regex("""${CandidateErrors.INSUFFICIENT_MEMORY}: (\d+) MiB required, (\d+) MiB free""")

private val TOO_FEW_TOKENS_DETAIL = Regex("""${CandidateErrors.TOO_FEW_TOKENS}: (\d+) tokens""")

fun candidateErrorDetail(error: String?): CandidateErrorDetail? {
    val text = error?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when (text) {
        CandidateErrors.GPU_UNAVAILABLE -> CandidateErrorDetail.Localized(R.string.opt_error_gpu_unavailable)
        CandidateErrors.NPU_LIBRARIES_MISSING -> CandidateErrorDetail.Localized(R.string.opt_error_npu_libraries_missing)
        CandidateErrors.TOO_FEW_TOKENS -> CandidateErrorDetail.Localized(R.string.opt_error_too_few_tokens)
        else -> INSUFFICIENT_MEMORY_DETAIL.matchEntire(text)?.let { m ->
            CandidateErrorDetail.Localized(R.string.opt_error_insufficient_memory, listOf(m.groupValues[1].toLong(), m.groupValues[2].toLong()))
        } ?: TOO_FEW_TOKENS_DETAIL.matchEntire(text)?.let { m ->
            CandidateErrorDetail.Localized(R.string.opt_error_too_few_tokens_count, listOf(m.groupValues[1].toLong()))
        } ?: CandidateErrorDetail.Raw(text)
    }
}

@Composable
fun candidateErrorText(detail: CandidateErrorDetail): String = when (detail) {
    is CandidateErrorDetail.Localized -> stringResource(detail.text, *detail.args.toTypedArray())
    is CandidateErrorDetail.Raw -> detail.text
}

/** "GPU", "NPU" or "CPU · threads: 4"; with engine options e.g. "CPU · threads: 4 + speculative decoding + YNNPACK". */
@Composable
fun candidateLabel(accelerator: Accelerator, cpuThreads: Int?, options: EngineOptions = EngineOptions()): String {
    val base = if (accelerator == Accelerator.CPU && cpuThreads != null) stringResource(R.string.opt_candidate_cpu, cpuThreads)
    else accelerator.name
    return candidateOptionTexts(options).fold(base) { label, option ->
        stringResource(R.string.opt_candidate_with_options, label, stringResource(option))
    }
}

@Composable
fun candidateLabel(result: CandidateResult): String = candidateLabel(result.accelerator, result.cpuThreads, result.options)

/** Names of the engine options a candidate was measured with, in a fixed order: speculative decoding, YNNPACK. */
fun candidateOptionTexts(options: EngineOptions): List<Int> = listOfNotNull(
    (if (options.speculativeAdaptive) R.string.opt_candidate_speculative_adaptive else R.string.opt_candidate_speculative)
        .takeIf { options.speculativeDecoding },
    R.string.opt_candidate_ynnpack.takeIf { options.ynnpack },
)

/** "Speculative decoding on", "YNNPACK on" for the engine options the winner keeps; empty without options. */
fun winnerOptionTexts(choice: EngineChoice): List<Int> = listOfNotNull(
    (if (choice.speculativeAdaptive) R.string.opt_winner_speculative_adaptive else R.string.opt_winner_speculative_on)
        .takeIf { choice.speculativeDecoding },
    R.string.opt_winner_ynnpack_on.takeIf { choice.ynnpack },
)

/** "Winner: CPU, threads: 4, memory factor 0.80". */
@Composable
fun winnerText(choice: EngineChoice): String {
    val factor = String.format(Locale.ROOT, "%.2f", choice.memoryFactor)
    return if (choice.accelerator == Accelerator.CPU) stringResource(R.string.opt_winner_cpu, choice.cpuThreads, factor)
    else stringResource(R.string.opt_winner_other, choice.accelerator.name, factor)
}

/** A result cell: number with unit or "–". */
fun oneDecimal(value: Double): String = String.format(Locale.getDefault(), "%.1f", value)

/** Hint under the result when the engine options were not tried because the device stayed too warm; else `null`. */
fun refinementHint(measurement: ModelMeasurement): Int? =
    R.string.opt_options_not_tested.takeIf { measurement.refinementSkipped }
