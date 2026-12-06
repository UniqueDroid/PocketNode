package com.pocketnode.server.profile

import com.pocketnode.server.engine.EngineOptions

/** Where the active engine choice comes from. */
enum class ProfileSource { MEASURED, BUNDLED_DEVICE, BUNDLED_SOC, NONE }

/** Active choice together with the profile it comes from (null for [ProfileSource.NONE]). */
data class ActiveChoice(val choice: EngineChoice?, val source: ProfileSource, val profile: DeviceProfile?)

/**
 * Picks the engine setting: own measurement before a bundled profile of the same device
 * before a bundled profile with the same SoC. Within a profile the model's measurement
 * (name and size) applies with its engine options, otherwise the task's device default without options.
 *
 * A local profile of another device (e.g. restored from a backup) does not count,
 * see [isOwnProfile].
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
        // The default is for other models: engine options depend on the model, so it applies without them.
        return measured?.choice?.copy(measuredForModel = true) ?: taskProfile.default?.withOptions(EngineOptions())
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

/** File name of the bundled profile, e.g. "google-pixel-7-pro.json". */
fun bundledFileName(identity: DeviceIdentity): String {
    fun slug(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
    return "${slug(identity.manufacturer)}-${slug(identity.model)}.json"
}

/**
 * Does a local profile with [profileDevice] come from this device? Manufacturer, model and SoC must
 * match (case-insensitive, as in profile selection); the codename does not count.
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
