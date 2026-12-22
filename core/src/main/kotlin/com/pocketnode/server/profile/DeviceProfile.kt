package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineOptions
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** Current version of the profile format. Other versions are rejected on reading. */
const val PROFILE_SCHEMA_VERSION = 1

/** Key of the "chat" task in [DeviceProfile.tasks]. */
const val TASK_CHAT = "chat"

/** Identifies a device and its SoC (from android.os.Build). */
@Serializable
data class DeviceIdentity(
    val manufacturer: String,
    val model: String,
    val device: String,
    val socManufacturer: String,
    val socModel: String,
)

/** Allowed CPU threads in an engine choice of a profile. */
val PROFILE_CPU_THREADS = 1..16

/** Allowed memory share in an engine choice of a profile. */
const val MIN_MEMORY_FACTOR = 1.0
const val MAX_MEMORY_FACTOR = 4.0

/**
 * Chosen engine setting: accelerator, CPU threads, memory share and the engine options the optimizer kept.
 * The option fields are optional in the JSON: profiles without them load with the options off.
 */
@Serializable
data class EngineChoice(
    val accelerator: Accelerator,
    val cpuThreads: Int,
    val memoryFactor: Double,
    val speculativeDecoding: Boolean = false,
    val ynnpack: Boolean = false,
    /**
     * [memoryFactor] was measured for the model this choice is for (its own entry in a profile), not a device default or
     * an accelerator setting. Only then does it outrank the factor remembered from an earlier load of that model.
     * Not part of the profile JSON: it says how the choice was picked, not what was measured.
     */
    @Transient val measuredForModel: Boolean = false,
    /** Speculative decoding in mode ADAPTIVE instead of ON; only together with [speculativeDecoding]. */
    val speculativeAdaptive: Boolean = false,
) {
    /** The options to load the engine with. */
    val options: EngineOptions get() = EngineOptions(speculativeDecoding, ynnpack, speculativeAdaptive)

    /** This choice with the given options. */
    fun withOptions(options: EngineOptions): EngineChoice = copy(
        speculativeDecoding = options.speculativeDecoding,
        ynnpack = options.ynnpack,
        speculativeAdaptive = options.speculativeAdaptive,
    )
}

@Serializable
enum class CandidateOutcome { OK, FAILED, OUT_OF_MEMORY, UNAVAILABLE }

/**
 * Measurement result of a tested candidate. Values that were not measured stay null.
 * [error] is a fixed code from [CandidateErrors] or a sanitized English error text from the engine.
 * [speculativeDecoding] and [ynnpack] mark a refinement measurement of the winner with these engine options;
 * plain candidates have both off. [speculativeAdaptive]: speculative decoding in mode ADAPTIVE instead of ON.
 * [prefillTps] and [decodeTps] come from the short prompt and its prose answer; [longPrefillTps] from a prompt of about
 * 1100 tokens (missing if it does not fit the context) and [codeDecodeTps] from a code answer. An option the model or device does not support is [CandidateOutcome.UNAVAILABLE].
 */
@Serializable
data class CandidateResult(
    val accelerator: Accelerator,
    val cpuThreads: Int?,
    val outcome: CandidateOutcome,
    val loadMs: Long? = null,
    val prefillTps: Double? = null,
    val decodeTps: Double? = null,
    val memoryMb: Long? = null,
    val error: String? = null,
    val speculativeDecoding: Boolean = false,
    val ynnpack: Boolean = false,
    val speculativeAdaptive: Boolean = false,
    val longPrefillTps: Double? = null,
    val codeDecodeTps: Double? = null,
) {
    /** The engine options this candidate was measured with. */
    val options: EngineOptions get() = EngineOptions(speculativeDecoding, ynnpack, speculativeAdaptive)
}

/**
 * Fixed error codes in [CandidateResult.error]. English and stable: profiles end up in the public repo and
 * are read internationally; the UI translates known codes and shows unknown texts unchanged.
 */
object CandidateErrors {
    /** No vendor OpenCL library: GPU not measured. */
    const val GPU_UNAVAILABLE = "gpu_unavailable"

    /** No NPU libraries added: NPU not measured. */
    const val NPU_LIBRARIES_MISSING = "npu_libraries_missing"

    /**
     * The measurement run produced too few tokens for a decode rate. Plain code of older profiles; new
     * profiles carry the count, see [tooFewTokens].
     */
    const val TOO_FEW_TOKENS = "too_few_tokens"

    /** e.g. "too_few_tokens: 1 tokens": [tokens] is the number of tokens the measured run produced. */
    fun tooFewTokens(tokens: Int): String = "$TOO_FEW_TOKENS: $tokens tokens"

    /** Prefix for insufficient free memory, see [insufficientMemory]. */
    const val INSUFFICIENT_MEMORY = "insufficient_memory"

    /** z. B. "insufficient_memory: 1712 MiB required, 1700 MiB free". */
    fun insufficientMemory(requiredMib: Long, freeMib: Long): String =
        "$INSUFFICIENT_MEMORY: $requiredMib MiB required, $freeMib MiB free"
}

/**
 * Measurement of a model. [modelName] is only a file name, never a path. [refinementSkipped]: the engine options were
 * not (all) tried because the device did not cool down in time; the choice is the winner without them. Optional in the
 * JSON (default false).
 */
@Serializable
data class ModelMeasurement(
    val modelName: String,
    val sizeBytes: Long,
    val measuredOn: String,
    val litertlmVersion: String,
    val choice: EngineChoice?,
    val candidates: List<CandidateResult>,
    val refinementSkipped: Boolean = false,
)

/** Profile of a task: device default for unknown models plus measurements of individual models. */
@Serializable
data class TaskProfile(val default: EngineChoice?, val models: List<ModelMeasurement>)

/** The complete device profile as it is stored and shipped as JSON. */
@Serializable
data class DeviceProfile(
    val schemaVersion: Int,
    val device: DeviceIdentity,
    val ramMb: Long,
    val androidApi: Int,
    val appVersion: String,
    val litertlmVersion: String,
    val measuredOn: String,
    val tasks: Map<String, TaskProfile>,
)
