package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileMatchingTest {
    private val pixel = DeviceIdentity("Google", "Pixel 7 Pro", "cheetah", "Google", "Tensor G2")
    private val pixelSameSoc = DeviceIdentity("Google", "Pixel 7", "panther", "Google", "Tensor G2")
    private val other = DeviceIdentity("Samsung", "SM-S918B", "dm3q", "Qualcomm", "SM8550")

    private val localDefault = EngineChoice(Accelerator.GPU, 4, 0.5)
    private val localModel = EngineChoice(Accelerator.CPU, 6, 0.75)
    private val bundledChoice = EngineChoice(Accelerator.NPU, 2, 0.6)

    private fun profile(id: DeviceIdentity, default: EngineChoice?, models: List<ModelMeasurement> = emptyList()) = DeviceProfile(
        PROFILE_SCHEMA_VERSION, id, 12_000, 35, "0.4.0", "0.9.0", "2026-11-30",
        mapOf(TASK_CHAT to TaskProfile(default, models)),
    )

    private fun measurement(name: String, size: Long, choice: EngineChoice?) =
        ModelMeasurement(name, size, "2026-11-30", "0.9.0", choice, emptyList())

    @Test
    fun `local measurement for this model wins`() {
        val local = profile(pixel, localDefault, listOf(measurement("m.litertlm", 100, localModel)))
        val r = chooseProfile(pixel, local, emptyList(), "m.litertlm", 100)
        assertEquals(ProfileSource.MEASURED, r.source)
        assertEquals(localModel.copy(measuredForModel = true), r.choice)
        assertEquals(local, r.profile)
    }

    @Test
    fun `only the model's own measurement is marked as measured for it`() {
        val local = profile(pixel, localDefault, listOf(measurement("m.litertlm", 100, localModel)))
        assertTrue(chooseProfile(pixel, local, emptyList(), "m.litertlm", 100).choice!!.measuredForModel)
        assertFalse(chooseProfile(pixel, local, emptyList(), "other.litertlm", 5).choice!!.measuredForModel)
        val bundled = profile(pixelSameSoc, bundledChoice, listOf(measurement("m.litertlm", 100, localModel)))
        assertTrue(chooseProfile(pixel, null, listOf(bundled), "m.litertlm", 100).choice!!.measuredForModel)
        assertFalse(chooseProfile(pixel, null, listOf(bundled), "other.litertlm", 5).choice!!.measuredForModel)
    }

    @Test
    fun `local default applies to an unmeasured model`() {
        val local = profile(pixel, localDefault, listOf(measurement("m.litertlm", 100, localModel)))
        val r = chooseProfile(pixel, local, emptyList(), "other.litertlm", 5)
        assertEquals(ProfileSource.MEASURED, r.source)
        assertEquals(localDefault, r.choice)
    }

    @Test
    fun `a measured choice keeps its options, a device default applies without them`() {
        val measured = EngineChoice(Accelerator.CPU, 6, 0.75, speculativeDecoding = true, ynnpack = true)
        // Options depend on the model (speculative decoding needs a drafter): a default never carries them to another model.
        val default = EngineChoice(Accelerator.GPU, 4, 1.5, speculativeDecoding = true)
        val local = profile(pixel, default, listOf(measurement("m.litertlm", 100, measured)))
        assertEquals(measured.copy(measuredForModel = true), chooseProfile(pixel, local, emptyList(), "m.litertlm", 100).choice)
        assertEquals(EngineChoice(Accelerator.GPU, 4, 1.5), chooseProfile(pixel, local, emptyList(), "other.litertlm", 5).choice)
        val bundled = profile(pixelSameSoc, default)
        assertEquals(EngineChoice(Accelerator.GPU, 4, 1.5), chooseProfile(pixel, null, listOf(bundled), "other.litertlm", 5).choice)
    }

    @Test
    fun `same name but other size falls back to the device default`() {
        val local = profile(pixel, localDefault, listOf(measurement("m.litertlm", 100, localModel)))
        val r = chooseProfile(pixel, local, emptyList(), "m.litertlm", 101)
        assertEquals(localDefault, r.choice)
    }

    @Test
    fun `bundled profile for the same device`() {
        val bundled = profile(DeviceIdentity("GOOGLE", "pixel 7 pro", "x", "Other", "Other"), bundledChoice)
        val r = chooseProfile(pixel, null, listOf(bundled), "m.litertlm", 1)
        assertEquals(ProfileSource.BUNDLED_DEVICE, r.source)
        assertEquals(bundledChoice, r.choice)
        assertEquals(bundled, r.profile)
    }

    @Test
    fun `bundled profile for the same soc`() {
        val bundled = profile(pixelSameSoc, bundledChoice)
        val r = chooseProfile(pixel, null, listOf(bundled, profile(other, null)), "m.litertlm", 1)
        assertEquals(ProfileSource.BUNDLED_SOC, r.source)
        assertEquals(bundledChoice, r.choice)
    }

    @Test
    fun `soc match ignores case`() {
        val bundled = profile(pixelSameSoc.copy(socManufacturer = "GOOGLE", socModel = "tensor g2"), bundledChoice)
        assertEquals(ProfileSource.BUNDLED_SOC, chooseProfile(pixel, null, listOf(bundled), "m", 1).source)
    }

    @Test
    fun `device match beats soc match`() {
        val soc = profile(pixelSameSoc, EngineChoice(Accelerator.CPU, 1, 0.1))
        val device = profile(pixel, bundledChoice)
        val r = chooseProfile(pixel, null, listOf(soc, device), "m.litertlm", 1)
        assertEquals(ProfileSource.BUNDLED_DEVICE, r.source)
        assertEquals(bundledChoice, r.choice)
    }

    @Test
    fun `nothing matches`() {
        val r = chooseProfile(pixel, null, listOf(profile(other, bundledChoice)), "m.litertlm", 1)
        assertEquals(ProfileSource.NONE, r.source)
        assertNull(r.choice)
        assertNull(r.profile)
    }

    @Test
    fun `bundledFileName normalizes manufacturer and model`() {
        assertEquals("google-pixel-7-pro.json", bundledFileName(pixel))
        assertEquals("samsung-sm-s918b.json", bundledFileName(other.copy(model = " SM-S918B ")))
        assertEquals("a-b.json", bundledFileName(other.copy(manufacturer = "A!!", model = "(B)")))
    }

    @Test
    fun `a local profile of another device is ignored`() {
        val bundled = profile(pixel, bundledChoice)
        // e.g. restored from a backup of another phone
        for (foreign in listOf(other, pixelSameSoc, pixel.copy(socModel = "Tensor G3"), pixel.copy(socManufacturer = "Samsung"))) {
            val local = profile(foreign, localDefault)
            val r = chooseProfile(pixel, local, listOf(bundled), "m.litertlm", 1)
            assertEquals(ProfileSource.BUNDLED_DEVICE, r.source, "local profile of $foreign")
            assertEquals(bundledChoice, r.choice)
            val none = chooseProfile(pixel, local, emptyList(), "m.litertlm", 1)
            assertEquals(ProfileSource.NONE, none.source, "local profile of $foreign")
        }
    }

    @Test
    fun `the own local profile matches regardless of case and codename`() {
        val local = profile(DeviceIdentity("GOOGLE", "pixel 7 pro", "other", "google", "TENSOR G2"), localDefault)
        assertTrue(isOwnProfile(local.device, pixel))
        assertEquals(ProfileSource.MEASURED, chooseProfile(pixel, local, emptyList(), "m.litertlm", 1).source)
        assertFalse(isOwnProfile(other, pixel))
    }
}
