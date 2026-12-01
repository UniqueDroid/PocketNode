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

/** Hält die app-weiten Objekte. Service und Oberfläche teilen sich dieselben Instanzen. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val settingsStore = SettingsStore(
        PreferenceDataStoreFactory.create { appContext.preferencesDataStoreFile("settings") },
    )

    /** `Android/data/com.pocketnode.server/files/models`, erreichbar über `adb push`. */
    val modelsDir: File = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "models").apply { mkdirs() }

    /** Cache für übersetzte GPU-Shader, damit spätere Starts schneller sind. */
    val engineCacheDir: File = File(appContext.cacheDir, "litert").apply { mkdirs() }

    val catalog = DirectoryModelCatalog(modelsDir)
    // Erst die Downloads übernehmen, dann aufräumen: Teildateien laufender Downloads bleiben.
    val downloader = ModelDownloader(appContext, modelsDir)
    val importer = ModelImporter(modelsDir, keepParts = downloader.ownedPartNames())
    val deviceInfo = DeviceInfo(appContext)
    val eventLog = EventLog()
    val thermalMonitor = ThermalMonitor(appContext)

    /** Remembers whether server mode was already opened automatically for the current server run. */
    val serverModeAutoOpen = com.pocketnode.server.ui.ServerModeAutoOpen()

    /** NPU-Bibliotheken des Herstellers, vom Nutzer hinzugefügt (intern, `files/npu`). */
    val npuDir: File = File(appContext.filesDir, "npu")

    /** Import und Verwaltung der NPU-Bibliotheken (für die Oberfläche). Änderungen gelten ab dem nächsten Serverstart. */
    val npuLibraries = NpuLibraryStore(npuDir)

    val profileStore = ProfileStore(appContext.filesDir, appContext.cacheDir, { readBundledProfiles(appContext) }, eventLog)

    /** Kleine Merkzettel der Diagnose (Warnhinweis, NPU-Fingerabdruck der letzten Optimierung). */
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
        // Der Stand des Backends, mit dem gemessen wurde, nicht der des Ordners am Ende des Laufs.
        recordFingerprint = { used -> withContext(Dispatchers.IO) { diagnosisPrefs.recordedFingerprint = used } },
    )

    /**
     * Bei jedem Serverstart neu ausgewertet: Liegen NPU-Bibliotheken im Ordner, wird der Suchpfad der
     * Hersteller-Laufzeit gesetzt und die NPU als Stufe freigeschaltet.
     */
    private fun createBackend(): LiteRtLmBackend {
        val npuPath = if (HardwareCapabilities(npuDir).npuAvailable()) npuDir.path else null
        if (npuPath != null) {
            try {
                Os.setenv("ADSP_LIBRARY_PATH", npuPath, true)
            } catch (e: Exception) {
                eventLog.log(ServerLog.Level.WARN, "NPU-Suchpfad ließ sich nicht setzen", e)
            }
        }
        return LiteRtLmBackend(cacheDir = engineCacheDir.path, npuLibraryDir = npuPath, log = eventLog)
            .also { backendLibraries[it] = librariesLoadedBy(npuPath) }
    }

    /** Bibliotheksstand je erzeugtem Backend; Backends, die niemand mehr hält, fallen heraus. */
    private val backendLibraries = Collections.synchronizedMap(WeakHashMap<InferenceBackend, String>())

    /** Fingerabdruck der Bibliotheken, die ein jetzt erzeugtes Backend lädt (`""` ohne NPU-Pfad, [UNKNOWN_LIBRARIES] bei Lesefehler). */
    private fun librariesLoadedBy(npuPath: String?): String =
        if (npuPath == null) "" else try {
            npuLibraries.fingerprint().orEmpty()
        } catch (e: Exception) {
            eventLog.log(ServerLog.Level.WARN, "NPU-Bibliotheken nicht lesbar, Stand unbekannt", e)
            UNKNOWN_LIBRARIES
        }

    /** Lebt so lange wie der Prozess. Service und Oberfläche steuern den Server darüber. */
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
        /** Passt zu keinem echten Fingerabdruck: Die Oberfläche empfiehlt dann neu messen. */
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
