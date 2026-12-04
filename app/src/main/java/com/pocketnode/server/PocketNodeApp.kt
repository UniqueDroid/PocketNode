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
import com.pocketnode.server.settings.SettingsStore
import java.io.File
import java.time.LocalDate

/** Holds the app-wide objects. Service and UI share the same instances. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val settingsStore = SettingsStore(
        PreferenceDataStoreFactory.create { appContext.preferencesDataStoreFile("settings") },
    )

    /** `Android/data/com.pocketnode.server/files/models`, reachable via `adb push`. */
    val modelsDir: File = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "models").apply { mkdirs() }

    /** Cache for translated GPU shaders so that later starts are faster. */
    val engineCacheDir: File = File(appContext.cacheDir, "litert").apply { mkdirs() }

    val eventLog = EventLog()

    /** Lives as long as the process. Service and UI control the server through it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Read by the engine per request; follows the setting without blocking on DataStore. */
    private val conversationReuse = ConversationReuseSwitch()

    private val modelFolderState = MutableStateFlow<String?>(null)
    private val modelFolderLoaded = CompletableDeferred<Unit>()

    /** The model folder setting; updated before it emits, so a reload on a change sees the new folder. */
    val modelFolder: StateFlow<String?> = modelFolderState.asStateFlow()

    /** Duplicate pairs (id, skipped path) that were logged already; cleared when the folder changes. */
    private val loggedDuplicates: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        conversationReuse.follow(scope, settingsStore.settings.map { it.conversationReuse }.distinctUntilChanged())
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
        return LiteRtLmBackend(cacheDir = engineCacheDir.path, npuLibraryDir = npuPath, log = eventLog, conversationReuse = { conversationReuse.enabled })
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

    val controller = ServerController(
        settingsStore = settingsStore,
        catalog = catalog,
        backendFactory = { createBackend() },
        cpuThreads = { deviceInfo.recommendedThreads() },
        log = eventLog,
        scope = scope,
        heat = thermalMonitor.heat,
        availableMemoryBytes = { deviceInfo.availableMemoryBytes() },
        profiles = profiles,
        usedLibraries = { backendLibraries[it] ?: UNKNOWN_LIBRARIES },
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
