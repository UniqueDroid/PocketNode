package com.pocketnode.server.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.hardware.ChargeState
import com.pocketnode.server.hardware.DeviceSnapshot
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

/** Die Profil-Zeile der Übersicht. Die Oberfläche macht daraus den Text. */
sealed interface ProfileLine {
    /** Mitgeliefertes Profil für dieses Gerät oder diesen Chip. */
    data class Bundled(val deviceName: String) : ProfileLine

    /** Auf diesem Gerät gemessen am [date] (ISO). */
    data class Measured(val date: String) : ProfileLine
    data object None : ProfileLine
    data class Optimizing(val index: Int, val total: Int, val accelerator: Accelerator) : ProfileLine
}

/** Läuft eine Optimierung, zeigt die Zeile ihren Fortschritt, sonst das geltende Profil. */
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
    /** "http://<ip>:<port>", WLAN zuerst, dann Tailscale. Leer, solange der Server nicht läuft. */
    val addresses: List<String>,
    val modelId: String?,
    /** "GPU" oder "CPU", aus dem tatsächlich geladenen Modell. */
    val accelerator: String?,
    /** Die Engine forderte [requestedAccelerator] an, das Backend lud das Modell auf einem anderen Beschleuniger. */
    val fallbackNotice: Boolean,
    /** "GPU", "NPU" oder "CPU": der für das geladene Modell angeforderte Beschleuniger. */
    val requestedAccelerator: String? = null,
    val tokensPerSecond: Double?,
    val queue: Int,
    val loading: String?,
    val lastError: String?,
    val ramAvailableMb: Long,
    val ramTotalMb: Long,
    val socModel: String,
    val apiKey: String,
    val authDisabled: Boolean,
    /** Die Berechtigung „Lokales Netzwerk“ fehlt: Geräte im selben Netz erreichen den Server nicht. */
    val localNetworkWarning: Boolean = false,
    val thermalLevel: ThermalLevel = ThermalLevel.NONE,
    /** The heat guard rejects new requests or aborts running ones (level or battery temperature too high). */
    val thermalWarning: Boolean = false,
    val batteryTempC: Double? = null,
    /** Android darf die App im Hintergrund drosseln. */
    val batteryOptimized: Boolean = false,
    val profileLine: ProfileLine = ProfileLine.None,
    /** Show the "limit charging for continuous operation" hint. */
    val chargeHint: Boolean = false,
)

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
): OverviewUiState {
    val running = status as? ServerStatus.Running
    val engine = running?.engine
    val loaded = engine?.loaded
    val ordered = device.addresses.sortedBy { if (it.label == "WLAN") 0 else if (it.label == "Ethernet") 1 else 2 }
    return OverviewUiState(
        status = status,
        addresses = if (running == null) emptyList() else ordered.map { "http://${it.ip}:${running.port}" },
        modelId = loaded?.id,
        accelerator = loaded?.accelerator?.name,
        // Nur wenn das Backend ausgewichen ist: Wählt das Profil unter „Automatisch“ die CPU, ist das kein Rückfall.
        fallbackNotice = loaded != null && engine.requestedAccelerator != null && loaded.accelerator != engine.requestedAccelerator,
        requestedAccelerator = engine?.requestedAccelerator?.takeIf { loaded != null }?.name,
        tokensPerSecond = engine?.lastTokensPerSecond,
        queue = engine?.waiting ?: 0,
        loading = engine?.loading,
        lastError = engine?.lastError,
        ramAvailableMb = device.availableRamMb,
        ramTotalMb = device.totalRamMb,
        socModel = device.socModel,
        apiKey = settings.apiKey,
        authDisabled = settings.authDisabled,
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
)

class OverviewViewModel(
    status: StateFlow<ServerStatus>,
    settings: Flow<Settings>,
    snapshot: () -> DeviceSnapshot,
    localNetworkGranted: () -> Boolean = { true },
    heat: StateFlow<HeatReading> = MutableStateFlow(HeatReading(ThermalLevel.NONE, null)),
    heatAction: StateFlow<ThermalAction> = MutableStateFlow(ThermalAction.ADMIT),
    batteryOptimized: () -> Boolean = { false },
    profile: StateFlow<ProfileStatus> = MutableStateFlow(noProfileStatus()),
    charge: StateFlow<ChargeState> = MutableStateFlow(ChargeState(charging = false, levelPercent = null, limited = null)),
    chargeHintDismissed: () -> Boolean = { false },
    private val saveChargeHintDismissed: () -> Unit = {},
    private val startServer: suspend () -> Unit,
    private val stopServer: suspend () -> Unit,
) : ViewModel() {
    /** Geräte-, Netzwerk-, Berechtigungs- und Akkudaten alle 5 s, solange jemand zuschaut. */
    private val device = flow {
        while (true) {
            emit(DevicePoll(snapshot(), localNetworkGranted(), batteryOptimized()))
            delay(DEVICE_REFRESH_MS)
        }
    }.flowOn(Dispatchers.IO)

    private val chargeHintDismissedFlow = MutableStateFlow(chargeHintDismissed())

    /** Whether the charge-limit hint is shown; "Hide" removes it at once and for good. */
    private val chargeHint: Flow<Boolean> = combine(charge, chargeHintDismissedFlow, ::chargeHintVisible)

    val state: StateFlow<OverviewUiState?> = combine(status, settings, device, heat, heatAction, profile, chargeHint) { values ->
        val reading = values[3] as HeatReading
        overviewState(
            values[0] as ServerStatus, values[1] as Settings, (values[2] as DevicePoll).device, (values[2] as DevicePoll).localNetwork,
            reading.level, reading.batteryC, values[4] as ThermalAction, (values[2] as DevicePoll).batteryOptimized, values[5] as ProfileStatus,
            values[6] as Boolean,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Hides the charge-limit hint permanently (until app data is cleared). */
    fun dismissChargeHint() {
        saveChargeHintDismissed()
        chargeHintDismissedFlow.value = true
    }

    fun start() = viewModelScope.launch { startServer() }

    fun stop() = viewModelScope.launch { stopServer() }
}

/** Für die Oberfläche: wartet auf den ersten Zustand. */
fun StateFlow<OverviewUiState?>.ready() = filterNotNull()
