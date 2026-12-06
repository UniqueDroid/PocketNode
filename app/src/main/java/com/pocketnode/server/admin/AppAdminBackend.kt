package com.pocketnode.server.admin

import com.pocketnode.server.EventLog
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.ModelSource
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.LoadProgress
import com.pocketnode.server.profile.ModelMeasurement
import com.pocketnode.server.profile.OptimizationProgress
import com.pocketnode.server.profile.ProfileCoordinator
import com.pocketnode.server.profile.healthName
import com.pocketnode.server.service.FailureCause
import com.pocketnode.server.service.ServerController
import com.pocketnode.server.service.ServerStatus
import com.pocketnode.server.settings.AcceleratorPreference
import com.pocketnode.server.settings.Settings
import com.pocketnode.server.settings.SettingsChanges
import com.pocketnode.server.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * The web admin on top of the objects the app's own screens use: [ServerController], [SettingsStore] via
 * [SettingsChanges], the [ProfileCoordinator] and the [EventLog]. Request and key figures come from the shared [state].
 */
class AppAdminBackend(
    private val controller: ServerController,
    private val settingsStore: SettingsStore,
    private val settingsChanges: SettingsChanges,
    private val catalog: ModelCatalog,
    private val state: AdminState,
    private val eventLog: EventLog,
    private val passwordHash: () -> String?,
    private val heat: StateFlow<HeatReading>,
    private val scope: CoroutineScope,
    private val profiles: ProfileCoordinator? = null,
    /** The device's local IPv4 addresses (Wi-Fi, Ethernet, Tailscale). */
    private val addresses: () -> List<String> = { emptyList() },
    private val freeMemoryBytes: () -> Long? = { null },
    /** Memory of the app process (RSS); shown as the model's memory while one is loaded. */
    private val processMemoryBytes: () -> Long? = { null },
    /** Whether the server could listen on a port now (see [ServerController.portAvailable]). */
    private val portAvailable: (Int) -> Boolean = controller::portAvailable,
) : AdminBackend {
    /** The settings without a DataStore read per call. */
    private val cachedSettings: StateFlow<Settings?> = settingsStore.settings.stateIn(scope, SharingStarted.Eagerly, null)

    /** (old port, new port) of a saved port change whose restart [restartInBackground] has not started yet. */
    private val pendingPortChange = AtomicReference<Pair<Int, Int>?>(null)

    override fun passwordHash(): String? = passwordHash.invoke()

    override fun status(): AdminStatus {
        val settings = currentSettings()
        val running = controller.status.value as? ServerStatus.Running
        val engine = running?.engine
        val loaded = engine?.loaded
        val reading = heat.value
        val profileStatus = profiles?.status?.value
        return AdminStatus(
            running = running != null,
            port = running?.port ?: settings.port,
            endpoints = running?.let { r -> addresses().map { "http://$it:${r.port}/v1" } } ?: emptyList(),
            model = loaded?.id,
            loading = engine?.loading,
            loadProgress = engine?.loading?.let { loadFraction(engine.loadingRequiredBytes, engine.loadStartRssBytes) },
            accelerator = loaded?.accelerator?.name?.lowercase(),
            profile = if (engine?.optimizing == true) "optimizing" else profileStatus?.source?.healthName,
            tokensPerSecond = engine?.lastTokensPerSecond,
            modelMemoryMb = loaded?.let { processMemoryBytes()?.let { it / MIB } },
            freeMemoryMb = freeMemoryBytes()?.let { it / MIB },
            queue = engine?.waiting ?: 0,
            runningRequests = if (engine?.running == true) 1 else 0,
            batteryC = reading.batteryC,
            thermal = reading.level.name.lowercase(),
            heat = controller.heatAction.value.name.lowercase(),
            reuseShare = state.requests.reuseShare(),
            requestsToday = state.requests.todayCount(),
            activeKeys = state.keys.activeCount(),
            authDisabled = settings.authDisabled,
            contextTokens = loaded?.contextTokens,
            contextFixed = loaded?.contextFixed == true,
        )
    }

    override fun models(): List<AdminModel> {
        val loaded = (controller.status.value as? ServerStatus.Running)?.engine?.loaded?.id
        return catalog.list().map { file ->
            AdminModel(
                id = file.id,
                name = File(file.path).name,
                sizeBytes = file.sizeBytes,
                source = if (file.source == ModelSource.FOLDER) "folder" else "imported",
                loaded = file.id == loaded,
                profiled = profiles?.measured(file) == true,
                vision = controller.capabilities(file).vision,
            )
        }
    }

    override suspend fun load(modelId: String, force: Boolean) = controller.loadModel(modelId, force)

    override suspend fun unload() = controller.unloadModel()

    override fun settings(): AdminSettings = currentSettings().toAdmin()

    override suspend fun updateSettings(patch: AdminSettingsPatch): SettingsChange {
        val accelerator = patch.accelerator?.let { name ->
            AcceleratorPreference.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: throw IllegalArgumentException("Accelerator must be auto, gpu or cpu")
        }
        val requestedPort = patch.port
        val before = settingsStore.current()
        val running = controller.status.value is ServerStatus.Running
        // A port the server cannot take would leave it down after the restart and the browser cut off: refused before
        // anything is saved. An invalid port is left to the store's own check.
        if (requestedPort != null && requestedPort != before.port && running && requestedPort in Settings.PORT_RANGE &&
            !portAvailable(requestedPort)
        ) {
            throw PortInUseException(requestedPort)
        }
        val restarting = settingsChanges.apply(
            { s ->
                s.copy(
                    port = patch.port ?: s.port,
                    authDisabled = patch.authDisabled ?: s.authDisabled,
                    accelerator = accelerator ?: s.accelerator,
                    autoSwitch = patch.autoSwitch ?: s.autoSwitch,
                    corsEnabled = patch.corsEnabled ?: s.corsEnabled,
                    autostart = patch.autostart ?: s.autostart,
                    idleUnloadMinutes = patch.idleUnloadMinutes ?: s.idleUnloadMinutes,
                    conversationReuse = patch.conversationReuse ?: s.conversationReuse,
                    internetAccess = patch.internetAccess ?: s.internetAccess,
                    contextTokens = patch.contextTokens ?: s.contextTokens,
                )
            },
            // The route answers first and then calls restartInBackground.
            restartNow = false,
        )
        val saved = settingsStore.current()
        pendingPortChange.set(if (restarting && saved.port != before.port) before.port to saved.port else null)
        // Read your own write: the next GET must not show the old values. The cache follows within moments; the
        // limit only matters if another change replaced this one in the meantime.
        withTimeoutOrNull(SETTINGS_CATCH_UP_MS) { cachedSettings.first { it == saved } }
        return SettingsChange(restarting, saved.port)
    }

    /**
     * Asynchronous on purpose: the route has answered already, the stop's grace period lets the answer go out.
     * After a port change from the browser, a restart that finds the new port taken (another program got it after
     * the check in [updateSettings]) writes the old port back and starts there, so the browser can reach the server
     * again. If the old port is taken too, the server stays failed, as after any failed start.
     */
    override fun restartInBackground() {
        val portChange = pendingPortChange.getAndSet(null)
        val restart = controller.restartInBackground()
        if (portChange == null) return
        val (oldPort, newPort) = portChange
        scope.launch {
            restart.join()
            if (controller.status.value != ServerStatus.Failed(FailureCause.PortInUse(newPort))) return@launch
            try {
                var restored = false
                // Only if nobody chose another port in the meantime.
                settingsStore.update { s -> if (s.port == newPort) s.copy(port = oldPort).also { restored = true } else s }
                if (!restored) return@launch
                eventLog.log(ServerLog.Level.WARN, "Port $newPort in use, back on port $oldPort", null)
                controller.start()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                eventLog.log(ServerLog.Level.ERROR, "Could not go back to port $oldPort", e)
            }
        }
    }

    override fun startOptimization(modelId: String?): Boolean = controller.startOptimization(modelId) != null

    override fun cancelOptimization() = controller.cancelOptimization()

    override fun optimization(): AdminOptimization {
        val status = profiles?.status?.value
        val running = controller.optimizationRunning || status?.optimizing != null
        return AdminOptimization(
            running = running,
            modelId = status?.optimizingModel.takeIf { running },
            progress = if (running) progressText(status?.optimizing) else null,
            result = status?.lastResult?.toJson(),
        )
    }

    override fun log(afterSeq: Long): List<AdminLogEntry> = eventLog.after(afterSeq).map {
        AdminLogEntry(it.seq, it.timeMillis, it.level.name.lowercase(), it.message, it.detail)
    }

    /** Only before the first read of the DataStore (right after the process start) this reads it directly. */
    private fun currentSettings(): Settings = cachedSettings.value ?: runBlocking { settingsStore.current() }

    private fun Settings.toAdmin() = AdminSettings(
        port = port,
        authDisabled = authDisabled,
        accelerator = accelerator.name.lowercase(),
        autoSwitch = autoSwitch,
        corsEnabled = corsEnabled,
        autostart = autostart,
        idleUnloadMinutes = idleUnloadMinutes,
        conversationReuse = conversationReuse,
        internetAccess = internetAccess,
        contextTokens = contextTokens,
    )

    /** Same fraction as the app's load bar: memory the process gained since the load began, against the estimate. */
    private fun loadFraction(requiredBytes: Long?, startRssBytes: Long?): Float? {
        val rss = processMemoryBytes() ?: return null
        val base = startRssBytes ?: return null
        return LoadProgress(maxOf(0L, rss - base), requiredBytes).fraction
    }

    private fun progressText(progress: OptimizationProgress?): String {
        progress ?: return "Starting"
        val candidate = progress.candidate
        val threads = if (candidate.accelerator == Accelerator.CPU) ", ${candidate.cpuThreads} threads" else ""
        return "Candidate ${progress.index} of ${progress.total}: ${candidate.accelerator}$threads"
    }

    private fun ModelMeasurement.toJson(): JsonElement = resultJson.encodeToJsonElement(ModelMeasurement.serializer(), this)

    private companion object {
        const val MIB = 1024L * 1024
        const val SETTINGS_CATCH_UP_MS = 1_000L
        val resultJson = Json { encodeDefaults = true }
    }
}
