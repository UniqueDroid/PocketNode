package com.pocketnode.server.service

import com.pocketnode.server.hardware.readOwnRssBytes
import com.pocketnode.server.admin.AdminBackend
import com.pocketnode.server.admin.AdminDeps
import com.pocketnode.server.admin.AdminState
import com.pocketnode.server.api.ApiDeps
import com.pocketnode.server.api.PocketNodeServer
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineConfig
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.IdleUnloader
import com.pocketnode.server.engine.InMemoryMeasurements
import com.pocketnode.server.engine.MemoryMeasurements
import com.pocketnode.server.hardware.HeatGuard
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.THERMAL_RETRY_AFTER_SECONDS
import com.pocketnode.server.hardware.ThermalAction
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.engine.EngineState
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.ModelCapabilities
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.profile.OptimizationResult
import com.pocketnode.server.profile.ProfileCoordinator
import com.pocketnode.server.profile.healthName
import com.pocketnode.server.settings.AcceleratorPreference
import com.pocketnode.server.settings.SettingsStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket

sealed interface ServerStatus {
    data object Stopped : ServerStatus
    data object Starting : ServerStatus
    data class Running(val port: Int, val engine: EngineState) : ServerStatus
    data class Failed(val cause: FailureCause) : ServerStatus

    /** Start deferred: a manual optimization is still running while the server is stopped. The start is made up afterwards. */
    data object BlockedByOptimization : ServerStatus
}

/**
 * Why the server could not start. The UI maps each cause to a localized text; [Raw] carries a message
 * from the system unchanged.
 */
sealed interface FailureCause {
    data class PortInUse(val port: Int) : FailureCause
    data class Raw(val message: String) : FailureCause
}

/** English text for the log. */
fun FailureCause.logText(): String = when (this) {
    is FailureCause.PortInUse -> "Port $port is in use"
    is FailureCause.Raw -> message
}

