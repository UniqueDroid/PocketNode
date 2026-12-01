package com.pocketnode.server.service

import com.pocketnode.server.api.ApiDeps
import com.pocketnode.server.api.PocketNodeServer
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineConfig
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.IdleUnloader
import com.pocketnode.server.hardware.HeatGuard
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.THERMAL_RETRY_AFTER_SECONDS
import com.pocketnode.server.hardware.ThermalAction
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.engine.EngineState
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.profile.OptimizationResult
import com.pocketnode.server.profile.ProfileCoordinator
import com.pocketnode.server.profile.healthName
import com.pocketnode.server.settings.AcceleratorPreference
import com.pocketnode.server.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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

    /** Start zurückgestellt: Eine Optimierung bei gestopptem Server läuft noch. Der Start wird danach nachgeholt. */
    data object BlockedByOptimization : ServerStatus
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
    private val heat: StateFlow<HeatReading> = MutableStateFlow(HeatReading(ThermalLevel.NONE, null)),
    private val availableMemoryBytes: () -> Long? = { null },
    /** Geräteprofile und Engine-Optimierung. `null`: keine Profile, keine Optimierung (Verhalten vor Stufe 4). */
    private val profiles: ProfileCoordinator? = null,
    /**
     * Fingerabdruck der NPU-Bibliotheken, die [backend] geladen hat (zum Zeitpunkt seiner Erzeugung).
     * Eine Optimierung merkt sich den Stand des Backends, mit dem sie wirklich gemessen hat.
     */
    private val usedLibraries: (InferenceBackend) -> String = { "" },
) {
    private val mutableStatus = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
    val status: StateFlow<ServerStatus> = mutableStatus.asStateFlow()

    private val heatGuard = HeatGuard()
    private val mutableHeatAction = MutableStateFlow(ThermalAction.ADMIT)

    /** Current state of the heat guard (for the overview). */
    val heatAction: StateFlow<ThermalAction> = mutableHeatAction.asStateFlow()
    private val heatLock = Any()

    /** true once the current not-ADMIT period has logged its abort line (guarded by [heatLock]). */
    private var abortLogged = false

    /**
     * Evaluates [reading] with the guard and publishes the exact action to [heatAction]. Logs only the edges that
     * matter, so a battery hovering at the abort boundary cannot flood the log: ADMIT to not-ADMIT (WARN), the first
     * ABORT_RUNNING within one not-ADMIT period (WARN) and not-ADMIT to ADMIT (INFO). Switching between
     * REJECT_NEW and ABORT_RUNNING inside a period logs nothing further.
     * Called synchronously by the request gate and by the heat-observing job.
     */
    private fun evaluateHeat(reading: HeatReading): ThermalAction {
        // Decide and publish under the lock, log after releasing it.
        val (action, entry) = synchronized(heatLock) {
            val action = heatGuard.evaluate(reading)
            val previous = mutableHeatAction.value
            if (action != previous) mutableHeatAction.value = action
            val battery = reading.batteryC?.let { "$it °C" } ?: "unknown"
            val entry: Pair<ServerLog.Level, String>? = when {
                action == ThermalAction.ADMIT && previous == ThermalAction.ADMIT -> null
                action == ThermalAction.ADMIT -> {
                    abortLogged = false
                    ServerLog.Level.INFO to "Heat back to normal (level ${reading.level}, battery $battery), admitting requests"
                }
                previous == ThermalAction.ADMIT -> {
                    abortLogged = action == ThermalAction.ABORT_RUNNING
                    ServerLog.Level.WARN to if (abortLogged) {
                        "Device too hot (level ${reading.level}, battery $battery), aborting running generation"
                    } else {
                        "Device too hot (level ${reading.level}, battery $battery), rejecting new requests"
                    }
                }
                action == ThermalAction.ABORT_RUNNING && !abortLogged -> {
                    abortLogged = true
                    ServerLog.Level.WARN to "Device too hot (level ${reading.level}, battery $battery), aborting running generation"
                }
                else -> null
            }
            action to entry
        }
        entry?.let { log.log(it.first, it.second, null) }
        return action
    }

    private val lifecycle = Mutex()
    @Volatile
    private var server: PocketNodeServer? = null
    @Volatile
    private var engine: EngineManager? = null

    /** Bibliotheksstand des Backends von [engine] (beim Serverstart festgelegt). */
    private var engineLibraries: String = ""
    private var jobs: List<Job> = emptyList()

    /** Laufende Optimierung (automatisch oder von Hand). Höchstens eine zur Zeit; gesetzt unter [optimizationLock]. */
    @Volatile
    private var optimization: Job? = null
    private val optimizationLock = Any()

    /** true, solange eine Optimierung von Hand bei gestopptem Server läuft. Ein Start wird dann abgelehnt. */
    @Volatile
    private var standaloneOptimization = false

    init {
        // Observe heat for the controller's whole lifetime so [heatAction] is current even while the server is
        // stopped. Always evaluates the latest value (the gate may already have processed a newer one).
        // Aborting is harmless when nothing runs or no engine exists.
        scope.launch {
            heat.collect {
                if (evaluateHeat(heat.value) == ThermalAction.ABORT_RUNNING) {
                    engine?.abortRunning(EngineException.TooHot(THERMAL_RETRY_AFTER_SECONDS))
                }
            }
        }
    }

    /**
     * Liest die gespeicherten Einstellungen und startet. Ohne Wirkung, wenn der Server schon läuft.
     * Läuft im eigenen Scope des Controllers: Wird der Aufrufer abgebrochen, endet der Start trotzdem
     * sauber, und kein Server bleibt halb gestartet zurück.
     */
    suspend fun start() = scope.async { startLocked() }.await()

    /** Stoppt den Server und entlädt das Modell. Läuft wie [start] im Scope des Controllers. */
    suspend fun stop() = scope.async { stopLocked() }.await()

    /** Publishes [ServerStatus.Starting] instead of [ServerStatus.Stopped] in between, so observers see no real stop. */
    suspend fun restart() = scope.async {
        stopLocked(ServerStatus.Starting)
        startLocked()
    }.await()

    /** Für die Oberfläche: Neustart unabhängig vom Lebenszyklus der Activity oder des ViewModels. */
    fun restartInBackground(): Job = scope.launch { restart() }

    private suspend fun startLocked() = lifecycle.withLock {
        if (server != null) return@withLock
        if (standaloneOptimization) {
            log.log(ServerLog.Level.WARN, "Server startet erst nach der laufenden Optimierung", null)
            mutableStatus.value = ServerStatus.BlockedByOptimization
            return@withLock
        }
        mutableStatus.value = ServerStatus.Starting
        val settings = settingsStore.current()
        // Die Fabrik darf große Bibliotheken hashen: auf IO, nie auf dem aufrufenden Thread.
        val (newBackend, newLibraries) = withContext(Dispatchers.IO) { backendFactory().let { it to usedLibraries(it) } }
        val newEngine = EngineManager(
            backend = newBackend,
            catalog = catalog,
            config = EngineConfig(
                autoSwitch = settings.autoSwitch,
                preferred = settings.accelerator.toAccelerator(),
                cpuThreads = cpuThreads(),
            ),
            // Reject new requests while the heat guard is not admitting.
            gate = {
                if (evaluateHeat(heat.value) == ThermalAction.ADMIT) null
                else EngineException.TooHot(THERMAL_RETRY_AFTER_SECONDS)
            },
            availableMemoryBytes = availableMemoryBytes,
            choiceFor = { file -> profiles?.choiceFor(file, settings.accelerator) },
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
                thermal = { heat.value.level.name.lowercase() },
                log = log,
                profile = { profiles?.status?.value?.source?.healthName },
                batteryC = { heat.value.batteryC },
                heat = { heatAction.value.name.lowercase() },
            ),
            host = host,
            port = settings.port,
        )
        val selected = settings.selectedModel
        // Unbekanntes Gerät: vor der ersten Antwort messen. Gestartet, bevor der Server lauscht, und UNDISPATCHED,
        // damit die Engine von der ersten Anfrage an abweist. Danach wird der Gewinner geladen.
        val target = selected?.let(catalog::find) ?: catalog.list().firstOrNull()
        val autoOptimization = if (profiles != null && target != null && profiles.shouldAutoOptimize(target)) {
            launchOptimization { runOptimization(profiles, newEngine, target, automatic = true, loadWinner = true, libraries = newLibraries) }
        } else {
            null
        }
        try {
            withContext(Dispatchers.IO) { newServer.start() }
        } catch (e: Throwable) {
            settingsJob.cancel()
            // Kein Nutzerabbruch: Der Versuch zählt nicht, die Messung läuft beim nächsten Start.
            autoOptimization?.let { job ->
                job.cancelAndJoin()
                runCatching { newEngine.unload() }
            }
            val reason = if (e is BindException || e.cause is BindException) "Port ${settings.port} ist belegt" else (e.message ?: e::class.simpleName.orEmpty())
            log.log(ServerLog.Level.ERROR, "Server konnte nicht starten: $reason", e)
            mutableStatus.value = ServerStatus.Failed(reason)
            return@withLock
        }
        server = newServer
        engine = newEngine
        engineLibraries = newLibraries
        val port = newServer.boundPort
        mutableStatus.value = ServerStatus.Running(port, newEngine.state.value)
        val mirrorJob = scope.launch {
            newEngine.state.collect { state ->
                if (mutableStatus.value is ServerStatus.Running) mutableStatus.value = ServerStatus.Running(port, state)
            }
        }
        jobs = listOf(settingsJob, mirrorJob)
        if (settings.idleUnloadMinutes > 0) {
            jobs = jobs + IdleUnloader(newEngine, settings.idleUnloadMinutes * 60_000L, scope).start()
        }
        log.log(ServerLog.Level.INFO, "Server läuft auf Port $port", null)

        if (autoOptimization == null && selected != null && catalog.find(selected) != null) {
            jobs = jobs + scope.launch {
                // Ein Fehler beim Laden lässt den Server laufen. Er steht dann in EngineState.lastError.
                runCatching { newEngine.load(selected) }
                    .onFailure { log.log(ServerLog.Level.WARN, "Ausgewähltes Modell '$selected' nicht geladen", it) }
            }
        }
    }

    private suspend fun stopLocked(finalStatus: ServerStatus = ServerStatus.Stopped) = lifecycle.withLock {
        // Eine Optimierung auf der Engine des Servers endet mit ihm. Sie gilt nicht als Nutzerabbruch.
        if (!standaloneOptimization) optimization?.cancelAndJoin()
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        server?.let { withContext(Dispatchers.IO) { it.stop() } }
        engine?.let { runCatching { it.unload() } }
        server = null
        engine = null
        mutableStatus.value = finalStatus
    }

    /**
     * Lädt ein Modell und merkt es sich für den nächsten Start. Nur bei laufendem Server.
     *
     * Das ausdrückliche „Laden“ in der App ist das erste Laden eines Modells im Sinne der Spec: Auf einem Gerät
     * ohne Profil (und solange das Versuchsprotokoll es erlaubt) misst zuerst die automatische Optimierung und
     * lädt den Gewinner. Ein stilles Laden durch eine API-Anfrage löst sie bewusst nicht aus (die Anfrage
     * bekäme sonst minutenlang 503). Ergibt die Messung keinen Gewinner, wird das Modell normal geladen.
     */
    suspend fun loadModel(id: String) {
        val (active, libraries) = lifecycle.withLock { engine?.let { it to engineLibraries } }
            ?: throw IllegalStateException("Der Server läuft nicht")
        val coordinator = profiles
        val file = catalog.find(id)
        if (coordinator != null && file != null) {
            // Im Scope des Controllers: Das Versuchsprotokoll wird gelesen, und der Anfang des Laufs (UNDISPATCHED)
            // liest Dateien. Beides nicht auf dem aufrufenden (Haupt-)Thread.
            val run = scope.async {
                if (!coordinator.shouldAutoOptimize(file)) return@async null
                launchOptimization { runOptimization(coordinator, active, file, automatic = true, loadWinner = true, libraries = libraries) }
            }.await()
            if (run != null) {
                run.join()
                if (lifecycle.withLock { engine } !== active) throw IllegalStateException("Der Server läuft nicht")
                if (active.state.value.loaded?.id == id) {
                    settingsStore.update { it.copy(selectedModel = id) }
                    return
                }
            }
        }
        active.load(id)
        settingsStore.update { it.copy(selectedModel = id) }
    }

    /**
     * Die App geht in den Hintergrund. Eine Messung bei gestopptem Server läuft ohne Vordergrunddienst und
     * Wake-Lock; Android könnte sie mitten in der Messung einfrieren und ein falsches Profil entstehen lassen.
     * Sie wird deshalb abgebrochen, ohne zu speichern und ohne einen Versuch zu zählen (Hinweis BACKGROUNDED).
     * Eine Messung auf dem laufenden Server läuft unter dessen Vordergrunddienst weiter.
     */
    fun appMovedToBackground() {
        if (!standaloneOptimization) return
        profiles?.cancelForBackground()
        optimization?.cancel()
    }

    /**
     * Startet die Optimierung von Hand für [modelId], sonst für das geladene, das ausgewählte oder das erste Modell.
     * Läuft der Server, nutzt sie dessen Engine und lädt danach den Gewinner. Ist er gestoppt, misst sie mit
     * einer eigenen Engine, die danach verworfen wird; ein Serverstart wird solange abgelehnt.
     * Liefert `null`, wenn schon eine Optimierung läuft oder es keine Profile gibt.
     */
    fun startOptimization(modelId: String? = null): Job? {
        val coordinator = profiles ?: return null
        val job = launchOptimization {
            val (target, standalone, libraries) = try {
                lifecycle.withLock {
                    engine?.let { Triple(it, false, engineLibraries) }
                        ?: run {
                            // Synchron und unter der Sperre: Ein Serverstart sieht die Optimierung sofort.
                            standaloneOptimization = true
                            try {
                                // Die Fabrik darf große Bibliotheken hashen: auf IO, nie auf dem aufrufenden (Haupt-)Thread.
                                withContext(Dispatchers.IO) {
                                    val backend = backendFactory()
                                    Triple(EngineManager(backend, catalog, availableMemoryBytes = availableMemoryBytes), true, usedLibraries(backend))
                                }
                            } catch (e: Throwable) {
                                standaloneOptimization = false
                                throw e
                            }
                        }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.log(ServerLog.Level.ERROR, "Optimierung nicht gestartet: Engine nicht erzeugt", e)
                return@launchOptimization
            }
            try {
                val file = optimizationTarget(modelId, target)
                if (file == null) {
                    val reason = if (modelId != null) "Modell '$modelId' nicht gefunden" else "kein Modell installiert"
                    log.log(ServerLog.Level.WARN, "Optimierung nicht gestartet: $reason", null)
                    return@launchOptimization
                }
                runOptimization(coordinator, target, file, automatic = false, loadWinner = !standalone, libraries = libraries)
            } finally {
                // Die eigene Engine ist nach exclusive entladen und wird hier verworfen.
                if (standalone) standaloneOptimization = false
            }
        }
        if (job == null) log.log(ServerLog.Level.INFO, "Optimierung läuft bereits", null)
        // Ein während der Messung bei gestopptem Server abgelehnter Start wird danach nachgeholt, wie auch immer sie
        // endet: Der Vordergrunddienst läuft dann schon und hält Wake- und WLAN-Lock. Erst nach dem Ende des Jobs,
        // damit die automatische Optimierung des neuen Servers nicht an der noch aktiven Messung scheitert.
        job?.invokeOnCompletion {
            if (mutableStatus.value == ServerStatus.BlockedByOptimization) scope.launch { startLocked() }
        }
        return job
    }

    /** Bricht die laufende Optimierung ab (Nutzerabbruch: keine weitere automatische Messung für dieses Modell). */
    fun cancelOptimization() {
        profiles?.cancel()
        optimization?.cancel()
    }

    /**
     * Startet [block] im Scope des Controllers, sofern keine andere Optimierung läuft. UNDISPATCHED: Der Block
     * läuft bis zur ersten Unterbrechung sofort, die Engine weist also schon bei der Rückkehr Anfragen ab.
     */
    private fun launchOptimization(block: suspend () -> Unit): Job? = synchronized(optimizationLock) {
        if (optimization?.isActive == true) return null
        scope.launch(start = CoroutineStart.UNDISPATCHED) { block() }.also { optimization = it }
    }

    private suspend fun runOptimization(
        coordinator: ProfileCoordinator,
        target: EngineManager,
        file: ModelFile,
        automatic: Boolean,
        loadWinner: Boolean,
        /** Bibliotheksstand des Backends, mit dem gemessen wird. */
        libraries: String,
    ) {
        val result = try {
            coordinator.optimize(coordinator.optimizer(target, { heat.value.level }, availableMemoryBytes), file, automatic, libraries)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.log(ServerLog.Level.ERROR, "Optimierung für ${file.id} fehlgeschlagen", e)
            return
        }
        // Außerhalb von exclusive: Danach nimmt der Server wieder Anfragen an.
        if (loadWinner && result is OptimizationResult.Done) {
            runCatching { target.load(file.id) }
                .onFailure { log.log(ServerLog.Level.WARN, "Gewinner der Optimierung für ${file.id} nicht geladen", it) }
        }
    }

    private suspend fun optimizationTarget(modelId: String?, target: EngineManager): ModelFile? {
        if (modelId != null) return catalog.find(modelId)
        target.state.value.loaded?.id?.let(catalog::find)?.let { return it }
        runCatching { settingsStore.current().selectedModel }.getOrNull()?.let(catalog::find)?.let { return it }
        return catalog.list().firstOrNull()
    }

    private fun AcceleratorPreference.toAccelerator(): Accelerator = when (this) {
        AcceleratorPreference.AUTO, AcceleratorPreference.GPU -> Accelerator.GPU
        AcceleratorPreference.CPU -> Accelerator.CPU
    }
}
