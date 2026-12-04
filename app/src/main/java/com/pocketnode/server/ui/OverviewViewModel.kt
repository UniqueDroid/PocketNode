package com.pocketnode.server.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineError
import com.pocketnode.server.hardware.ChargeState
import com.pocketnode.server.hardware.LoadProgress
import com.pocketnode.server.hardware.loadProgressFlow
import com.pocketnode.server.hardware.loadStart
import kotlinx.coroutines.flow.map
import com.pocketnode.server.hardware.DeviceSnapshot
import com.pocketnode.server.hardware.NetworkAddress
import com.pocketnode.server.hardware.chargeHintVisible
import com.pocketnode.server.hardware.ThermalAction
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.profile.OptimizationProgress
import com.pocketnode.server.profile.ProfileSource
import com.pocketnode.server.profile.ProfileStatus
import kotlinx.coroutines.flow.MutableStateFlow
import com.pocketnode.server.service.ServerStatus
import com.pocketnode.server.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The profile row of the overview. The UI turns it into text. */
sealed interface ProfileLine {
    /** Bundled profile for this device or this chip. */
    data class Bundled(val deviceName: String) : ProfileLine

    /** Measured on this device on [date] (ISO). */
    data class Measured(val date: String) : ProfileLine
    data object None : ProfileLine
    data class Optimizing(val index: Int, val total: Int, val accelerator: Accelerator) : ProfileLine
}

/** While an optimization runs, the row shows its progress, otherwise the applicable profile. */
fun profileLine(status: ProfileStatus): ProfileLine {
    val run: OptimizationProgress? = status.optimizing
    if (run != null) return ProfileLine.Optimizing(run.index, run.total, run.candidate.accelerator)
    return when (status.source) {
        ProfileSource.BUNDLED_DEVICE, ProfileSource.BUNDLED_SOC -> ProfileLine.Bundled(status.deviceName.orEmpty())
        ProfileSource.MEASURED -> status.measuredOn?.let { ProfileLine.Measured(it) } ?: ProfileLine.None
        ProfileSource.NONE -> ProfileLine.None
    }
}

data class OverviewUiState(
    val status: ServerStatus,
    /** "http://<ip>:<port>", Wi-Fi first, then Tailscale. Empty while the server is not running. */
    val addresses: List<String>,
    val modelId: String?,
    /** "GPU" or "CPU", from the model actually loaded. */
    val accelerator: String?,
    /** The engine requested [requestedAccelerator], the backend loaded the model on a different accelerator. */
    val fallbackNotice: Boolean,
    /** "GPU", "NPU" or "CPU": the accelerator requested for the loaded model. */
    val requestedAccelerator: String? = null,
    val tokensPerSecond: Double?,
    val queue: Int,
    val loading: String?,
    val lastError: EngineError?,
    val ramAvailableMb: Long,
    val ramTotalMb: Long,
    val socModel: String,
    /** API keys that are not blocked. The secrets are not stored, so the overview can only count them. */
    val activeKeys: Int,
    val authDisabled: Boolean,
    /** No key exists yet and authentication is on: the overview offers to create the first key. */
    val noKeyCard: Boolean = false,
    /** The "Local network" permission is missing: devices on the same network cannot reach the server. */
    val localNetworkWarning: Boolean = false,
    val thermalLevel: ThermalLevel = ThermalLevel.NONE,
    /** The heat guard rejects new requests or aborts running ones (level or battery temperature too high). */
    val thermalWarning: Boolean = false,
    val batteryTempC: Double? = null,
    /** Android may throttle the app in the background. */
    val batteryOptimized: Boolean = false,
    val profileLine: ProfileLine = ProfileLine.None,
    /** Show the "limit charging for continuous operation" hint. */
    val chargeHint: Boolean = false,
)

/** Wi-Fi first, then Ethernet, then the rest (Tailscale). */
fun orderedAddresses(addresses: List<NetworkAddress>): List<NetworkAddress> =
    addresses.sortedBy { if (it.label == "WLAN") 0 else if (it.label == "Ethernet") 1 else 2 }

