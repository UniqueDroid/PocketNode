package com.pocketnode.server.profile

import kotlinx.serialization.json.Json

/** Ergebnis des Einlesens eines Profils. */
sealed interface ProfileParse {
    data class Ok(val profile: DeviceProfile) : ProfileParse
    data class Rejected(val reason: String) : ProfileParse
}

/** Lesen und Schreiben von Geräteprofilen als JSON. */
object ProfileJson {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun encode(profile: DeviceProfile): String = json.encodeToString(DeviceProfile.serializer(), profile)

    /**
     * Wirft nie: kaputtes JSON, eine fremde Schemaversion oder unplausible Werte ergeben [ProfileParse.Rejected].
     * Mitgelieferte Profile kommen per Pull Request von Fremden; ihre Werte steuern Threads und Speicherprüfung.
     */
    fun decode(text: String): ProfileParse = try {
        val profile = json.decodeFromString(DeviceProfile.serializer(), text)
        if (profile.schemaVersion == PROFILE_SCHEMA_VERSION) {
            invalidValue(profile)?.let { ProfileParse.Rejected(it) } ?: ProfileParse.Ok(profile)
        } else {
            ProfileParse.Rejected("Schemaversion ${profile.schemaVersion} wird nicht unterstützt (erwartet $PROFILE_SCHEMA_VERSION)")
        }
    } catch (e: Exception) {
        ProfileParse.Rejected(e.message ?: "Profil nicht lesbar")
    }

    /** Beschreibung des ersten unplausiblen Werts, `null` wenn alles passt. */
    private fun invalidValue(profile: DeviceProfile): String? {
        for ((task, taskProfile) in profile.tasks) {
            taskProfile.default?.let(::invalidChoice)?.let { return "Aufgabe $task, Vorgabe: $it" }
            for (model in taskProfile.models) {
                val where = "Aufgabe $task, Modell ${model.modelName}"
                if (model.sizeBytes < 0) return "$where: sizeBytes ${model.sizeBytes} ist negativ"
                model.choice?.let(::invalidChoice)?.let { return "$where: $it" }
                for (c in model.candidates) {
                    c.prefillTps?.takeIf(::invalidRate)?.let { return "$where: prefillTps $it ungültig" }
                    c.decodeTps?.takeIf(::invalidRate)?.let { return "$where: decodeTps $it ungültig" }
                }
            }
        }
        return null
    }

    private fun invalidChoice(choice: EngineChoice): String? = when {
        choice.cpuThreads !in PROFILE_CPU_THREADS -> "cpuThreads ${choice.cpuThreads} außerhalb $PROFILE_CPU_THREADS"
        !choice.memoryFactor.isFinite() || choice.memoryFactor !in MIN_MEMORY_FACTOR..MAX_MEMORY_FACTOR ->
            "memoryFactor ${choice.memoryFactor} außerhalb $MIN_MEMORY_FACTOR..$MAX_MEMORY_FACTOR"
        else -> null
    }

    private fun invalidRate(tps: Double): Boolean = !tps.isFinite() || tps < 0
}
