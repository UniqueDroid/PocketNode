package com.pocketnode.server.ui

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineError
import com.pocketnode.server.engine.EngineState
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.hardware.DeviceSnapshot
import com.pocketnode.server.hardware.ThermalAction
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.hardware.NetworkAddress
import com.pocketnode.server.service.ServerStatus
import com.pocketnode.server.settings.AcceleratorPreference
import com.pocketnode.server.settings.Settings
import com.pocketnode.server.profile.Candidate
import com.pocketnode.server.profile.OptimizationProgress
import com.pocketnode.server.profile.ProfileSource
import com.pocketnode.server.profile.ProfileStatus
import com.pocketnode.server.hardware.ChargeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import com.pocketnode.server.hardware.LoadProgress
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OverviewViewModelTest {
    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val settings = Settings()
    private val device = DeviceSnapshot(
        socModel = "Tensor G2", cpuCores = 8, recommendedThreads = 4, totalRamMb = 11_500, availableRamMb = 5_100,
        addresses = listOf(NetworkAddress("Tailscale", "100.101.102.103"), NetworkAddress("WLAN", "192.168.1.5")),
    )
    private fun running(accelerator: Accelerator?) = ServerStatus.Running(
        8080,
        EngineState(loaded = accelerator?.let { LoadedModel("gemma", it, 4096) }, waiting = 2, lastTokensPerSecond = 14.2),
    )

    @Test
    fun `addresses combine ip and port with wifi first`() {
        val state = overviewState(running(Accelerator.GPU), settings, device)
        assertEquals(listOf("http://192.168.1.5:8080", "http://100.101.102.103:8080"), state.addresses)
        assertEquals("gemma", state.modelId)
        assertEquals("GPU", state.accelerator)
        assertEquals(14.2, state.tokensPerSecond)
        assertEquals(2, state.queue)
        assertEquals(5_100, state.ramAvailableMb)
        assertEquals(0, state.activeKeys)
    }

    @Test
    fun `overview shows the no-key card with zero keys and the count otherwise`() {
        fun state(totalKeys: Int, activeKeys: Int = 0, authDisabled: Boolean = false) =
            overviewState(running(Accelerator.GPU), settings.copy(authDisabled = authDisabled), device, activeKeys = activeKeys, totalKeys = totalKeys)
        assertEquals(true, state(totalKeys = 0).noKeyCard)
        assertEquals(false, state(totalKeys = 2, activeKeys = 2).noKeyCard)
        // Only blocked keys: the count line (0 active) stays, the keys exist.
        assertEquals(false, state(totalKeys = 1, activeKeys = 0).noKeyCard)
        // Not loaded yet: no card flashing up at startup.
        assertEquals(false, state(totalKeys = -1).noKeyCard)
        // Authentication off: keys are not needed.
        assertEquals(false, state(totalKeys = 0, authDisabled = true).noKeyCard)
    }

    @Test
    fun `the overview counts active keys and shows no secret`() {
        assertEquals(3, overviewState(running(Accelerator.GPU), settings, device, activeKeys = 3).activeKeys)
    }

    @Test
    fun `the typed last error is passed through`() {
        val error = EngineError("model_load_failed", "Model 'gemma' could not be loaded", modelId = "gemma", causeMessage = "x")
        val state = overviewState(ServerStatus.Running(8080, EngineState(lastError = error)), settings, device)
        assertEquals(error, state.lastError)
    }

    private fun running(loaded: Accelerator, requested: Accelerator) = ServerStatus.Running(
        8080,
        EngineState(loaded = LoadedModel("gemma", loaded, 4096), requestedAccelerator = requested),
    )

    @Test
    fun `fallback notice when the requested accelerator was not available`() {
        // GPU by hand or "Automatic" without a profile: the engine requests the GPU, the backend fell back to the CPU.
        val gpu = overviewState(running(Accelerator.CPU, requested = Accelerator.GPU), settings, device)
        assertTrue(gpu.fallbackNotice)
        assertEquals("GPU", gpu.requestedAccelerator)
        val npu = overviewState(running(Accelerator.CPU, requested = Accelerator.NPU), settings, device)
        assertTrue(npu.fallbackNotice)
        assertEquals("NPU", npu.requestedAccelerator)
        assertFalse(overviewState(running(Accelerator.GPU, requested = Accelerator.GPU), settings, device).fallbackNotice)
        assertFalse(overviewState(running(null), settings, device).fallbackNotice)
    }

    @Test
    fun `no fallback notice when the profile chose the CPU under automatic`() {
        val state = overviewState(running(Accelerator.CPU, requested = Accelerator.CPU), settings, device)
        assertEquals(AcceleratorPreference.AUTO, settings.accelerator)
        assertFalse(state.fallbackNotice)
    }

    @Test
    fun `no fallback notice when CPU was chosen`() {
        val state = overviewState(
            running(Accelerator.CPU, requested = Accelerator.CPU), settings.copy(accelerator = AcceleratorPreference.CPU), device,
        )
        assertFalse(state.fallbackNotice)
    }

    @Test
    fun `stopped server shows no addresses`() {
        val state = overviewState(ServerStatus.Stopped, settings, device)
        assertEquals(emptyList(), state.addresses)
        assertEquals(null, state.modelId)
        assertEquals(0, state.queue)
    }

    @Test
    fun `missing local network access shows a warning`() {
        assertTrue(overviewState(running(Accelerator.GPU), settings, device, localNetworkGranted = false).localNetworkWarning)
        assertFalse(overviewState(running(Accelerator.GPU), settings, device, localNetworkGranted = true).localNetworkWarning)
        assertFalse(overviewState(running(Accelerator.GPU), settings, device).localNetworkWarning)
    }

    @Test
    fun `battery optimisation shows a notice`() {
        assertTrue(overviewState(running(Accelerator.GPU), settings, device, batteryOptimized = true).batteryOptimized)
        assertFalse(overviewState(running(Accelerator.GPU), settings, device).batteryOptimized)
    }

    @Test
    fun `thermal warning follows the heat guard`() {
        val running = running(Accelerator.GPU)
        val severe = overviewState(running, settings, device, thermalLevel = ThermalLevel.SEVERE, batteryTempC = 41.5)
        assertFalse(severe.thermalWarning, "SEVERE alone no longer warns")
        assertEquals(41.5, severe.batteryTempC)
        assertEquals(ThermalLevel.SEVERE, severe.thermalLevel)
        assertTrue(overviewState(running, settings, device, batteryTempC = 46.0, heatAction = ThermalAction.REJECT_NEW).thermalWarning)
        assertTrue(overviewState(running, settings, device, batteryTempC = 51.0, heatAction = ThermalAction.ABORT_RUNNING).thermalWarning)
        assertFalse(overviewState(running, settings, device, heatAction = ThermalAction.ADMIT).thermalWarning)
        assertNull(overviewState(running, settings, device, thermalLevel = ThermalLevel.CRITICAL, heatAction = ThermalAction.REJECT_NEW).batteryTempC)
    }

    private fun profileStatus(
        source: ProfileSource,
        deviceName: String? = null,
        measuredOn: String? = null,
        optimizing: OptimizationProgress? = null,
    ) = ProfileStatus(source, deviceName, measuredOn, optimizing, lastResult = null, engineOutdated = false, lastProblem = null)

    @Test
    fun `profile line shows bundled device`() {
        val state = overviewState(running(Accelerator.GPU), settings, device, profile = profileStatus(ProfileSource.BUNDLED_DEVICE, "Google Pixel 7 Pro", "2026-11-01"))
        assertEquals(ProfileLine.Bundled("Google Pixel 7 Pro"), state.profileLine)
        val soc = overviewState(running(Accelerator.GPU), settings, device, profile = profileStatus(ProfileSource.BUNDLED_SOC, "Google Pixel 8"))
        assertEquals(ProfileLine.Bundled("Google Pixel 8"), soc.profileLine)
    }

    @Test
    fun `profile line shows the measured date`() {
        val state = overviewState(running(Accelerator.GPU), settings, device, profile = profileStatus(ProfileSource.MEASURED, "Google Pixel 7 Pro", "2026-11-30"))
        assertEquals(ProfileLine.Measured("2026-11-30"), state.profileLine)
    }

    @Test
    fun `profile line shows optimizing progress`() {
        val progress = OptimizationProgress(2, 5, Candidate(Accelerator.GPU, 4))
        val state = overviewState(running(Accelerator.GPU), settings, device, profile = profileStatus(ProfileSource.MEASURED, "x", "2026-11-30", progress))
        assertEquals(ProfileLine.Optimizing(2, 5, Accelerator.GPU), state.profileLine)
    }

    @Test
    fun `profile line is none without a profile`() {
        assertEquals(ProfileLine.None, overviewState(running(Accelerator.GPU), settings, device, profile = profileStatus(ProfileSource.NONE)).profileLine)
        assertEquals(ProfileLine.None, overviewState(running(Accelerator.GPU), settings, device).profileLine)
    }

    private fun chargeViewModel(
        charge: ChargeState,
        dismissed: () -> Boolean = { false },
        save: () -> Unit = {},
    ) = OverviewViewModel(
        status = MutableStateFlow(ServerStatus.Stopped),
        settings = MutableStateFlow(settings),
        snapshot = { device },
        charge = MutableStateFlow(charge),
        chargeHintDismissed = dismissed,
        saveChargeHintDismissed = save,
        startServer = {},
        stopServer = {},
    )

    @Test
    fun `load progress rises with RSS growth and is null otherwise`() = runTest {
        val status = MutableStateFlow<ServerStatus>(ServerStatus.Running(8080, EngineState()))
        var rss = 1_000L
        val vm = OverviewViewModel(
            status = status, settings = MutableStateFlow(settings), snapshot = { device },
            startServer = {}, stopServer = {}, readRss = { rss }, sampleContext = EmptyCoroutineContext,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.loadProgress.collect {} }
        runCurrent()
        assertNull(vm.loadProgress.value)
        status.value = ServerStatus.Running(8080, EngineState(loading = "gemma", loadingRequiredBytes = 400L, loadStartRssBytes = 1_000L))
        runCurrent()
        assertEquals(LoadProgress(0, 400), vm.loadProgress.value)
        rss = 1_200L
        advanceTimeBy(250); runCurrent()
        assertEquals(0.5f, vm.loadProgress.value?.fraction)
        status.value = ServerStatus.Running(8080, EngineState(loaded = LoadedModel("gemma", Accelerator.GPU, 1)))
        runCurrent()
        assertNull(vm.loadProgress.value)
        status.value = ServerStatus.Stopped
        runCurrent()
        assertNull(vm.loadProgress.value)
    }

    @Test
    fun `charge hint reaches the overview state`() = runBlocking<Unit> {
        val shown = chargeViewModel(ChargeState(true, 95, null)).state
        assertTrue(withTimeout(5_000) { shown.first { it != null } }!!.chargeHint)
        val hidden = chargeViewModel(ChargeState(false, 95, null)).state
        assertFalse(withTimeout(5_000) { hidden.first { it != null } }!!.chargeHint)
        assertFalse(overviewState(running(Accelerator.GPU), settings, device).chargeHint)
        assertTrue(overviewState(running(Accelerator.GPU), settings, device, chargeHint = true).chargeHint)
    }

    @Test
    fun `dismiss is remembered`() = runBlocking<Unit> {
        var stored = false
        val vm = chargeViewModel(ChargeState(true, 100, null), dismissed = { stored }, save = { stored = true })
        assertTrue(withTimeout(5_000) { vm.state.first { it != null } }!!.chargeHint)
        vm.dismissChargeHint()
        assertTrue(stored)
        assertFalse(withTimeout(5_000) { vm.state.first { it?.chargeHint == false } }!!.chargeHint)
        // A fresh view model (e.g. after a process restart) reads the stored flag.
        val again = chargeViewModel(ChargeState(true, 100, null), dismissed = { stored })
        assertFalse(withTimeout(5_000) { again.state.first { it != null } }!!.chargeHint)
    }
}
