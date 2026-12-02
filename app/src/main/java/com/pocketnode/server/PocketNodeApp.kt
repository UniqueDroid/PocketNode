package com.pocketnode.server

import android.app.Application
import android.content.Context
import android.os.Build
import android.system.Os
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.DirectoryModelCatalog
import com.pocketnode.server.engine.litert.LiteRtLmBackend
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

    val catalog = DirectoryModelCatalog(modelsDir)
    // Adopt the downloads first, then clean up: partial files of running downloads stay.
    val downloader = ModelDownloader(appContext, modelsDir)
    val importer = ModelImporter(modelsDir, keepParts = downloader.ownedPartNames())
    val deviceInfo = DeviceInfo(appContext)
    val eventLog = EventLog()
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
        return LiteRtLmBackend(cacheDir = engineCacheDir.path, npuLibraryDir = npuPath, log = eventLog)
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

    /** Lives as long as the process. Service and UI control the server through it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