fun overviewState(
    status: ServerStatus,
    settings: Settings,
    device: DeviceSnapshot,
    localNetworkGranted: Boolean = true,
    thermalLevel: ThermalLevel = ThermalLevel.NONE,
    batteryTempC: Double? = null,
    heatAction: ThermalAction = ThermalAction.ADMIT,
    batteryOptimized: Boolean = false,
    profile: ProfileStatus? = null,
    chargeHint: Boolean = false,
    activeKeys: Int = 0,
    /** All keys, blocked or not; -1 while the keys are not loaded yet (no card then). */
    totalKeys: Int = -1,
): OverviewUiState {
    val running = status as? ServerStatus.Running
    val engine = running?.engine
    val loaded = engine?.loaded
    val ordered = orderedAddresses(device.addresses)
    return OverviewUiState(
        status = status,
        addresses = if (running == null) emptyList() else ordered.map { "http://${it.ip}:${running.port}" },
        modelId = loaded?.id,
        accelerator = loaded?.accelerator?.name,
        // Only if the backend fell back: if the profile picks the CPU under "Automatic", that is no fallback.
        fallbackNotice = loaded != null && engine.requestedAccelerator != null && loaded.accelerator != engine.requestedAccelerator,
        requestedAccelerator = engine?.requestedAccelerator?.takeIf { loaded != null }?.name,
        tokensPerSecond = engine?.lastTokensPerSecond,
        queue = engine?.waiting ?: 0,
        loading = engine?.loading,
        lastError = engine?.lastError,
        ramAvailableMb = device.availableRamMb,
        ramTotalMb = device.totalRamMb,
        socModel = device.socModel,
        activeKeys = activeKeys,
        authDisabled = settings.authDisabled,
        noKeyCard = totalKeys == 0 && !settings.authDisabled,
        localNetworkWarning = !localNetworkGranted,
        thermalLevel = thermalLevel,
        thermalWarning = heatAction != ThermalAction.ADMIT,
        batteryTempC = batteryTempC,
        batteryOptimized = batteryOptimized,
        profileLine = profile?.let(::profileLine) ?: ProfileLine.None,
        chargeHint = chargeHint,
    )
}

private const val DEVICE_REFRESH_MS = 5_000L

private data class DevicePoll(
    val device: DeviceSnapshot,
    val localNetwork: Boolean,
    val batteryOptimized: Boolean,
    val activeKeys: Int,
    val totalKeys: Int,
)

class OverviewViewModel(
    status: StateFlow<ServerStatus>,
    settings: Flow<Settings>,
    snapshot: () -> DeviceSnapshot,
    localNetworkGranted: () -> Boolean = { true },
    heat: StateFlow<HeatReading> = MutableStateFlow(HeatReading(ThermalLevel.NONE, null)),
    heatAction: StateFlow<ThermalAction> = MutableStateFlow(ThermalAction.ADMIT),
    batteryOptimized: () -> Boolean = { false },
    /** Number of active API keys; polled with the device data. */
    activeKeys: () -> Int = { 0 },
    /** Number of all API keys, -1 while they are not loaded; polled with the device data. */
    totalKeys: () -> Int = { -1 },
    profile: StateFlow<ProfileStatus> = MutableStateFlow(noProfileStatus()),
    charge: StateFlow<ChargeState> = MutableStateFlow(ChargeState(charging = false, levelPercent = null, limited = null)),
    chargeHintDismissed: () -> Boolean = { false },
    private val saveChargeHintDismissed: () -> Unit = {},
    /** Process RSS in bytes; `null` when unreadable. Sampled only while a model loads and the UI collects [loadProgress]. */
    readRss: () -> Long? = { null },
    /** Context for the RSS reads; tests pass `EmptyCoroutineContext`. */
    sampleContext: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
    private val startServer: suspend () -> Unit,
    private val stopServer: suspend () -> Unit,
) : ViewModel() {
    /** Device, network, permission, battery and key data every 5 s, as long as someone is watching. */
    private val device = flow {
        while (true) {
            emit(DevicePoll(snapshot(), localNetworkGranted(), batteryOptimized(), activeKeys(), totalKeys()))
            delay(DEVICE_REFRESH_MS)
        }
    }.flowOn(Dispatchers.IO)

    private val chargeHintDismissedFlow = MutableStateFlow(chargeHintDismissed())

    /** Whether the charge-limit hint is shown; "Hide" removes it at once and for good. */
    private val chargeHint: Flow<Boolean> = combine(charge, chargeHintDismissedFlow, ::chargeHintVisible)

    val state: StateFlow<OverviewUiState?> = combine(status, settings, device, heat, heatAction, profile, chargeHint) { values ->
        val reading = values[3] as HeatReading
        val poll = values[2] as DevicePoll
        overviewState(
            values[0] as ServerStatus, values[1] as Settings, poll.device, poll.localNetwork,
            reading.level, reading.batteryC, values[4] as ThermalAction, poll.batteryOptimized, values[5] as ProfileStatus,
            values[6] as Boolean, poll.activeKeys, poll.totalKeys,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** RAM progress of the running model load; `null` when nothing loads. Samples only while collected. */
    val loadProgress: StateFlow<LoadProgress?> = loadProgressFlow(
        status.map { (it as? ServerStatus.Running)?.engine?.loadStart() },
        readRss,
        context = sampleContext,
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(0, 0), null)

    /** Hides the charge-limit hint permanently (until app data is cleared). */
    fun dismissChargeHint() {
        saveChargeHintDismissed()
        chargeHintDismissedFlow.value = true
    }

    fun start() = viewModelScope.launch { startServer() }

    fun stop() = viewModelScope.launch { stopServer() }
}

/** For the UI: waits for the first state. */
fun StateFlow<OverviewUiState?>.ready() = filterNotNull()
