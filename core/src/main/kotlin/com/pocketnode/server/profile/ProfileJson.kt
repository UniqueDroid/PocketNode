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

    /** Wirft nie: kaputtes JSON oder eine fremde Schemaversion ergibt [ProfileParse.Rejected]. */
    fun decode(text: String): ProfileParse = try {
        val profile = json.decodeFromString(DeviceProfile.serializer(), text)
        if (profile.schemaVersion == PROFILE_SCHEMA_VERSION) {
            ProfileParse.Ok(profile)
        } else {
            ProfileParse.Rejected("Schemaversion ${profile.schemaVersion} wird nicht unterstützt (erwartet $PROFILE_SCHEMA_VERSION)")
        }
    } catch (e: Exception) {
        ProfileParse.Rejected(e.message ?: "Profil nicht lesbar")
    }
}
