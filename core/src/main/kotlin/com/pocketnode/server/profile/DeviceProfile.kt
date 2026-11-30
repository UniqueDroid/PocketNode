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

/** Gewählte Engine-Einstellung: Beschleuniger, CPU-Threads und Speicheranteil. */
@Serializable
data class EngineChoice(val accelerator: Accelerator, val cpuThreads: Int, val memoryFactor: Double)

@Serializable
enum class CandidateOutcome { OK, FAILED, OUT_OF_MEMORY, UNAVAILABLE }

/** Messergebnis eines getesteten Kandidaten. Nicht gemessene Werte bleiben null. */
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
