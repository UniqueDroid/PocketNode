package com.pocketnode.server

import com.pocketnode.server.admin.AdminBackend
import com.pocketnode.server.admin.AdminLogEntry
import com.pocketnode.server.admin.AdminModel
import com.pocketnode.server.admin.AdminOptimization
import com.pocketnode.server.admin.AdminSettings
import com.pocketnode.server.admin.AdminSettingsPatch
import com.pocketnode.server.admin.AdminState
import com.pocketnode.server.admin.AdminStatus
import com.pocketnode.server.admin.SettingsChange
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.CONTEXT_SIZES
import com.pocketnode.server.engine.DEFAULT_CONTEXT_TOKENS
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.ModelSource
import com.pocketnode.server.profile.CandidateErrors
import com.pocketnode.server.profile.CandidateOutcome
import com.pocketnode.server.profile.CandidateResult
import com.pocketnode.server.profile.EngineChoice
import com.pocketnode.server.profile.ModelMeasurement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.lang.management.ManagementFactory
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.LocalDate

/** The desktop run's event log: kept in memory for the web admin and echoed to stderr. */
class DevEventLog(private val capacity: Int = 500) : ServerLog {
    private val entries = ArrayDeque<AdminLogEntry>()
    private var seq = 0L

    override fun log(level: ServerLog.Level, message: String, error: Throwable?) {
        synchronized(this) {
            entries.addLast(
                AdminLogEntry(++seq, System.currentTimeMillis(), level.name.lowercase(), message, error?.let { it.message ?: it.javaClass.simpleName }),
            )
            while (entries.size > capacity) entries.removeFirst()
        }
        ServerLog.Stderr.log(level, message, error)
    }

    fun info(message: String) = log(ServerLog.Level.INFO, message, null)

    fun after(afterSeq: Long): List<AdminLogEntry> = synchronized(this) { entries.filter { it.seq > afterSeq } }
}

/**
 * [AdminBackend] for the desktop run (DevMain): the dev engine and catalog, settings in memory, a fake optimization
 * that reports progress for a few seconds. Settings are stored and shown but only port, auth and CORS take effect.
 * [port] is the port the server listens on now; [restart] restarts it on the stored port without blocking.
 */