/** Owns the engine and the HTTP server. Knows no Android classes, so it runs as a JVM test. */
class ServerController(
    private val settingsStore: SettingsStore,
    private val catalog: ModelCatalog,
    private val backendFactory: () -> InferenceBackend,
    private val cpuThreads: () -> Int,
    private val log: ServerLog,
    private val scope: CoroutineScope,
    /**
     * The process-wide API keys, request log and admin sessions. Every server started here gets the same instance,
     * so keys, sessions and counters survive a restart.
     */
    private val adminState: AdminState,
    private val host: String = "0.0.0.0",
    private val heat: StateFlow<HeatReading> = MutableStateFlow(HeatReading(ThermalLevel.NONE, null)),
    private val availableMemoryBytes: () -> Long? = { null },
    /** Device profiles and engine optimization. `null`: no profiles, no optimization (behaviour before stage 4). */
    private val profiles: ProfileCoordinator? = null,
    /**
     * Fingerprint of the NPU libraries that [backend] loaded (at the time it was created).
     * An optimization records the state of the backend it actually measured with.
     */
    private val usedLibraries: (InferenceBackend) -> String = { "" },
    /** The web admin, read at every start; `null` leaves it out of the server. */
    private val adminBackend: () -> AdminBackend? = { null },
    /** Awaited before a server listens: the key store must be loaded (and migrated) before the first request. */
    private val adminReady: suspend () -> Unit = {},
    /** Memory factors measured on earlier loads; shared by every engine started here. */
    private val memoryMeasurements: MemoryMeasurements = InMemoryMeasurements(),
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

    /** Library state of the backend of [engine] (fixed at server start). */
    private var engineLibraries: String = ""
    private var jobs: List<Job> = emptyList()

    /** Running optimization (automatic or manual). At most one at a time; set under [optimizationLock]. */
    @Volatile
    private var optimization: Job? = null
    private val optimizationLock = Any()

    /** Set by [cancelOptimization]: this cancel comes from the user, the server keeps running and needs a model again. */
    private val userCancelledOptimization = AtomicBoolean(false)

    /** true while a manual optimization runs with the server stopped. A start is then rejected. */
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
     * Reads the saved settings and starts. No effect if the server is already running.
     * Runs in the controller's own scope: if the caller is cancelled, the start still ends
     * cleanly and no half-started server is left behind.
     */
    suspend fun start() = scope.async { lifecycle.withLock { startUnlocked() } }.await()

    /** Stops the server and unloads the model. Runs in the controller's scope like [start]. */
    suspend fun stop() = scope.async { lifecycle.withLock { stopUnlocked() } }.await()

    /** Publishes [ServerStatus.Starting] instead of [ServerStatus.Stopped] in between, so observers see no real stop. */
    suspend fun restart() = scope.async {
        // One critical section for both halves: a stop() arriving meanwhile queues behind the restart and wins,
        // instead of running between the halves and being undone by the start.
        lifecycle.withLock {
            stopUnlocked(ServerStatus.Starting)
            startUnlocked()
        }
    }.await()

    /**
     * True when a server could listen on [port] of this controller's host right now: a socket is opened there and
     * closed again. Another program may still take the port before a restart binds it.
     */
    fun portAvailable(port: Int): Boolean = try {
        ServerSocket().use { it.bind(InetSocketAddress(host, port)) }
        true
    } catch (_: IOException) {
        false
    }

    /** For the UI: restart independent of the lifecycle of the activity or the ViewModel. */
    fun restartInBackground(): Job = scope.launch { restart() }

    private suspend fun startLocked() = lifecycle.withLock { startUnlocked() }

    /** Call only with [lifecycle] held. */
    private suspend fun startUnlocked() {
        if (server != null) return
        if (standaloneOptimization) {
            log.log(ServerLog.Level.WARN, "Server starts only after the running optimization", null)
            mutableStatus.value = ServerStatus.BlockedByOptimization
            // The run may have ended since the check above, with its completion handler seeing a status that was
            // not yet Blocked: nothing would retry. Re-check under the same lock and carry on if it is over.
            if (standaloneOptimization) return
        }
        mutableStatus.value = ServerStatus.Starting
        adminReady()
        val settings = settingsStore.current()
        // The factory may hash large libraries: on IO, never on the calling thread.
        val (newBackend, newLibraries) = withContext(Dispatchers.IO) { backendFactory().let { it to usedLibraries(it) } }
        // Keys, the auth switch and the context size are read on every use: a change applies immediately.
        val current = java.util.concurrent.atomic.AtomicReference(settings)
        val settingsJob = scope.launch { settingsStore.settings.collect { current.set(it) } }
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
            processMemoryBytes = ::readOwnRssBytes,
            measurements = memoryMeasurements,
            contextTokens = { current.get().contextTokens },
            log = log,
        )
        val newServer = PocketNodeServer(
            ApiDeps(
                engine = newEngine,
                catalog = catalog,
                keys = adminState.keys,
                authDisabled = { current.get().authDisabled },
                requests = adminState.requests,
                admin = adminBackend()?.let { AdminDeps(adminState, it) },
                corsEnabled = { settings.corsEnabled },
                internetAccess = { current.get().internetAccess },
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
        // Unknown device: measure before the first answer. Started before the server listens, and UNDISPATCHED,
        // so the engine rejects requests from the first request on. Afterwards the winner is loaded.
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
            // Not a user cancel: the attempt does not count, the measurement runs again at the next start.
            autoOptimization?.let { job ->
                job.cancelAndJoin()
                runCatching { newEngine.unload() }
            }
            val cause = if (e is BindException || e.cause is BindException) FailureCause.PortInUse(settings.port)
            else FailureCause.Raw(e.message ?: e::class.simpleName.orEmpty())
            log.log(ServerLog.Level.ERROR, "Server could not start: ${cause.logText()}", e)
            mutableStatus.value = ServerStatus.Failed(cause)
            return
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
        log.log(ServerLog.Level.INFO, "Server running on port $port", null)

        if (autoOptimization == null && selected != null && catalog.find(selected) != null) {
            jobs = jobs + scope.launch {
                // A load failure leaves the server running. It is then reported in EngineState.lastError.
                runCatching { newEngine.load(selected) }
                    .onFailure { log.log(ServerLog.Level.WARN, "Selected model '$selected' not loaded", it) }
            }
        }
    }

    /** Call only with [lifecycle] held. */
    private suspend fun stopUnlocked(finalStatus: ServerStatus = ServerStatus.Stopped) {
        // An optimization on the server's engine ends with it. It does not count as a user cancel.
        if (!standaloneOptimization) optimization?.cancelAndJoin()
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        server?.let {
            withContext(Dispatchers.IO) { it.stop() }
            saveKeyUsage()
        }
        engine?.let { runCatching { it.unload() } }
        server = null
        engine = null
        mutableStatus.value = finalStatus
    }

    /**
     * Loads a model and remembers it for the next start. Only while the server is running.
     *
     * The explicit "Load" in the app is the first load of a model in the sense of the spec: on a device
     * without a profile (and as long as the attempt log allows it) the automatic optimization measures first and
     * loads the winner. A silent load through an API request deliberately does not trigger it (the request
     * would otherwise get a 503 for minutes). If the measurement yields no winner, the model is loaded normally.
     *
     * [force] is the user's "load anyway" after a refusal for lack of memory: it skips the memory check and the
     * automatic optimization (which checks memory the same way, so it would only use up an attempt).
     */
    suspend fun loadModel(id: String, force: Boolean = false) {
        val (active, libraries) = lifecycle.withLock { engine?.let { it to engineLibraries } }
            ?: throw IllegalStateException("The server is not running")
        val coordinator = profiles.takeUnless { force }
        if (coordinator != null) {
            // In the controller's scope: the catalog lookup (lists the model folder), the attempt log and the
            // start of the run (UNDISPATCHED) read files. None of it on the calling (main) thread.
            val run = scope.async(Dispatchers.IO) {
                val file = catalog.find(id) ?: return@async null
                if (!coordinator.shouldAutoOptimize(file)) return@async null
                launchOptimization { runOptimization(coordinator, active, file, automatic = true, loadWinner = true, libraries = libraries) }
            }.await()
            if (run != null) {
                run.join()
                if (lifecycle.withLock { engine } !== active) throw IllegalStateException("The server is not running")
                if (active.state.value.loaded?.id == id) {
                    settingsStore.update { it.copy(selectedModel = id) }
                    return
                }
            }
        }
        // EngineManager.load looks the model up in the catalog (lists the model folders): never on the calling (main) thread.
        withContext(Dispatchers.IO) { active.load(id, skipMemoryCheck = force) }
        settingsStore.update { it.copy(selectedModel = id) }
    }

    /**
     * What [file]'s model can do, from the running server's engine (cached per file version); without a running
     * server nothing is known and the model counts as text-only. May read the model file once: not for the main thread.
     */
    fun capabilities(file: ModelFile): ModelCapabilities = engine?.capabilities(file) ?: ModelCapabilities()

    /** Unloads the model of the running server; the selection stays for the next start. No effect when stopped. */
    suspend fun unloadModel() {
        val active = lifecycle.withLock { engine } ?: return
        // Freeing a large model takes a moment: never on the calling thread.
        withContext(Dispatchers.IO) { active.unload() }
    }

    /** True while an optimization job runs (also before the measurement itself has begun). */
    val optimizationRunning: Boolean get() = synchronized(optimizationLock) { optimization?.isActive == true }

    /** Saves the counted key usage; a failure is logged, the counts stay in memory for the next save. */
    private suspend fun saveKeyUsage() {
        try {
            adminState.keys.flushUsage()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.log(ServerLog.Level.WARN, "Saving API key usage failed", e)
        }
    }

    /**
     * The app goes to the background. A measurement with the server stopped runs without a foreground service and
     * wake lock; Android could freeze it mid-measurement and produce a wrong profile.
     * It is therefore cancelled without saving and without counting an attempt (hint BACKGROUNDED).
     * A measurement on the running server continues under its foreground service.
     */
    fun appMovedToBackground() {
        if (!standaloneOptimization) return
        profiles?.cancelForBackground()
        optimization?.cancel()
    }

    /**
     * Starts the optimization manually for [modelId], otherwise for the loaded, the selected or the first model.
     * If the server is running, it uses its engine and loads the winner afterwards. If it is stopped, it measures with
     * its own engine, which is discarded afterwards; a server start is rejected in the meantime.
     * Returns `null` if an optimization is already running or there are no profiles.
     */
    fun startOptimization(modelId: String? = null): Job? {
        val coordinator = profiles ?: return null
        val job = launchOptimization {
            val (target, standalone, libraries) = try {
                lifecycle.withLock {
                    engine?.let { Triple(it, false, engineLibraries) }
                        ?: run {
                            // Synchronous and under the lock: a server start sees the optimization immediately.
                            standaloneOptimization = true
                            try {
                                // The factory may hash large libraries: on IO, never on the calling (main) thread.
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
                log.log(ServerLog.Level.ERROR, "Optimization not started: engine not created", e)
                return@launchOptimization
            }
            try {
                // The catalog lookup lists the model folders: the run starts UNDISPATCHED, possibly on the calling (main) thread.
                val file = withContext(Dispatchers.IO) { optimizationTarget(modelId, target) }
                if (file == null) {
                    val reason = if (modelId != null) "Model '$modelId' not found" else "no model installed"
                    log.log(ServerLog.Level.WARN, "Optimization not started: $reason", null)
                    return@launchOptimization
                }
                runOptimization(coordinator, target, file, automatic = false, loadWinner = !standalone, libraries = libraries)
            } finally {
                // The own engine is unloaded after exclusive and is discarded here.
                if (standalone) standaloneOptimization = false
            }
        }
        if (job == null) log.log(ServerLog.Level.INFO, "Optimization already running", null)
        // A start rejected during the measurement with the server stopped is made up afterwards, however it
        // ends: the foreground service is then already running and holds the wake and Wi-Fi locks. Only after the job ends,
        // so the automatic optimization of the new server does not fail on the still active measurement.
        job?.invokeOnCompletion {
            if (mutableStatus.value == ServerStatus.BlockedByOptimization) scope.launch { startLocked() }
        }
        return job
    }

    /** Cancels the running optimization (user cancel: no further automatic measurement for this model). */
    fun cancelOptimization() {
        // Under the same lock as the launch: the flag cannot be reset after this cancel by a run that is just starting.
        synchronized(optimizationLock) {
            if (optimization?.isActive == true) userCancelledOptimization.set(true)
        }
        profiles?.cancel()
        optimization?.cancel()
    }

    /**
     * Starts [block] in the controller's scope unless another optimization is running. UNDISPATCHED: the block
     * runs immediately up to its first suspension, so the engine already rejects requests on return.
     */
    private fun launchOptimization(block: suspend () -> Unit): Job? = synchronized(optimizationLock) {
        if (optimization?.isActive == true) return null
        // Reset here, before the job exists and can be cancelled, not inside the job where a fast cancel could be wiped.
        userCancelledOptimization.set(false)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { block() }.also { optimization = it }
    }

    private suspend fun runOptimization(
        coordinator: ProfileCoordinator,
        target: EngineManager,
        file: ModelFile,
        automatic: Boolean,
        loadWinner: Boolean,
        /** Library state of the backend that is measured with. */
        libraries: String,
    ) {
        val result = try {
            coordinator.optimize(coordinator.optimizer(target, { heat.value }, availableMemoryBytes), file, automatic, libraries)
        } catch (e: CancellationException) {
            // A cancel by the user leaves the server without a model: load it again. Any other cancel (server
            // stopping, restart) must not reload: the engine goes away with the server.
            if (loadWinner && userCancelledOptimization.getAndSet(false)) {
                withContext(NonCancellable) { reload(target, file, "Model after the cancelled optimization") }
            }
            throw e
        } catch (e: Exception) {
            log.log(ServerLog.Level.ERROR, "Optimization for ${file.id} failed", e)
            null
        }
        // Outside exclusive: afterwards the server accepts requests again. Whatever the outcome (Done, AllFailed,
        // TooWarm, error), the model is loaded again, otherwise the server stays without one.
        if (loadWinner) {
            reload(target, file, if (result is OptimizationResult.Done) "Winner of the optimization" else "Model after the optimization")
        }
    }

    /** The normal load of [file]; a failure is only logged (WARN), never thrown. */
    private suspend fun reload(target: EngineManager, file: ModelFile, what: String) {
        try {
            target.load(file.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.log(ServerLog.Level.WARN, "$what for ${file.id} not loaded", e)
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
