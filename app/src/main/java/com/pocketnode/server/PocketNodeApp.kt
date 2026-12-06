package com.pocketnode.server

import android.app.Application
import android.content.Context
import android.os.Build
import android.system.Os
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import com.pocketnode.server.api.ServerLog
import android.os.Environment
import android.os.Looper
import com.pocketnode.server.engine.CombinedModelCatalog
import com.pocketnode.server.engine.DirectoryModelCatalog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import com.pocketnode.server.engine.litert.LiteRtLmBackend
import com.pocketnode.server.settings.ConversationReuseSwitch
import com.pocketnode.server.service.ServerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.pocketnode.server.hardware.DeviceInfo
import com.pocketnode.server.hardware.ThermalMonitor
import com.pocketnode.server.models.ModelDownloader
import com.pocketnode.server.models.ModelImporter
import com.pocketnode.server.profile.DeviceIdentityReader
import com.pocketnode.server.profile.HardwareCapabilities
import com.pocketnode.server.profile.ProfileCoordinator
import com.pocketnode.server.ui.SharedChargeHintPrefs
import com.pocketnode.server.ui.SharedDiagnosisPrefs
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.WeakHashMap
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.profile.NpuLibraryStore
import com.pocketnode.server.profile.ProfileStore
import com.pocketnode.server.profile.cpuThreadOptions
import com.pocketnode.server.profile.readBundledProfiles
import com.pocketnode.server.settings.MemoryMeasurementStore
import com.pocketnode.server.settings.SettingsChanges
import com.pocketnode.server.settings.SettingsStore
import com.pocketnode.server.admin.AdminState
import com.pocketnode.server.admin.AdminStore
import com.pocketnode.server.admin.ApiKeyStore
import com.pocketnode.server.admin.AppAdminBackend
import com.pocketnode.server.hardware.readOwnRssBytes
import com.pocketnode.server.service.ServerStatus
import kotlinx.coroutines.CancellationException
import java.io.File
import java.time.LocalDate

