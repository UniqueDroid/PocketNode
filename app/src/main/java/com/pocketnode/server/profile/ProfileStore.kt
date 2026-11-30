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
 * Speicher für Geräteprofile: mitgelieferte Profile (aus den Assets), das lokal gemessene Profil
 * (files/profiles/local.json), Versuchsprotokoll (attempts.json) und die Exportdatei.
 *
 * [readBundled] liefert Paare aus Dateiname und JSON-Text der mitgelieferten Profile.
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

    /** Mitgelieferte Profile; ungültige werden übersprungen und mit einer WARN-Zeile geloggt. */
    fun bundled(): List<DeviceProfile> {
        val entries = try {
            readBundled()
        } catch (e: Exception) {
            log.log(ServerLog.Level.WARN, "Mitgelieferte Profile nicht lesbar: ${e.message}", e)
            return emptyList()
        }
        return entries.mapNotNull { (name, text) ->
            when (val parsed = ProfileJson.decode(text)) {
                is ProfileParse.Ok -> parsed.profile
                is ProfileParse.Rejected -> {
                    log.log(ServerLog.Level.WARN, "Profil $name übersprungen: ${parsed.reason}", null)
                    null
                }
            }
        }
    }

    /** Das lokal gemessene Profil, oder null (auch wenn die Datei unlesbar ist). */
    fun local(): DeviceProfile? {
        if (!localFile.isFile) return null
        return when (val parsed = ProfileJson.decode(runCatching { localFile.readText() }.getOrDefault(""))) {
            is ProfileParse.Ok -> parsed.profile
            is ProfileParse.Rejected -> {
                log.log(ServerLog.Level.WARN, "Lokales Profil unlesbar: ${parsed.reason}", null)
                null
            }
        }
    }

    /**
     * Fügt die Messung dem lokalen Profil hinzu. Ein vorhandenes Profil behält seine Kopfdaten,
     * übernimmt aber Versionen, Datum, RAM und API aus [base]; sonst gilt [base] ohne dessen Aufgaben.
     *
     * Stammt das vorhandene Profil von einem anderen Gerät ([isOwnProfile] mit `base.device`) oder ist es unlesbar,
     * beginnt das Profil neu aus [base]. Die alte Datei bleibt als `local.json.bak` erhalten (eine je Ersetzung).
     */
    fun saveMeasurement(base: DeviceProfile, measurement: ModelMeasurement) {
        val current = local()
        val existing = current?.takeIf { isOwnProfile(it.device, base.device) }
        if (existing == null && localFile.isFile) {
            val reason = if (current != null) "eines anderen Geräts" else "unlesbar"
            log.log(ServerLog.Level.WARN, "Lokales Profil ($reason) wird ersetzt, Sicherung: ${backupFile.name}", null)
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

    /** Hitze und Unterbrechung zählen zusammen; jeder Versuch erhöht die Zahl, der Ausgang wird überschrieben. */
    fun recordAttempt(identity: DeviceIdentity, modelName: String, sizeBytes: Long, outcome: AttemptOutcome) {
        val key = attemptKey(identity, modelName, sizeBytes)
        val all = readAttempts()
        writeAttempts(all + (key to AttemptRecord(outcome, (all[key]?.attempts ?: 0) + 1)))
    }

    /** Ersetzt den Eintrag ohne zu zählen, z. B. den Ausgang des laufenden Versuchs; `null` entfernt ihn. */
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

    /** Schreibt das lokale Profil nach cacheDir/export/<Dateiname>; null ohne lokales Profil. */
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
            throw java.io.IOException("Konnte ${target.name} nicht schreiben")
        }
    }
}

/** Liest die mitgelieferten Profile (JSON-Dateien im Assets-Ordner profiles) als Paare aus Dateiname und Text. */
fun readBundledProfiles(context: Context): List<Pair<String, String>> =
    context.assets.list("profiles").orEmpty().filter { it.endsWith(".json") }.map { name ->
        name to context.assets.open("profiles/$name").bufferedReader().use { it.readText() }
    }