class DevAdminBackend(
    private val engine: EngineManager,
    private val catalog: ModelCatalog,
    private val state: AdminState,
    private val log: DevEventLog,
    private val passwordHash: String,
    private val host: String,
    initialPort: Int,
    private val port: () -> Int,
    private val restart: () -> Unit,
    /** Load time of the fake backend, for a load progress bar; null when unknown (real engine). */
    private val fakeLoadMs: Long? = null,
) : AdminBackend {
    @Volatile
    private var settings = AdminSettings(
        port = initialPort,
        authDisabled = false,
        accelerator = "auto",
        autoSwitch = true,
        corsEnabled = false,
        autostart = false,
        idleUnloadMinutes = 0,
        conversationReuse = true,
        internetAccess = true,
        contextTokens = DEFAULT_CONTEXT_TOKENS,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var optimization: Job? = null
    @Volatile private var optimizingModel: String? = null
    @Volatile private var progress: String? = null
    @Volatile private var result: JsonElement? = null
    @Volatile private var lastMeasuredModel: String? = null
    @Volatile private var loadStartedAt: Long? = null

    override fun passwordHash(): String = passwordHash

    override fun status(): AdminStatus {
        val s = engine.state.value
        val running = optimization?.isActive == true
        val loadMs = fakeLoadMs
        val started = loadStartedAt
        return AdminStatus(
            running = true,
            port = port(),
            endpoints = addresses().map { "http://$it:${port()}/v1" },
            model = s.loaded?.id,
            loading = s.loading,
            loadProgress = if (s.loading != null && loadMs != null && started != null) {
                ((System.currentTimeMillis() - started).toFloat() / loadMs).coerceIn(0f, 0.95f)
            } else {
                null
            },
            accelerator = s.loaded?.accelerator?.name?.lowercase(),
            profile = when {
                running -> "optimizing"
                result != null -> "measured"
                else -> "none"
            },
            tokensPerSecond = s.lastTokensPerSecond,
            modelMemoryMb = s.loaded?.let { Runtime.getRuntime().let { r -> (r.totalMemory() - r.freeMemory()) / MIB } },
            freeMemoryMb = freeMemoryMb(),
            queue = s.waiting,
            runningRequests = if (s.running) 1 else 0,
            batteryC = 31.5,
            thermal = "none",
            heat = "admit",
            reuseShare = state.requests.reuseShare(),
            requestsToday = state.requests.todayCount(),
            activeKeys = state.keys.activeCount(),
            authDisabled = settings.authDisabled,
            contextTokens = s.loaded?.contextTokens,
            contextFixed = s.loaded?.contextFixed == true,
        )
    }

    override fun models(): List<AdminModel> {
        val loaded = engine.state.value.loaded?.id
        return catalog.list().map {
            AdminModel(
                id = it.id,
                name = File(it.path).name,
                sizeBytes = it.sizeBytes,
                source = if (it.source == ModelSource.FOLDER) "folder" else "imported",
                loaded = it.id == loaded,
                profiled = result != null && it.id == lastMeasuredModel,
                vision = engine.capabilities(it).vision,
            )
        }
    }

    override suspend fun load(modelId: String, force: Boolean) {
        loadStartedAt = System.currentTimeMillis()
        try {
            engine.load(modelId, skipMemoryCheck = force)
            log.info("Model $modelId loaded")
        } finally {
            loadStartedAt = null
        }
    }

    override suspend fun unload() {
        engine.unload()
        log.info("Model unloaded")
    }

    override fun settings(): AdminSettings = settings

    override suspend fun updateSettings(patch: AdminSettingsPatch): SettingsChange {
        patch.port?.let { require(it in 1024..65535) { "Port must be between 1024 and 65535" } }
        patch.accelerator?.let { require(it in setOf("auto", "gpu", "cpu")) { "Accelerator must be auto, gpu or cpu" } }
        patch.idleUnloadMinutes?.let { require(it in 0..240) { "Idle unload must be 0 to 240 minutes" } }
        patch.contextTokens?.let { require(it in CONTEXT_SIZES) { "Context size must be one of ${CONTEXT_SIZES.joinToString()}" } }
        val (old, new) = synchronized(this) {
            val old = settings
            settings = old.copy(
                port = patch.port ?: old.port,
                authDisabled = patch.authDisabled ?: old.authDisabled,
                accelerator = patch.accelerator ?: old.accelerator,
                autoSwitch = patch.autoSwitch ?: old.autoSwitch,
                corsEnabled = patch.corsEnabled ?: old.corsEnabled,
                autostart = patch.autostart ?: old.autostart,
                idleUnloadMinutes = patch.idleUnloadMinutes ?: old.idleUnloadMinutes,
                conversationReuse = patch.conversationReuse ?: old.conversationReuse,
                internetAccess = patch.internetAccess ?: old.internetAccess,
                contextTokens = patch.contextTokens ?: old.contextTokens,
            )
            old to settings
        }
        // Same rule as the app: these settings take effect with a server restart.
        val restarting = new.port != old.port || new.accelerator != old.accelerator || new.autoSwitch != old.autoSwitch ||
            new.corsEnabled != old.corsEnabled || new.idleUnloadMinutes != old.idleUnloadMinutes
        log.info("Settings changed from the web admin" + if (restarting) ", restarting" else "")
        return SettingsChange(restarting, new.port)
    }

    override fun restartInBackground() = restart()

    override fun startOptimization(modelId: String?): Boolean = synchronized(this) {
        if (optimization?.isActive == true) return false
        val model = if (modelId != null) {
            catalog.find(modelId)
        } else {
            engine.state.value.loaded?.id?.let(catalog::find) ?: catalog.list().firstOrNull()
        } ?: return false
        optimizingModel = model.id
        progress = "Starting"
        log.info("Optimization of ${model.id} started")
        optimization = scope.launch {
            try {
                delay(STEP_MS)
                FAKE_CANDIDATES.forEachIndexed { i, c ->
                    val threads = if (c.accelerator == Accelerator.CPU) ", ${c.cpuThreads} threads" else ""
                    progress = "Candidate ${i + 1} of ${FAKE_CANDIDATES.size}: ${c.accelerator}$threads"
                    delay(STEP_MS)
                }
                result = resultJson.encodeToJsonElement(ModelMeasurement.serializer(), measurement(model))
                lastMeasuredModel = model.id
                log.info("Optimization of ${model.id} finished")
            } finally {
                progress = null
                optimizingModel = null
            }
        }
        true
    }

    override fun cancelOptimization() {
        if (optimization?.isActive == true) {
            optimization?.cancel()
            log.log(ServerLog.Level.WARN, "Optimization cancelled", null)
        }
    }

    override fun optimization(): AdminOptimization {
        val running = optimization?.isActive == true
        return AdminOptimization(
            running = running,
            modelId = optimizingModel.takeIf { running },
            progress = progress.takeIf { running },
            result = result,
        )
    }

    override fun log(afterSeq: Long): List<AdminLogEntry> = log.after(afterSeq)

    /** The addresses clients use: the bound host, or every IPv4 address when bound to all interfaces. */
    private fun addresses(): List<String> {
        if (host != "0.0.0.0") return listOf(host)
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .map { it.hostAddress }
                .sortedBy { it.startsWith("127.") }
        }.getOrDefault(listOf("127.0.0.1"))
    }

    /** Free system memory; in containers that report none, the JVM's headroom instead. */
    private fun freeMemoryMb(): Long {
        val system = (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.freeMemorySize ?: 0L
        val runtime = Runtime.getRuntime()
        val free = if (system > 0) system else runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        return free / MIB
    }

    private fun measurement(model: ModelFile) = ModelMeasurement(
        modelName = File(model.path).name,
        sizeBytes = model.sizeBytes,
        measuredOn = LocalDate.now().toString(),
        litertlmVersion = "dev",
        choice = EngineChoice(Accelerator.GPU, cpuThreads = 4, memoryFactor = 0.8),
        candidates = FAKE_CANDIDATES,
    )

    private companion object {
        const val MIB = 1024L * 1024
        const val STEP_MS = 1_200L
        val resultJson = Json { encodeDefaults = true }
        val FAKE_CANDIDATES = listOf(
            CandidateResult(Accelerator.GPU, null, CandidateOutcome.OK, loadMs = 2_400, prefillTps = 410.5, decodeTps = 12.8, memoryMb = 2_150),
            CandidateResult(Accelerator.NPU, null, CandidateOutcome.UNAVAILABLE, error = CandidateErrors.NPU_LIBRARIES_MISSING),
            CandidateResult(Accelerator.CPU, 4, CandidateOutcome.OK, loadMs = 1_800, prefillTps = 95.2, decodeTps = 8.4, memoryMb = 1_980),
            CandidateResult(Accelerator.CPU, 2, CandidateOutcome.OK, loadMs = 1_750, prefillTps = 61.0, decodeTps = 6.1, memoryMb = 1_960),
            CandidateResult(
                Accelerator.GPU, null, CandidateOutcome.FAILED,
                error = "Speculative decoding is not supported by this model", speculativeDecoding = true,
            ),
        )
    }
}