/** Holds the app-wide objects. Service and UI share the same instances. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    /** One DataStore for the settings, the API keys and the admin password (DataStore allows one instance per file). */
    private val settingsData = PreferenceDataStoreFactory.create { appContext.preferencesDataStoreFile("settings") }

    val settingsStore = SettingsStore(settingsData)

    /** `Android/data/com.pocketnode.server/files/models`, reachable via `adb push`. */
    val modelsDir: File = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "models").apply { mkdirs() }

    /** Cache for translated GPU shaders so that later starts are faster. */
    val engineCacheDir: File = File(appContext.cacheDir, "litert").apply { mkdirs() }

    val eventLog = EventLog()

    /** Lives as long as the process. Service and UI control the server through it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Memory factors measured on real loads, per model file and context size (same DataStore, key `measured_memory`).
     * Reads and saves on IO.
     */
    private val memoryMeasurements = MemoryMeasurementStore(settingsData, CoroutineScope(scope.coroutineContext + Dispatchers.IO))

    /** API keys and admin password; a password change ends every admin session. */
    private val adminStore: AdminStore =
        AdminStore(settingsData, onPasswordChanged = { adminState.sessions.clear() }, log = eventLog)

    /** Keys, request log, sessions and sign-in throttle for the whole process: every server start gets this one. */
    val adminState: AdminState = AdminState(ApiKeyStore(adminStore, log = eventLog))

    /** The encoded admin password, following the DataStore; `null` also until its first read. */
    private val adminPasswordHash = MutableStateFlow<String?>(null)
    private val adminPasswordRead = CompletableDeferred<Unit>()

    /** Completes once the password is read and the keys are loaded and migrated (also when that failed). */
    private val adminReady = CompletableDeferred<Unit>()

    init {
        scope.launch {
            try {
                adminStore.passwordHash.collect {
                    adminPasswordHash.value = it
                    adminPasswordRead.complete(Unit)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                eventLog.log(ServerLog.Level.ERROR, "Admin password could not be read", e)
            } finally {
                adminPasswordRead.complete(Unit)
            }
        }
        scope.launch {
            try {
                adminPasswordRead.await()
                adminState.keys.init()
                // Named in the device language at the time of the update; the user can rename it later.
                adminStore.migrateLegacyKey(adminState.keys, appContext.getString(R.string.keys_legacy_name))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Without keys /v1 rejects every key (unless auth is off) and key writes are refused; the next app
                // start reads them again.
                eventLog.log(ServerLog.Level.ERROR, "API keys could not be read or migrated", e)
            } finally {
                adminReady.complete(Unit)
            }
        }
        adminState.keys.startUsageFlush(scope)
    }

    /**
     * Waits until the admin password is read and the API keys are loaded and migrated. Every server start waits
     * for it; screens that change keys wait for it before their first write.
     */
    suspend fun awaitAdminReady() = adminReady.await()

    /** [awaitAdminReady] without waiting: `true` once the keys are loaded (or failed to load). */
    val adminIsReady: Boolean get() = adminReady.isCompleted

    /** The stored admin password hash; emits only real values (no `null` before the first read). */
    val adminPasswordStored: Flow<String?> get() = adminStore.passwordHash

    /** Sets, changes (`password`) or removes (`null`) the admin password; ends all web sessions. Hashing is CPU-heavy but runs off the calling thread. */
    suspend fun setAdminPassword(password: String?) = adminStore.setPassword(password)

    /** Read by the engine per request; follows the setting without blocking on DataStore. */
    private val conversationReuse = ConversationReuseSwitch()

    /** The context size setting, read by the engine per load; `null` until the DataStore was read once. */
    @Volatile
    private var contextTokens: Int? = null

    private val modelFolderState = MutableStateFlow<String?>(null)
    private val modelFolderLoaded = CompletableDeferred<Unit>()

    /** The model folder setting; updated before it emits, so a reload on a change sees the new folder. */
    val modelFolder: StateFlow<String?> = modelFolderState.asStateFlow()

    /** Duplicate pairs (id, skipped path) that were logged already; cleared when the folder changes. */
    private val loggedDuplicates: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        conversationReuse.follow(scope, settingsStore.settings.map { it.conversationReuse }.distinctUntilChanged())
        scope.launch { settingsStore.settings.map { it.contextTokens }.distinctUntilChanged().collect { contextTokens = it } }
        // Never block the main thread on DataStore: the field is filled asynchronously.
        scope.launch {
            try {
                settingsStore.settings.map { it.modelFolder }.distinctUntilChanged().collect { path ->
                    loggedDuplicates.clear()
                    modelFolderState.value = path
                    modelFolderLoaded.complete(Unit)
                }
            } finally {
                // A collector that ends before its first value must not make every later lookup wait.
                modelFolderLoaded.complete(Unit)
            }
        }
    }

    /**
     * The model folder as a directory, or `null` without a folder or without "All files access". Off the
     * main thread it waits (briefly) for the first read of the setting so a server start right after the
     * process start does not miss the folder; on the main thread it never waits.
     */
    private fun modelFolderDir(): File? {
        if (!modelFolderLoaded.isCompleted && !Looper.getMainLooper().isCurrentThread) {
            runBlocking { withTimeoutOrNull(2_000) { modelFolderLoaded.await() } }
        }
        return modelFolderState.value?.takeIf { Environment.isExternalStorageManager() }?.let(::File)
    }

    /** Called on every list that meets the duplicate: logs each (id, path) pair once, never throws. */
    private fun onDuplicateModel(id: String, skippedPath: String) {
        try {
            if (loggedDuplicates.add("$id\u0000$skippedPath")) {
                eventLog.log(
                    ServerLog.Level.WARN,
                    "Model '$id' in the model folder is hidden by the imported model of the same name ($skippedPath)",
                    null,
                )
            }
        } catch (_: Exception) {
            // A log failure must not break the model list.
        }
    }

    val catalog = CombinedModelCatalog(DirectoryModelCatalog(modelsDir), folder = { modelFolderDir() }, onDuplicate = ::onDuplicateModel)
    // Adopt the downloads first, then clean up: partial files of running downloads stay.
    val downloader = ModelDownloader(appContext, modelsDir)
    val importer = ModelImporter(modelsDir, keepParts = downloader.ownedPartNames())
    val deviceInfo = DeviceInfo(appContext)
    val thermalMonitor = ThermalMonitor(appContext)

    /** Remembers whether server mode was already opened automatically for the current server run. */
    val serverModeAutoOpen = com.pocketnode.server.ui.ServerModeAutoOpen()

    /** The manufacturer's NPU libraries, added by the user (internal, `files/npu`). */
    val npuDir: File = File(appContext.filesDir, "npu")

    /** Import and management of the NPU libraries (for the UI). Changes apply from the next server start. */
    val npuLibraries = NpuLibraryStore(npuDir)

    val profileStore = ProfileStore(appContext.filesDir, appContext.cacheDir, { readBundledProfiles(appContext) }, eventLog)

    /** Small notes of the diagnosis (warning, NPU fingerprint of the last optimization). */
    val diagnosisPrefs = SharedDiagnosisPrefs(appContext)

    /** Remembers that the charge-limit hint on the overview was dismissed. */
    val chargeHintPrefs = SharedChargeHintPrefs(appContext)

    val profiles = ProfileCoordinator(
        store = profileStore,
        identity = DeviceIdentityReader.current(),
        capabilities = HardwareCapabilities(npuDir),
        threadOptions = cpuThreadOptions(deviceInfo.maxFrequencies()),
        litertlmVersion = BuildConfig.LITERTLM_VERSION,
        ramMb = deviceInfo.totalRamMb(),
        androidApi = Build.VERSION.SDK_INT,
        appVersion = BuildConfig.VERSION_NAME,
        today = { LocalDate.now().toString() },
        log = eventLog,
        recommendedThreads = { deviceInfo.recommendedThreads() },
        // The state of the backend that was measured with, not that of the folder at the end of the run.
        recordFingerprint = { used -> withContext(Dispatchers.IO) { diagnosisPrefs.recordedFingerprint = used } },
    )

    /**
     * Re-evaluated on every server start: if NPU libraries are in the folder, the search path of the
     * manufacturer's runtime is set and the NPU is enabled as a stage.
     */
    private fun createBackend(): LiteRtLmBackend {
        val npuPath = if (HardwareCapabilities(npuDir).npuAvailable()) npuDir.path else null
        if (npuPath != null) {
            try {
                Os.setenv("ADSP_LIBRARY_PATH", npuPath, true)
            } catch (e: Exception) {
                eventLog.log(ServerLog.Level.WARN, "Could not set the NPU search path", e)
            }
        }
        return LiteRtLmBackend(
            cacheDir = engineCacheDir.path,
            npuLibraryDir = npuPath,
            log = eventLog,
            conversationReuse = { conversationReuse.enabled },
            // Loads run on the engine's own thread, so a load right after the process start may wait for the DataStore.
            contextTokens = { contextTokens ?: runBlocking { settingsStore.current().contextTokens } },
        )
            .also { backendLibraries[it] = librariesLoadedBy(npuPath) }
    }

    /** Library state per created backend; backends that nobody holds any more drop out. */
    private val backendLibraries = Collections.synchronizedMap(WeakHashMap<InferenceBackend, String>())

    /** Fingerprint of the libraries that a backend created now loads (`""` without an NPU path, [UNKNOWN_LIBRARIES] on a read error). */
    private fun librariesLoadedBy(npuPath: String?): String =
        if (npuPath == null) "" else try {
            npuLibraries.fingerprint().orEmpty()
        } catch (e: Exception) {
            eventLog.log(ServerLog.Level.WARN, "NPU libraries not readable, state unknown", e)
            UNKNOWN_LIBRARIES
        }

    val controller: ServerController = ServerController(
        settingsStore = settingsStore,
        catalog = catalog,
        backendFactory = { createBackend() },
        cpuThreads = { deviceInfo.recommendedThreads() },
        log = eventLog,
        scope = scope,
        adminState = adminState,
        heat = thermalMonitor.heat,
        availableMemoryBytes = { deviceInfo.availableMemoryBytes() },
        profiles = profiles,
        usedLibraries = { backendLibraries[it] ?: UNKNOWN_LIBRARIES },
        adminBackend = { adminBackend },
        adminReady = { awaitAdminReady() },
        memoryMeasurements = memoryMeasurements,
    )

    /** Settings changes from the app and from the web admin: one rule for when the server restarts. */
    val settingsChanges: SettingsChanges = SettingsChanges(
        settingsStore,
        isRunning = { controller.status.value is ServerStatus.Running },
        restart = { controller.restartInBackground() },
    )

    private val adminBackend: AppAdminBackend = AppAdminBackend(
        controller = controller,
        settingsStore = settingsStore,
        settingsChanges = settingsChanges,
        catalog = catalog,
        state = adminState,
        eventLog = eventLog,
        passwordHash = { adminPasswordHash.value },
        heat = thermalMonitor.heat,
        scope = scope,
        profiles = profiles,
        addresses = { deviceInfo.addresses().map { it.ip } },
        freeMemoryBytes = { deviceInfo.availableMemoryBytes() },
        processMemoryBytes = ::readOwnRssBytes,
    )

    private companion object {
        /** Matches no real fingerprint: the UI then recommends measuring again. */
        const val UNKNOWN_LIBRARIES = "?"
    }
}

class PocketNodeApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

val Context.container: AppContainer get() = (applicationContext as PocketNodeApp).container
