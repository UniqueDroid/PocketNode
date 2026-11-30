package com.pocketnode.server.profile

/** Woher die aktive Engine-Wahl stammt. */
enum class ProfileSource { MEASURED, BUNDLED_DEVICE, BUNDLED_SOC, NONE }

/** Aktive Wahl samt dem Profil, aus dem sie stammt (null bei [ProfileSource.NONE]). */
data class ActiveChoice(val choice: EngineChoice?, val source: ProfileSource, val profile: DeviceProfile?)

/**
 * Wählt die Engine-Einstellung: eigene Messung vor mitgeliefertem Profil desselben Geräts
 * vor mitgeliefertem Profil mit gleichem SoC. Innerhalb eines Profils gilt die Messung des
 * Modells (Name und Größe), sonst die Gerätevorgabe der Aufgabe.
 *
 * Ein lokales Profil eines anderen Geräts (z. B. aus einer Sicherung wiederhergestellt) zählt nicht,
 * siehe [isOwnProfile].
 */
fun chooseProfile(
    identity: DeviceIdentity,
    local: DeviceProfile?,
    bundled: List<DeviceProfile>,
    modelName: String,
    sizeBytes: Long,
    task: String = TASK_CHAT,
): ActiveChoice {
    fun pick(profile: DeviceProfile): EngineChoice? {
        val taskProfile = profile.tasks[task] ?: return null
        val measured = taskProfile.models.firstOrNull { it.modelName == modelName && it.sizeBytes == sizeBytes }
        return measured?.choice ?: taskProfile.default
    }

    local?.takeIf { isOwnProfile(it.device, identity) }?.let { p -> pick(p)?.let { return ActiveChoice(it, ProfileSource.MEASURED, p) } }
    bundled.filter { sameDevice(it.device, identity) }.forEach { p ->
        pick(p)?.let { return ActiveChoice(it, ProfileSource.BUNDLED_DEVICE, p) }
    }
    bundled.filter { sameSoc(it.device, identity) }.forEach { p ->
        pick(p)?.let { return ActiveChoice(it, ProfileSource.BUNDLED_SOC, p) }
    }
    return ActiveChoice(null, ProfileSource.NONE, null)
}

/** Dateiname des mitgelieferten Profils, z. B. "google-pixel-7-pro.json". */
fun bundledFileName(identity: DeviceIdentity): String {
    fun slug(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
    return "${slug(identity.manufacturer)}-${slug(identity.model)}.json"
}

/**
 * Stammt ein lokales Profil mit [profileDevice] von diesem Gerät? Hersteller, Modell und SoC müssen
 * übereinstimmen (ohne Groß-/Kleinschreibung, wie bei der Profilwahl); der Codename zählt nicht.
 */
fun isOwnProfile(profileDevice: DeviceIdentity, identity: DeviceIdentity): Boolean =
    sameDevice(profileDevice, identity) &&
        profileDevice.socManufacturer.equals(identity.socManufacturer, ignoreCase = true) &&
        profileDevice.socModel.equals(identity.socModel, ignoreCase = true)

private fun sameDevice(a: DeviceIdentity, b: DeviceIdentity) =
    a.manufacturer.equals(b.manufacturer, ignoreCase = true) && a.model.equals(b.model, ignoreCase = true)

private fun sameSoc(a: DeviceIdentity, b: DeviceIdentity) =
    a.socManufacturer.isNotBlank() && a.socModel.isNotBlank() &&
        a.socManufacturer.equals(b.socManufacturer, ignoreCase = true) && a.socModel.equals(b.socModel, ignoreCase = true)
