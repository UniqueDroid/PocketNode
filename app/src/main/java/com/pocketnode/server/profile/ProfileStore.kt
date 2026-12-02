package com.pocketnode.server.profile

import android.content.Context
import com.pocketnode.server.api.ServerLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Store for device profiles: bundled profiles (from the assets), the locally measured profile
 * (files/profiles/local.json), attempt log (attempts.json) and the export file.
 *
 * [readBundled] returns pairs of file name and JSON text of the bundled profiles.
 */
class ProfileStore(
    filesDir: File,
    private val cacheDir: File,
    private val readBundled: () -> List<Pair<String, String>>,
    private val log: ServerLog,
) {
    private val profilesDir = File(filesDir, "profiles")
    private val localFile = File(profilesDir, "local.json")
    private val backupFile = File(profilesDir, "local.json.bak")
    private val attemptsFile = File(profilesDir, "attempts.json")

    /** Bundled profiles; invalid ones are skipped and logged with a WARN line. */
    fun bundled(): List<DeviceProfile> {
        val entries = try {
            readBundled()
        } catch (e: Exception) {
            log.log(ServerLog.Level.WARN, "Bundled profiles not readable: ${e.message}", e)
            return emptyList()
        }
        return entries.mapNotNull { (name, text) ->
            when (val parsed = ProfileJson.decode(text)) {
                is ProfileParse.Ok -> parsed.profile
                is ProfileParse.Rejected -> {
                    log.log(ServerLog.Level.WARN, "Profile $name skipped: ${parsed.reason}", null)
                    null
                }
            }
        }
    }

    /** The locally measured profile, or null (also if the file is unreadable). */
    fun local(): DeviceProfile? {
        if (!localFile.isFile) return null
        return when (val parsed = ProfileJson.decode(runCatching { localFile.readText() }.getOrDefault(""))) {
            is ProfileParse.Ok -> parsed.profile
            is ProfileParse.Rejected -> {
                log.log(ServerLog.Level.WARN, "Local profile unreadable: ${parsed.reason}", null)
                null
            }
        }
    }

    /**
     * Adds the measurement to the local profile. An existing profile keeps its header data,
     * but takes versions, date, RAM and API from [base]; otherwise [base] applies without its tasks.
     *
     * If the existing profile comes from another device ([isOwnProfile] with `base.device`) or is unreadable,
     * the profile starts anew from [base]. The old file is kept as `local.json.bak` (one per replacement).
     */
    fun saveMeasurement(base: DeviceProfile, measurement: ModelMeasurement) {
        val current = local()
        val existing = current?.takeIf { isOwnProfile(it.device, base.device) }
        if (existing == null && localFile.isFile) {
            val reason = if (current != null) "of another device" else "unreadable"
            log.log(ServerLog.Level.WARN, "Local profile ($reason) is replaced, backup: ${backupFile.name}", null)
            localFile.copyTo(backupFile, overwrite = true)
        }
        val merged = (existing?.copy(
            appVersion = base.appVersion,
            litertlmVersion = base.litertlmVersion,
            measuredOn = base.measuredOn,
            ramMb = base.ramMb,
            androidApi = base.androidApi,
        ) ?: base.copy(tasks = emptyMap()))
        val tasks = merged.tasks + (TASK_CHAT to withMeasurement(merged.tasks[TASK_CHAT], measurement))
        writeAtomically(localFile, ProfileJson.encode(merged.copy(tasks = tasks)))
    }

    fun attempt(identity: DeviceIdentity, modelName: String, sizeBytes: Long): AttemptRecord? =
        readAttempts()[attemptKey(identity, modelName, sizeBytes)]

    /** Heat and interruption count together; every attempt raises the count, the outcome is overwritten. */
    fun recordAttempt(identity: DeviceIdentity, modelName: String, sizeBytes: Long, outcome: AttemptOutcome) {
        val key = attemptKey(identity, modelName, sizeBytes)
        val all = readAttempts()
        writeAttempts(all + (key to AttemptRecord(outcome, (all[key]?.attempts ?: 0) + 1)))
    }

    /** Replaces the entry without counting, e.g. the outcome of the running attempt; `null` removes it. */
    fun setAttempt(identity: DeviceIdentity, modelName: String, sizeBytes: Long, record: AttemptRecord?) {
        val key = attemptKey(identity, modelName, sizeBytes)
        val all = readAttempts()
        writeAttempts(if (record != null) all + (key to record) else all - key)
    }

    private fun writeAttempts(all: Map<String, AttemptRecord>) {
        val json = JsonObject(
            all.mapValues { (_, r) ->
                JsonObject(mapOf("outcome" to JsonPrimitive(r.outcome.name), "attempts" to JsonPrimitive(r.attempts)))
            },
        )
        writeAtomically(attemptsFile, Json.encodeToString(JsonObject.serializer(), json))
    }

    /** Writes the local profile to cacheDir/export/<file name>; null without a local profile. */
    fun exportFile(): File? {
        val profile = local() ?: return null
        val file = File(File(cacheDir, "export"), bundledFileName(profile.device))
        writeAtomically(file, ProfileJson.encode(profile))
        return file
    }

    private fun attemptKey(identity: DeviceIdentity, modelName: String, sizeBytes: Long) =
        "${identity.manufacturer}|${identity.model}|$modelName|$sizeBytes"

    private fun readAttempts(): Map<String, AttemptRecord> = try {
        if (!attemptsFile.isFile) {
            emptyMap()
        } else {
            Json.parseToJsonElement(attemptsFile.readText()).jsonObject.mapValues { (_, v) ->
                val o = v.jsonObject
                AttemptRecord(AttemptOutcome.valueOf(o.getValue("outcome").jsonPrimitive.content), o.getValue("attempts").jsonPrimitive.int)
            }
        }
    } catch (e: Exception) {
        emptyMap()
    }

    private fun writeAtomically(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw java.io.IOException("Could not write ${target.name}")
        }
    }
}

/** Reads the bundled profiles (JSON files in the assets folder profiles) as pairs of file name and text. */
fun readBundledProfiles(context: Context): List<Pair<String, String>> =
    context.assets.list("profiles").orEmpty().filter { it.endsWith(".json") }.map { name ->
        name to context.assets.open("profiles/$name").bufferedReader().use { it.readText() }
    }
