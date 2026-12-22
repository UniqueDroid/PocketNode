package com.pocketnode.server.profile

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.InMemoryModelCatalog
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.settings.AcceleratorPreference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileCoordinatorTest {
    @TempDir
    lateinit var dir: File

    private val pixel = DeviceIdentity("Google", "Pixel 7 Pro", "cheetah", "Google", "Tensor G2")
    private val model = ModelFile("gemma", "/models/gemma.litertlm", 1000)
    private val logs = java.util.concurrent.CopyOnWriteArrayList<Pair<ServerLog.Level, String>>()
    private val log = ServerLog { level, message, _ -> logs += level to message }

    private fun store(bundled: List<DeviceProfile> = emptyList()) = ProfileStore(
        File(dir, "files"),
        File(dir, "cache"),
        { bundled.map { bundledFileName(it.device) to ProfileJson.encode(it) } },
        log,
    )

    /** Without GPU libraries and NPU: exactly one CPU candidate. */
    private val recordedFingerprints = mutableListOf<String>()
    private val fingerprintRecorded get() = recordedFingerprints.size

    private fun coordinator(store: ProfileStore = store(), litertlm: String = "0.20.0") = ProfileCoordinator(
        store = store,
        identity = pixel,
        capabilities = HardwareCapabilities(File(dir, "npu"), vendorLibDirs = emptyList()),
        threadOptions = listOf(4),
        litertlmVersion = litertlm,
        ramMb = 12000,
        androidApi = 36,
        appVersion = "0.1.0",
        today = { "2026-11-30" },
        log = log,
        recommendedThreads = { 3 },
        recordFingerprint = { recordedFingerprints += it },
    )

    private fun engine(backend: FakeBackend = FakeBackend()) = EngineManager(backend, InMemoryModelCatalog(listOf(model)))

    private fun ProfileCoordinator.optimizerFor(engine: EngineManager, thermal: ThermalLevel = ThermalLevel.NONE) =
        EngineOptimizer(engine, { HeatReading(thermal, null) }, { null }, litertlmVersion, today, thermalPollMs = 1, thermalMaxWaitMs = 1)

    private fun bundledProfile(choice: EngineChoice, litertlm: String = "0.20.0") = DeviceProfile(
        schemaVersion = PROFILE_SCHEMA_VERSION,
        device = pixel,
        ramMb = 12000,
        androidApi = 36,
        appVersion = "0.1.0",
        litertlmVersion = litertlm,
        measuredOn = "2026-11-01",
        tasks = mapOf(TASK_CHAT to TaskProfile(choice, emptyList())),
    )

    @Test
    fun `automatic optimization runs once on an unknown device`() = runBlocking {
        val coordinator = coordinator()
        assertTrue(coordinator.shouldAutoOptimize(model))
        assertEquals(ProfileSource.NONE, coordinator.status.value.source)

        val result = coordinator.optimize(coordinator.optimizerFor(engine()), model, automatic = true)

        assertIs<OptimizationResult.Done>(result)
        assertFalse(coordinator.shouldAutoOptimize(model))
        val status = coordinator.status.value
        assertEquals(ProfileSource.MEASURED, status.source)
        assertEquals("Google Pixel 7 Pro", status.deviceName)
        assertEquals("2026-11-30", status.measuredOn)
        assertNull(status.optimizing)
        assertNull(status.lastProblem)
        assertEquals("gemma.litertlm", status.lastResult?.modelName)
        val local = assertNotNull(store().local())
        assertEquals(Accelerator.CPU, local.tasks.getValue(TASK_CHAT).default?.accelerator)
        assertEquals("0.20.0", local.litertlmVersion)
        assertEquals(12000, local.ramMb)
        // Another model on the same device is no longer measured automatically.
        assertFalse(coordinator.shouldAutoOptimize(ModelFile("other", "/models/other.litertlm", 5)))
        // A new process also finds the saved profile.
        assertEquals(ProfileSource.MEASURED, coordinator().status.value.source)
    }

    @Test
    fun `bundled profile prevents automatic optimization`() {
        val coordinator = coordinator(store(listOf(bundledProfile(EngineChoice(Accelerator.GPU, 4, 1.3)))))
        assertFalse(coordinator.shouldAutoOptimize(model))
        val status = coordinator.status.value
        assertEquals(ProfileSource.BUNDLED_DEVICE, status.source)
        assertEquals("Google Pixel 7 Pro", status.deviceName)
        assertEquals("2026-11-01", status.measuredOn)
        assertEquals(EngineChoice(Accelerator.GPU, 4, 1.3), coordinator.choiceFor(model, AcceleratorPreference.AUTO))
    }

    @Test
    fun `cancel records cancelled and stops automatic runs`() = runBlocking {
        val coordinator = coordinator()
        val engine = engine(FakeBackend(loadDelayMs = 60_000))
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.optimize(coordinator.optimizerFor(engine), model, automatic = true)
        }
        withTimeout(5_000) { coordinator.status.first { it.optimizing != null } }
        coordinator.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(AttemptRecord(AttemptOutcome.CANCELLED, 1), store().attempt(pixel, "gemma.litertlm", 1000))
        assertFalse(coordinator.shouldAutoOptimize(model))
        assertEquals(OptimizationProblem.CANCELLED, coordinator.status.value.lastProblem)
        assertNull(coordinator.status.value.optimizing)
        assertNull(store().local())
        assertFalse(engine.state.value.optimizing)
    }

    @Test
    fun `too warm counts an attempt`() = runBlocking {
        val coordinator = coordinator()
        repeat(3) { run ->
            assertTrue(coordinator.shouldAutoOptimize(model), "Attempt ${run + 1}")
            val result = coordinator.optimize(coordinator.optimizerFor(engine(), ThermalLevel.SEVERE), model, automatic = true)
            assertIs<OptimizationResult.TooWarm>(result)
        }
        assertFalse(coordinator.shouldAutoOptimize(model))
        assertEquals(AttemptRecord(AttemptOutcome.TOO_WARM, 3), store().attempt(pixel, "gemma.litertlm", 1000))
        assertEquals(OptimizationProblem.TOO_WARM, coordinator.status.value.lastProblem)
        assertNull(coordinator.status.value.lastResult?.choice)
        assertNull(store().local())
    }

    @Test
    fun `interrupted attempt is counted on next start`() = runBlocking {
        val coordinator = coordinator()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.optimize(coordinator.optimizerFor(engine(FakeBackend(loadDelayMs = 300))), model, automatic = true)
        }
        withTimeout(5_000) { coordinator.status.first { it.optimizing != null } }
        // A process end now would leave this state behind: the attempt already counts.
        assertEquals(AttemptRecord(AttemptOutcome.INTERRUPTED, 1), store().attempt(pixel, "gemma.litertlm", 1000))
        assertTrue(coordinator().shouldAutoOptimize(model))
        job.join()
        assertEquals(AttemptRecord(AttemptOutcome.SUCCESS, 1), store().attempt(pixel, "gemma.litertlm", 1000))
    }

    @Test
    fun `manual preference keeps the profile factor`() {
        val coordinator = coordinator(store(listOf(bundledProfile(EngineChoice(Accelerator.CPU, 6, 1.5)))))
        assertEquals(EngineChoice(Accelerator.GPU, 6, 1.5), coordinator.choiceFor(model, AcceleratorPreference.GPU))
        assertEquals(EngineChoice(Accelerator.CPU, 6, 1.5), coordinator.choiceFor(model, AcceleratorPreference.CPU))
        assertEquals(EngineChoice(Accelerator.CPU, 6, 1.5), coordinator.choiceFor(model, AcceleratorPreference.AUTO))
    }

    @Test
    fun `a forced accelerator keeps whether the factor was measured for the model`() {
        val measured = ModelMeasurement("gemma.litertlm", 1000, "2026-11-01", "0.20.0", EngineChoice(Accelerator.CPU, 6, 1.5), emptyList())
        val profile = bundledProfile(EngineChoice(Accelerator.GPU, 4, 1.2)).copy(
            tasks = mapOf(TASK_CHAT to TaskProfile(EngineChoice(Accelerator.GPU, 4, 1.2), listOf(measured))),
        )
        val coordinator = coordinator(store(listOf(profile)))
        AcceleratorPreference.entries.forEach { assertTrue(coordinator.choiceFor(model, it)!!.measuredForModel, it.name) }
        // Another model only gets the device default: not measured for it, whatever the setting.
        val other = ModelFile("other", "/models/other.litertlm", 5)
        AcceleratorPreference.entries.forEach { assertFalse(coordinator.choiceFor(other, it)!!.measuredForModel, it.name) }
    }

    @Test
    fun `a measured choice applies its options, a forced other accelerator drops them`() {
        val withOptions = EngineChoice(Accelerator.CPU, 6, 1.5, speculativeDecoding = true, ynnpack = true)
        val measured = ModelMeasurement("gemma.litertlm", 1000, "2026-11-01", "0.20.0", withOptions, emptyList())
        val profile = bundledProfile(EngineChoice(Accelerator.GPU, 4, 1.2)).copy(
            tasks = mapOf(TASK_CHAT to TaskProfile(EngineChoice(Accelerator.GPU, 4, 1.2), listOf(measured))),
        )
        val coordinator = coordinator(store(listOf(profile)))
        val served = withOptions.copy(measuredForModel = true)
        assertEquals(served, coordinator.choiceFor(model, AcceleratorPreference.AUTO))
        // Forcing the accelerator the options were measured on keeps them; another one was never measured with them.
        assertEquals(served, coordinator.choiceFor(model, AcceleratorPreference.CPU))
        assertEquals(EngineChoice(Accelerator.GPU, 6, 1.5, measuredForModel = true), coordinator.choiceFor(model, AcceleratorPreference.GPU))
    }

    @Test
    fun `a profile chosen with speculative decoding is applied on load`() = runBlocking {
        val coordinator = coordinator()
        // Real time: plain 20 ms per token, speculative decoding 5 ms (kept), ADAPTIVE and YNNPACK on top 20 ms (not kept).
        val measuring = FakeBackend(tokenDelayMs = 20, tokenDelayMsWithOptions = { _, o -> if (o.ynnpack || o.speculativeAdaptive) 20L else if (o.speculativeDecoding) 5L else null })
        val result = coordinator.optimize(coordinator.optimizerFor(engine(measuring)), model, automatic = false)
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(EngineOptions(speculativeDecoding = true), measurement.choice?.options)
        assertTrue(measurement.candidates.any { it.speculativeDecoding && it.outcome == CandidateOutcome.OK })

        // The completion log names the kept options.
        assertTrue(
            logs.any { it.first == ServerLog.Level.INFO && "done:" in it.second && "speculative decoding" in it.second },
            logs.toString(),
        )

        // A fresh coordinator reads the stored profile, as after an app restart.
        val serving = FakeBackend()
        val engine = EngineManager(serving, InMemoryModelCatalog(listOf(model)), choiceFor = { coordinator().choiceFor(it, AcceleratorPreference.AUTO) })
        engine.load(model.id)
        assertEquals(EngineOptions(speculativeDecoding = true), serving.loadOptions.single())
    }

    private fun profileWithOptions(profileLitertlm: String, measuredLitertlm: String): Pair<DeviceProfile, EngineChoice> {
        val withOptions = EngineChoice(Accelerator.CPU, 6, 1.5, speculativeDecoding = true)
        val measured = ModelMeasurement("gemma.litertlm", 1000, "2026-11-01", measuredLitertlm, withOptions, emptyList())
        val profile = bundledProfile(EngineChoice(Accelerator.GPU, 4, 1.2), litertlm = profileLitertlm).copy(
            tasks = mapOf(TASK_CHAT to TaskProfile(EngineChoice(Accelerator.GPU, 4, 1.2), listOf(measured))),
        )
        // As served: the model's own measurement.
        return profile to withOptions.copy(measuredForModel = true)
    }

    @Test
    fun `options measured with another engine version are dropped until measured again`() = runBlocking {
        val (outdated, withOptions) = profileWithOptions(profileLitertlm = "0.19.0", measuredLitertlm = "0.19.0")
        val coordinator = coordinator(store(listOf(outdated)), litertlm = "0.20.0")
        val plain = withOptions.withOptions(EngineOptions())
        assertEquals(plain, coordinator.choiceFor(model, AcceleratorPreference.AUTO))
        assertEquals(plain, coordinator.choiceFor(model, AcceleratorPreference.CPU))
        // The engine loads without them.
        val serving = FakeBackend()
        EngineManager(serving, InMemoryModelCatalog(listOf(model)), choiceFor = { coordinator.choiceFor(it, AcceleratorPreference.AUTO) })
            .load(model.id)
        assertEquals(EngineOptions(), serving.loadOptions.single())
        // Logged once, not on every load.
        val warnings = logs.filter { it.first == ServerLog.Level.WARN && "options" in it.second }
        assertEquals(1, warnings.size, logs.toString())
        assertTrue("0.19.0" in warnings.single().second && "0.20.0" in warnings.single().second, warnings.toString())
    }

    @Test
    fun `the measurement's engine version decides, not the profile header`() {
        // A later measurement of another model updated the header; this model's options still come from 0.19.0.
        val (profile, withOptions) = profileWithOptions(profileLitertlm = "0.20.0", measuredLitertlm = "0.19.0")
        val coordinator = coordinator(store(listOf(profile)), litertlm = "0.20.0")
        assertEquals(withOptions.withOptions(EngineOptions()), coordinator.choiceFor(model, AcceleratorPreference.AUTO))
    }

    @Test
    fun `options measured with the running engine version are kept`() {
        val (current, withOptions) = profileWithOptions(profileLitertlm = "0.20.0", measuredLitertlm = "0.20.0")
        val coordinator = coordinator(store(listOf(current)), litertlm = "0.20.0")
        assertEquals(withOptions, coordinator.choiceFor(model, AcceleratorPreference.AUTO))
        assertTrue(logs.none { it.first == ServerLog.Level.WARN && "options" in it.second }, logs.toString())
    }

    @Test
    fun `a refinement skipped because the device is too warm is visible`() = runBlocking {
        val coordinator = coordinator()
        val backend = FakeBackend()
        // Cool for the candidate, too warm afterwards.
        val heat = { HeatReading(if (backend.loadCalls.isEmpty()) ThermalLevel.NONE else ThermalLevel.SEVERE, null) }
        val optimizer = EngineOptimizer(engine(backend), heat, { null }, coordinator.litertlmVersion, coordinator.today, thermalPollMs = 1, thermalMaxWaitMs = 1)
        val result = coordinator.optimize(optimizer, model, automatic = false)
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(EngineChoice(Accelerator.CPU, 4, 1.2), measurement.choice)
        assertTrue(measurement.refinementSkipped)
        assertEquals(true, coordinator.status.value.lastResult?.refinementSkipped)
        assertTrue(store().local()!!.tasks.getValue(TASK_CHAT).models.single().refinementSkipped)
        assertTrue(logs.any { it.first == ServerLog.Level.WARN && "engine options not tried: device too warm" in it.second }, logs.toString())
    }

    @Test
    fun `without profile auto keeps todays behaviour and manual uses recommended threads`() {
        val coordinator = coordinator()
        assertNull(coordinator.choiceFor(model, AcceleratorPreference.AUTO))
        assertEquals(EngineChoice(Accelerator.GPU, 3, 1.2), coordinator.choiceFor(model, AcceleratorPreference.GPU))
        assertEquals(EngineChoice(Accelerator.CPU, 3, 1.2), coordinator.choiceFor(model, AcceleratorPreference.CPU))
    }

    @Test
    fun `engine outdated hint`() {
        val outdated = coordinator(store(listOf(bundledProfile(EngineChoice(Accelerator.GPU, 4, 1.2), litertlm = "0.19.0"))))
        assertTrue(outdated.status.value.engineOutdated)
        val current = coordinator(store(listOf(bundledProfile(EngineChoice(Accelerator.GPU, 4, 1.2), litertlm = "0.20.3"))))
        assertFalse(current.status.value.engineOutdated)
        assertFalse(coordinator().status.value.engineOutdated)
    }

    @Test
    fun `all failed is remembered without a profile`() = runBlocking {
        val coordinator = coordinator()
        val backend = FakeBackend(failAccelerators = setOf(Accelerator.CPU))
        val result = coordinator.optimize(coordinator.optimizerFor(engine(backend)), model, automatic = true)
        assertIs<OptimizationResult.AllFailed>(result)
        assertEquals(AttemptRecord(AttemptOutcome.ALL_FAILED, 1), store().attempt(pixel, "gemma.litertlm", 1000))
        assertFalse(coordinator.shouldAutoOptimize(model))
        assertEquals(OptimizationProblem.ALL_FAILED, coordinator.status.value.lastProblem)
        assertEquals(ProfileSource.NONE, coordinator.status.value.source)
        assertNotNull(coordinator.status.value.lastResult)
        assertNull(store().local())
    }

    @Test
    fun `manual run records no attempt`() = runBlocking {
        val coordinator = coordinator()
        coordinator.optimize(coordinator.optimizerFor(engine(), ThermalLevel.SEVERE), model, automatic = false)
        assertNull(store().attempt(pixel, "gemma.litertlm", 1000))
        assertTrue(coordinator.shouldAutoOptimize(model))
    }

    @Test
    fun `cancellation not by the user leaves the attempts as before`() = runBlocking {
        val store = store()
        store.recordAttempt(pixel, "gemma.litertlm", 1000, AttemptOutcome.TOO_WARM)
        val coordinator = coordinator(store)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.optimize(coordinator.optimizerFor(engine(FakeBackend(loadDelayMs = 60_000))), model, automatic = true)
        }
        withTimeout(5_000) { coordinator.status.first { it.optimizing != null } }
        assertEquals(AttemptRecord(AttemptOutcome.INTERRUPTED, 2), store.attempt(pixel, "gemma.litertlm", 1000))
        job.cancel() // e.g. restart of the server
        job.join()
        assertEquals(AttemptRecord(AttemptOutcome.TOO_WARM, 1), store.attempt(pixel, "gemma.litertlm", 1000))
        assertNull(coordinator.status.value.lastProblem)
        assertTrue(coordinator.shouldAutoOptimize(model))
    }

    @Test
    fun `background cancel saves nothing, keeps the attempts and reports backgrounded`() = runBlocking {
        val store = store()
        store.recordAttempt(pixel, "gemma.litertlm", 1000, AttemptOutcome.TOO_WARM)
        val coordinator = coordinator(store)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.optimize(coordinator.optimizerFor(engine(FakeBackend(loadDelayMs = 60_000))), model, automatic = true)
        }
        withTimeout(5_000) { coordinator.status.first { it.optimizing != null } }
        coordinator.cancelForBackground()
        job.join()

        assertTrue(job.isCancelled)
        // Not a user cancel: no CANCELLED, the attempt does not count, automatic runs remain possible.
        assertEquals(AttemptRecord(AttemptOutcome.TOO_WARM, 1), store.attempt(pixel, "gemma.litertlm", 1000))
        assertTrue(coordinator.shouldAutoOptimize(model))
        assertEquals(OptimizationProblem.BACKGROUNDED, coordinator.status.value.lastProblem)
        assertNull(coordinator.status.value.optimizing)
        assertNull(store.local())
    }

    @Test
    fun `background cancel before the measurement began still reports backgrounded`() {
        val coordinator = coordinator()
        // The measurement with the server stopped is just creating its engine; the coordinator does not know it yet.
        coordinator.cancelForBackground()
        assertEquals(OptimizationProblem.BACKGROUNDED, coordinator.status.value.lastProblem)
        assertNull(store().local())
    }

    @Test
    fun `a local profile of another device is ignored and logged once`() = runBlocking {
        val store = store()
        val foreign = DeviceIdentity("Samsung", "SM-S918B", "dm3q", "Qualcomm", "SM8550")
        store.saveMeasurement(
            bundledProfile(EngineChoice(Accelerator.GPU, 4, 1.2)).copy(device = foreign, tasks = emptyMap()),
            ModelMeasurement("gemma.litertlm", 1000, "2026-11-01", "0.20.0", EngineChoice(Accelerator.GPU, 4, 1.2), emptyList()),
        )
        val coordinator = coordinator(store)

        assertEquals(ProfileSource.NONE, coordinator.status.value.source)
        assertNull(coordinator.status.value.lastResult)
        assertNull(coordinator.choiceFor(model, AcceleratorPreference.AUTO))
        assertTrue(coordinator.shouldAutoOptimize(model))
        coordinator.choiceFor(model, AcceleratorPreference.AUTO)
        assertEquals(1, logs.count { it.first == ServerLog.Level.WARN && "another device" in it.second }, logs.toString())

        // The own measurement replaces it and applies afterwards.
        coordinator.optimize(coordinator.optimizerFor(engine()), model, automatic = false)
        assertEquals(ProfileSource.MEASURED, coordinator.status.value.source)
        assertEquals(pixel, store.local()?.device)
    }

    @Test
    fun `unexpected error is reported as failed`() = runBlocking {
        val coordinator = coordinator()
        // A folder in place of local.json: saving the winner fails.
        File(dir, "files/profiles/local.json").mkdirs()
        val result = runCatching { coordinator.optimize(coordinator.optimizerFor(engine()), model, automatic = true) }
        assertTrue(result.isFailure)
        assertEquals(OptimizationProblem.FAILED, coordinator.status.value.lastProblem)
        assertNull(coordinator.status.value.optimizing)
    }

    @Test
    fun `fingerprint hook runs once after a saved measurement, automatic or manual`() = runBlocking {
        val coordinator = coordinator()
        assertIs<OptimizationResult.Done>(coordinator.optimize(coordinator.optimizerFor(engine()), model, automatic = true))
        assertEquals(1, fingerprintRecorded)
        assertIs<OptimizationResult.Done>(coordinator.optimize(coordinator.optimizerFor(engine()), model, automatic = false))
        assertEquals(2, fingerprintRecorded)
    }

    @Test
    fun `fingerprint hook gets the libraries the run used`() = runBlocking {
        val coordinator = coordinator()
        coordinator.optimize(coordinator.optimizerFor(engine()), model, automatic = false, librariesFingerprint = "old")
        coordinator.optimize(coordinator.optimizerFor(engine()), model, automatic = false)
        assertEquals(listOf("old", ""), recordedFingerprints)
    }

    @Test
    fun `fingerprint hook does not run after too warm, all failed, cancel or an error`() = runBlocking {
        val warm = coordinator()
        assertIs<OptimizationResult.TooWarm>(warm.optimize(warm.optimizerFor(engine(), ThermalLevel.SEVERE), model, automatic = true))
        val failed = coordinator()
        val backend = FakeBackend(failAccelerators = setOf(Accelerator.CPU))
        assertIs<OptimizationResult.AllFailed>(failed.optimize(failed.optimizerFor(engine(backend)), model, automatic = false))

        val cancelled = coordinator()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            cancelled.optimize(cancelled.optimizerFor(engine(FakeBackend(loadDelayMs = 60_000))), model, automatic = false)
        }
        withTimeout(5_000) { cancelled.status.first { it.optimizing != null } }
        cancelled.cancel()
        job.join()

        File(dir, "files/profiles/local.json").mkdirs()
        val broken = coordinator()
        assertTrue(runCatching { broken.optimize(broken.optimizerFor(engine()), model, automatic = false) }.isFailure)
        assertEquals(0, fingerprintRecorded)
    }

    @Test
    fun `a failing fingerprint hook does not fail the optimization`() = runBlocking {
        val coordinator = ProfileCoordinator(
            store = store(), identity = pixel, capabilities = HardwareCapabilities(File(dir, "npu"), vendorLibDirs = emptyList()),
            threadOptions = listOf(4), litertlmVersion = "0.20.0", ramMb = 12000, androidApi = 36, appVersion = "0.1.0",
            today = { "2026-11-30" }, log = log, recommendedThreads = { 3 },
            recordFingerprint = { _ -> error("kaputt") },
        )
        assertIs<OptimizationResult.Done>(coordinator.optimize(coordinator.optimizerFor(engine()), model, automatic = false))
        assertEquals(ProfileSource.MEASURED, coordinator.status.value.source)
    }
}
