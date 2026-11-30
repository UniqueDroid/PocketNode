package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import kotlinx.serialization.Serializable

/** Aktuelle Version des Profilformats. Andere Versionen werden beim Einlesen abgelehnt. */
const val PROFILE_SCHEMA_VERSION = 1

/** Schlüssel der Aufgabe "Chat" in [DeviceProfile.tasks]. */
const val TASK_CHAT = "chat"

/** Kennzeichnet ein Gerät und seinen SoC (aus android.os.Build). */
@Serializable
data class DeviceIdentity(
    val manufacturer: String,
    val model: String,
    val device: String,
    val socManufacturer: String,
    val socModel: String,
)

/** Erlaubte CPU-Threads in einer Engine-Wahl eines Profils. */
val PROFILE_CPU_THREADS = 1..16

/** Erlaubter Speicheranteil in einer Engine-Wahl eines Profils. */
const val MIN_MEMORY_FACTOR = 1.0
const val MAX_MEMORY_FACTOR = 4.0

/** Gewählte Engine-Einstellung: Beschleuniger, CPU-Threads und Speicheranteil. */
@Serializable
data class EngineChoice(val accelerator: Accelerator, val cpuThreads: Int, val memoryFactor: Double)

@Serializable
enum class CandidateOutcome { OK, FAILED, OUT_OF_MEMORY, UNAVAILABLE }

/**
 * Messergebnis eines getesteten Kandidaten. Nicht gemessene Werte bleiben null.
 * [error] ist ein fester Code aus [CandidateErrors] oder ein bereinigter englischer Fehlertext der Engine.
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
 * Feste Fehlercodes in [CandidateResult.error]. Englisch und stabil: Profile landen im öffentlichen Repo und
 * werden international gelesen; die Oberfläche übersetzt bekannte Codes, unbekannte Texte zeigt sie unverändert.
 */
object CandidateErrors {
    /** Keine OpenCL-Bibliothek des Herstellers: GPU nicht gemessen. */
    const val GPU_UNAVAILABLE = "gpu_unavailable"

    /** Keine NPU-Bibliotheken hinzugefügt: NPU nicht gemessen. */
    const val NPU_LIBRARIES_MISSING = "npu_libraries_missing"

    /** Der Messlauf lieferte zu wenige Token für eine Decode-Rate. */
    const val TOO_FEW_TOKENS = "too_few_tokens"

    /** Präfix für zu wenig freien Speicher, siehe [insufficientMemory]. */
    const val INSUFFICIENT_MEMORY = "insufficient_memory"

    /** z. B. "insufficient_memory: 1712 MiB required, 1700 MiB free". */
    fun insufficientMemory(requiredMib: Long, freeMib: Long): String =
        "$INSUFFICIENT_MEMORY: $requiredMib MiB required, $freeMib MiB free"
}

/** Messung eines Modells. [modelName] ist nur ein Dateiname, nie ein Pfad. */
@Serializable
data class ModelMeasurement(
    val modelName: String,
    val sizeBytes: Long,
    val measuredOn: String,
    val litertlmVersion: String,
    val choice: EngineChoice?,
    val candidates: List<CandidateResult>,
)

/** Profil einer Aufgabe: Gerätevorgabe für unbekannte Modelle plus Messungen einzelner Modelle. */
@Serializable
data class TaskProfile(val default: EngineChoice?, val models: List<ModelMeasurement>)

/** Das komplette Geräteprofil, wie es als JSON gespeichert und mitgeliefert wird. */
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
