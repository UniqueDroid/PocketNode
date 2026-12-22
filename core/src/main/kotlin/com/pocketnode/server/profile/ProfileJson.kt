package com.pocketnode.server.profile

import kotlinx.serialization.json.Json

/** Result of reading a profile. */
sealed interface ProfileParse {
    data class Ok(val profile: DeviceProfile) : ProfileParse
    data class Rejected(val reason: String) : ProfileParse
}

/** Reading and writing device profiles as JSON. */
object ProfileJson {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun encode(profile: DeviceProfile): String = json.encodeToString(DeviceProfile.serializer(), profile)

    /**
     * Never throws: broken JSON, a foreign schema version or implausible values yield [ProfileParse.Rejected].
     * Bundled profiles arrive via pull request from strangers; their values control threads and the memory check.
     */
    fun decode(text: String): ProfileParse = try {
        val profile = json.decodeFromString(DeviceProfile.serializer(), text)
        if (profile.schemaVersion == PROFILE_SCHEMA_VERSION) {
            invalidValue(profile)?.let { ProfileParse.Rejected(it) } ?: ProfileParse.Ok(profile)
        } else {
            ProfileParse.Rejected("Schema version ${profile.schemaVersion} is not supported (expected $PROFILE_SCHEMA_VERSION)")
        }
    } catch (e: Exception) {
        ProfileParse.Rejected(e.message ?: "Profile not readable")
    }

    /** Description of the first implausible value, `null` if everything fits. */
    private fun invalidValue(profile: DeviceProfile): String? {
        for ((task, taskProfile) in profile.tasks) {
            taskProfile.default?.let(::invalidChoice)?.let { return "Task $task, default: $it" }
            for (model in taskProfile.models) {
                val where = "Task $task, model ${model.modelName}"
                if (model.sizeBytes < 0) return "$where: sizeBytes ${model.sizeBytes} is negative"
                model.choice?.let(::invalidChoice)?.let { return "$where: $it" }
                for (c in model.candidates) {
                    c.prefillTps?.takeIf(::invalidRate)?.let { return "$where: prefillTps $it invalid" }
                    c.decodeTps?.takeIf(::invalidRate)?.let { return "$where: decodeTps $it invalid" }
                    c.longPrefillTps?.takeIf(::invalidRate)?.let { return "$where: longPrefillTps $it invalid" }
                    c.codeDecodeTps?.takeIf(::invalidRate)?.let { return "$where: codeDecodeTps $it invalid" }
                }
            }
        }
        return null
    }

    private fun invalidChoice(choice: EngineChoice): String? = when {
        choice.cpuThreads !in PROFILE_CPU_THREADS -> "cpuThreads ${choice.cpuThreads} outside $PROFILE_CPU_THREADS"
        !choice.memoryFactor.isFinite() || choice.memoryFactor !in MIN_MEMORY_FACTOR..MAX_MEMORY_FACTOR ->
            "memoryFactor ${choice.memoryFactor} outside $MIN_MEMORY_FACTOR..$MAX_MEMORY_FACTOR"
        else -> null
    }

    private fun invalidRate(tps: Double): Boolean = !tps.isFinite() || tps < 0
}
