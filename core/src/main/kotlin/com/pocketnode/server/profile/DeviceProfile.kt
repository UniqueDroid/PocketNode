package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import kotlinx.serialization.Serializable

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

/** Chosen engine setting: accelerator, CPU threads and memory share. */
@Serializable
data class EngineChoice(val accelerator: Accelerator, val cpuThreads: Int, val memoryFactor: Double)

@Serializable
enum class CandidateOutcome { OK, FAILED, OUT_OF_MEMORY, UNAVAILABLE }

/**
 * Measurement result of a tested candidate. Values that were not measured stay null.
 * [error] is a fixed code from [CandidateErrors] or a sanitized English error text from the engine.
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
)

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

/** Measurement of a model. [modelName] is only a file name, never a path. */
@Serializable
data class ModelMeasurement(
    val modelName: String,
    val sizeBytes: Long,
    val measuredOn: String,
    val litertlmVersion: String,
    val choice: EngineChoice?,
    val candidates: List<CandidateResult>,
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
