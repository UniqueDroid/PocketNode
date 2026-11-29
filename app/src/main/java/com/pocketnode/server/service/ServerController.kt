package com.pocketnode.server.service

import com.pocketnode.server.api.ApiDeps
import com.pocketnode.server.api.PocketNodeServer
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineConfig
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.IdleUnloader
import com.pocketnode.server.hardware.THERMAL_RETRY_AFTER_SECONDS
import com.pocketnode.server.hardware.ThermalAction
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.hardware.thermalAction
import com.pocketnode.server.engine.EngineState
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.settings.AcceleratorPreference
import com.pocketnode.server.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.BindException

sealed interface ServerStatus {
    data object Stopped : ServerStatus
    data object Starting : ServerStatus
    data class Running(val port: Int, val engine: EngineState) : ServerStatus
    data class Failed(val reason: String) : ServerStatus
}

/** Besitzt Engine und HTTP-Server. Kennt keine Android-Klassen, damit es als JVM-Test läuft. */
class ServerController(
    private val settingsStore: SettingsStore,
    private val catalog: ModelCatalog,
    private val backendFactory: () -> InferenceBackend,
    private val cpuThreads: () -> Int,
    private val log: ServerLog,
    private val scope: CoroutineScope,
    private val host: String = "0.0.0.0",
    private val thermal: StateFlow<ThermalLevel> = MutableStateFlow(ThermalLevel.NONE),
    private val availableMemoryBytes: () -> Long? = { null },
) {
    private val mutableStatus = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
    val status: StateFlow<ServerStatus> = mutableStatus.asStateFlow()

    private val lifecycle = Mutex()
    @Volatile
    private var server: PocketNodeServer? = null
    private var engine: EngineManager? = null
    private var jobs: List<Job> = emptyList()

    /**
     * Liest die gespeicherten Einstellungen und startet. Ohne Wirkung, wenn der Server schon läuft.
     * Läuft im eigenen Scope des Controllers: Wird der Aufrufer abgebrochen, endet der Start trotzdem
     * sauber, und kein Server bleibt halb gestartet zurück.
     */
    suspend fun start() = scope.async { startLocked() }.await()

    /** Stoppt den Server und entlädt das Modell. Läuft wie [start] im Scope des Controllers. */
    suspend fun stop() = scope.async { stopLocked() }.await()

    suspend fun restart() = scope.async {
        stopLocked()
        startLocked()
    }.await()

    /** Für die Oberfläche: Neustart unabhängig vom Lebenszyklus der Activity oder des ViewModels. */
    fun restartInBackground(): Job = scope.launch { restart() }

    private suspend fun startLocked() = lifecycle.withLock {
        if (server != null) return@withLock
        mutableStatus.value = ServerStatus.Starting
        val settings = settingsStore.current()
        val newEngine = EngineManager(
            backend = backendFactory(),
            catalog = catalog,
            config = EngineConfig(
                autoSwitch = settings.autoSwitch,
                preferred = settings.accelerator.toAccelerator(),
                cpuThreads = cpuThreads(),
            ),
            // Spec 8: ab SEVERE keine neuen Anfragen.
            gate = {
                if (thermalAction(thermal.value) == ThermalAction.ADMIT) null
                else EngineException.TooHot(THERMAL_RETRY_AFTER_SECONDS)
            },
            availableMemoryBytes = availableMemoryBytes,
        )
        // Key und Auth-Schalter werden bei jeder Anfrage frisch gelesen: ein neuer Key gilt sofort.
        val current = java.util.concurrent.atomic.AtomicReference(settings)
        val settingsJob = scope.launch { settingsStore.settings.collect { current.set(it) } }
        val newServer = PocketNodeServer(
            ApiDeps(
                engine = newEngine,
                catalog = catalog,
                apiKey = { current.get().let { if (it.authDisabled) null else it.apiKey } },
                corsEnabled = { settings.corsEnabled },
                thermal = { thermal.value.name.lowercase() },
                log = log,
            ),
            host = host,
            port = settings.port,
        )
        try {
            withContext(Dispatchers.IO) { newServer.start() }
        } catch (e: Throwable) {
            settingsJob.cancel()
            val reason = if (e is BindException || e.cause is BindException) "Port ${settings.port} ist belegt" else (e.message ?: e::class.simpleName.orEmpty())
            log.log(ServerLog.Level.ERROR, "Server konnte nicht starten: $reason", e)
            mutableStatus.value = ServerStatus.Failed(reason)
            return@withLock
        }
        server = newServer
        engine = newEngine
        val port = newServer.boundPort
        mutableStatus.value = ServerStatus.Running(port, newEngine.state.value)
        val mirrorJob = scope.launch {
            newEngine.state.collect { state ->
                if (mutableStatus.value is ServerStatus.Running) mutableStatus.value = ServerStatus.Running(port, state)
            }
        }
        // Spec 8: ab CRITICAL auch die laufende Generierung abbrechen.
        val thermalJob = scope.launch {
            thermal.collect { level ->
                if (thermalAction(level) == ThermalAction.ABORT_RUNNING) {
                    log.log(ServerLog.Level.WARN, "Gerät zu heiß ($level), laufende Generierung wird abgebrochen", null)
                    newEngine.abortRunning(EngineException.TooHot(THERMAL_RETRY_AFTER_SECONDS))
                }
            }
        }
        jobs = listOf(settingsJob, mirrorJob, thermalJob)
        if (settings.idleUnloadMinutes > 0) {
            jobs = jobs + IdleUnloader(newEngine, settings.idleUnloadMinutes * 60_000L, scope).start()
        }
        log.log(ServerLog.Level.INFO, "Server läuft auf Port $port", null)

        val selected = settings.selectedModel
        if (selected != null && catalog.find(selected) != null) {
            jobs = jobs + scope.launch {
                // Ein Fehler beim Laden lässt den Server laufen. Er steht dann in EngineState.lastError.
                runCatching { newEngine.load(selected) }
                    .onFailure { log.log(ServerLog.Level.WARN, "Ausgewähltes Modell '$selected' nicht geladen", it) }
            }
        }
    }

    private suspend fun stopLocked() = lifecycle.withLock {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        server?.let { withContext(Dispatchers.IO) { it.stop() } }
        engine?.let { runCatching { it.unload() } }
        server = null
        engine = null
        mutableStatus.value = ServerStatus.Stopped
    }

    /** Lädt ein Modell und merkt es sich für den nächsten Start. Nur bei laufendem Server. */
    suspend fun loadModel(id: String) {
        val active = lifecycle.withLock { engine } ?: throw IllegalStateException("Der Server läuft nicht")
        active.load(id)
        settingsStore.update { it.copy(selectedModel = id) }
    }

    private fun AcceleratorPreference.toAccelerator(): Accelerator = when (this) {
        AcceleratorPreference.AUTO, AcceleratorPreference.GPU -> Accelerator.GPU
        AcceleratorPreference.CPU -> Accelerator.CPU
    }
}
