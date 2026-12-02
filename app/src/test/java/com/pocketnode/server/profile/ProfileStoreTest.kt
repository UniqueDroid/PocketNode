package com.pocketnode.server.profile

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileStoreTest {
    @TempDir
    lateinit var dir: File

    private val pixel = DeviceIdentity("Google", "Pixel 7 Pro", "cheetah", "Google", "Tensor G2")
    private val logs = mutableListOf<Pair<ServerLog.Level, String>>()
    private val log = ServerLog { level, message, _ -> logs += level to message }

    private fun profile(identity: DeviceIdentity = pixel) = DeviceProfile(
        schemaVersion = PROFILE_SCHEMA_VERSION,
        device = identity,
        ramMb = 12000,
        androidApi = 36,
        appVersion = "0.1.0",
        litertlmVersion = "0.9.0",
        measuredOn = "2026-11-30",
        tasks = emptyMap(),
    )

    private fun measurement(name: String, tps: Double, factor: Double = 1.2) = ModelMeasurement(
        modelName = name,
        sizeBytes = 1000,
        measuredOn = "2026-11-30",
        litertlmVersion = "0.9.0",
        choice = EngineChoice(Accelerator.GPU, 4, factor),
        candidates = listOf(CandidateResult(Accelerator.GPU, 4, CandidateOutcome.OK, decodeTps = tps)),
    )

    private fun store(bundled: List<Pair<String, String>> = emptyList()) =
        ProfileStore(File(dir, "files"), File(dir, "cache"), { bundled }, log)

    @Test
    fun `broken bundled profile is skipped and logged`() {
        val good = ProfileJson.encode(profile())
        val bundled = listOf("google-pixel-7-pro.json" to good, "kaputt.json" to "{ nope")
        val result = store(bundled).bundled()
        assertEquals(1, result.size)
        val warns = logs.filter { it.first == ServerLog.Level.WARN }
        assertEquals(1, warns.size)
        assertTrue("kaputt.json" in warns[0].second)
    }

    @Test
    fun `local measurement is saved and read back`() {
        val s = store()
        assertNull(s.local())
        s.saveMeasurement(profile(), measurement("a.litertlm", 10.0))
        val local = assertNotNull(s.local())
        assertEquals(listOf("a.litertlm"), local.tasks.getValue(TASK_CHAT).models.map { it.modelName })
        assertEquals(Accelerator.GPU, local.tasks.getValue(TASK_CHAT).default?.accelerator)
    }

    @Test
    fun `second measurement keeps the first model`() {
        val s = store()
        s.saveMeasurement(profile(), measurement("a.litertlm", 10.0))
        s.saveMeasurement(profile().copy(appVersion = "0.2.0"), measurement("b.litertlm", 12.0))
        val local = assertNotNull(s.local())
        assertEquals(listOf("a.litertlm", "b.litertlm"), local.tasks.getValue(TASK_CHAT).models.map { it.modelName })
        assertEquals("0.2.0", local.appVersion)
    }

    @Test
    fun `attempts are counted per model`() {
        val s = store()
        assertNull(s.attempt(pixel, "a.litertlm", 1000))
        s.recordAttempt(pixel, "a.litertlm", 1000, AttemptOutcome.TOO_WARM)
        s.recordAttempt(pixel, "a.litertlm", 1000, AttemptOutcome.INTERRUPTED)
        assertEquals(AttemptRecord(AttemptOutcome.INTERRUPTED, 2), s.attempt(pixel, "a.litertlm", 1000))
        assertNull(s.attempt(pixel, "b.litertlm", 1000))
        s.recordAttempt(pixel, "a.litertlm", 1000, AttemptOutcome.SUCCESS)
        assertEquals(AttemptRecord(AttemptOutcome.SUCCESS, 3), s.attempt(pixel, "a.litertlm", 1000))
    }

    @Test
    fun `an attempt can be replaced or removed without counting`() {
        val s = store()
        s.recordAttempt(pixel, "a.litertlm", 1000, AttemptOutcome.INTERRUPTED)
        s.setAttempt(pixel, "a.litertlm", 1000, AttemptRecord(AttemptOutcome.TOO_WARM, 1))
        assertEquals(AttemptRecord(AttemptOutcome.TOO_WARM, 1), s.attempt(pixel, "a.litertlm", 1000))
        s.recordAttempt(pixel, "b.litertlm", 1000, AttemptOutcome.INTERRUPTED)
        s.setAttempt(pixel, "a.litertlm", 1000, null)
        assertNull(s.attempt(pixel, "a.litertlm", 1000))
        assertEquals(AttemptRecord(AttemptOutcome.INTERRUPTED, 1), s.attempt(pixel, "b.litertlm", 1000))
    }

    @Test
    fun `unreadable attempts file counts as empty`() {
        val s = store()
        File(dir, "files/profiles").mkdirs()
        File(dir, "files/profiles/attempts.json").writeText("garbage")
        assertNull(s.attempt(pixel, "a.litertlm", 1000))
        s.recordAttempt(pixel, "a.litertlm", 1000, AttemptOutcome.TOO_WARM)
        assertEquals(1, s.attempt(pixel, "a.litertlm", 1000)?.attempts)
    }

    @Test
    fun `export uses the bundled file name and contains no path`() {
        val s = store()
        assertNull(s.exportFile())
        s.saveMeasurement(profile(), measurement("a.litertlm", 10.0))
        val file = assertNotNull(s.exportFile())
        assertEquals("google-pixel-7-pro.json", file.name)
        assertFalse("/data/" in file.readText())
        assertTrue(ProfileJson.decode(file.readText()) is ProfileParse.Ok)
    }

    @Test
    fun `hardware capabilities detect gpu library and npu libraries`() {
        val vendor = File(dir, "vendor").apply { mkdirs() }
        val npu = File(dir, "npu").apply { mkdirs() }
        val caps = HardwareCapabilities(npu, listOf(File(dir, "missing"), vendor))
        assertFalse(caps.gpuAvailable())
        assertFalse(caps.npuAvailable())
        File(vendor, "libOpenCL-pixel.so").writeText("x")
        File(npu, "readme.txt").writeText("x")
        assertTrue(caps.gpuAvailable())
        assertFalse(caps.npuAvailable())
        File(npu, "libfoo.so").writeText("x")
        assertTrue(caps.npuAvailable())
        assertFalse(HardwareCapabilities(File(dir, "nonexistent"), emptyList()).npuAvailable())
    }

    @Test
    fun `a measurement replaces a local profile of another device and keeps it as backup`() {
        val s = store()
        val foreign = DeviceIdentity("Samsung", "SM-S918B", "dm3q", "Qualcomm", "SM8550")
        s.saveMeasurement(profile(foreign), measurement("fremd.litertlm", 99.0))
        val foreignText = File(dir, "files/profiles/local.json").readText()

        s.saveMeasurement(profile(), measurement("a.litertlm", 10.0))

        val local = assertNotNull(s.local())
        assertEquals(pixel, local.device)
        assertEquals(listOf("a.litertlm"), local.tasks.getValue(TASK_CHAT).models.map { it.modelName })
        assertEquals(foreignText, File(dir, "files/profiles/local.json.bak").readText())
        assertTrue(logs.any { it.first == ServerLog.Level.WARN && "another device" in it.second }, logs.toString())
    }

    @Test
    fun `an unreadable local profile is kept as backup before it is replaced`() {
        val s = store()
        File(dir, "files/profiles").mkdirs()
        File(dir, "files/profiles/local.json").writeText("{ kaputt")

        s.saveMeasurement(profile(), measurement("a.litertlm", 10.0))

        assertNotNull(s.local())
        assertEquals("{ kaputt", File(dir, "files/profiles/local.json.bak").readText())
    }
}
