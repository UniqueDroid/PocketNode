package com.pocketnode.server.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.os.Build
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pocketnode.server.AppContainer
import com.pocketnode.server.LocalNetworkAccess
import com.pocketnode.server.diagnosis.TestChatClient
import com.pocketnode.server.profile.NpuLibraryStore
import com.pocketnode.server.hardware.BatteryExemption
import com.pocketnode.server.hardware.readOwnRssBytes
import com.pocketnode.server.R
import com.pocketnode.server.container
import com.pocketnode.server.service.PocketNodeService
import com.pocketnode.server.service.ServerStatus
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = container
        val factory = viewModelFactory(app, applicationContext)
        // Auto-open server mode only while this activity is resumed (never from the background or BootReceiver).
        // RESUMED rather than STARTED: the battery exemption dialog only pauses this activity, so collecting again
        // on resume re-evaluates once the user returns from it.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(app.controller.status, app.settingsStore.settings.map { it.serverModeOnStart }) { status, on -> status to on }
                    .collect { (status, on) ->
                        if (app.serverModeAutoOpen.shouldOpen(status, on) { BatteryExemption.isExempt(this@MainActivity) }) {
                            startActivity(ServerModeActivity.intent(this@MainActivity))
                        }
                    }
            }
        }
        setContent {
            MaterialTheme(colorScheme = pocketNodeColors(isSystemInDarkTheme())) {
                PocketNodeUi(factory) { startActivity(ServerModeActivity.intent(this)) }
            }
        }
    }

    /**
     * A measurement with the server stopped runs without a foreground service; in the background Android could freeze it.
     * The controller then cancels it without saving. Not when the screen is rotated.
     */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) container.controller.appMovedToBackground()
    }

    /** The ViewModels outlive the activity. They therefore get only the application context and the controller scope. */
    private fun viewModelFactory(app: AppContainer, appContext: android.content.Context) = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = when (modelClass) {
            OverviewViewModel::class.java -> OverviewViewModel(
                status = app.controller.status,
                settings = app.settingsStore.settings,
                snapshot = { app.deviceInfo.snapshot() },
                localNetworkGranted = { LocalNetworkAccess.isGranted(appContext) },
                heat = app.thermalMonitor.heat,
                heatAction = app.controller.heatAction,
                batteryOptimized = { !BatteryExemption.isExempt(appContext) },
                activeKeys = { app.adminState.keys.activeCount() },
                // -1 until the keys are loaded: an empty list before that must not look like "no key yet".
                totalKeys = { if (app.adminIsReady) app.adminState.keys.list().size else -1 },
                profile = app.profiles.status,
                charge = app.thermalMonitor.charge,
                chargeHintDismissed = { app.chargeHintPrefs.dismissed },
                saveChargeHintDismissed = { app.chargeHintPrefs.dismissed = true },
                startServer = {
                    app.settingsStore.update { it.copy(serverWanted = true) }
                    PocketNodeService.start(appContext)
                    BatteryExemption.askOnce(appContext)
                },
                stopServer = { PocketNodeService.stop(appContext) },
                readRss = ::readOwnRssBytes,
            )
            DiagnosisViewModel::class.java -> TestChatClient({ app.settingsStore.current() }, app.adminState.keys.internalSecret).let { testChat -> DiagnosisViewModel(
                ask = { testChat.ask(it) },
                askWithTool = { testChat.ask(it, useTool = true) },
                log = app.eventLog,
                profile = app.profiles.status,
                serverStatus = app.controller.status,
                startOptimization = { app.controller.startOptimization() },
                cancelOptimization = { app.controller.cancelOptimization() },
                exportFile = { app.profileStore.exportFile() },
                listNpu = { app.npuLibraries.list() },
                importNpuFile = { name, input -> app.npuLibraries.import(name, input) },
                removeAllNpu = { app.npuLibraries.removeAll() },
                npuFingerprint = { NpuLibraryStore.fingerprintOf(it) },
                prefs = app.diagnosisPrefs,
            ) }
            ModelsViewModel::class.java -> ModelsViewModel(
                catalog = app.catalog,
                importer = app.importer,
                status = app.controller.status,
                loadModel = { id, force -> app.controller.loadModel(id, force) },
                startDownload = { url, token -> app.downloader.start(url, token) },
                downloads = app.downloader.progress,
                pollDownloads = { app.downloader.poll() },
                dismissDownload = { app.downloader.dismiss(it) },
                cancelDownload = { app.downloader.cancel(it) },
                modelFolder = app.modelFolder,
                capabilities = { app.controller.capabilities(it) },
                readRss = ::readOwnRssBytes,
            )
            SettingsViewModel::class.java -> SettingsViewModel(
                store = app.settingsStore,
                changes = app.settingsChanges,
                passwordHash = app.adminPasswordStored,
                setPassword = { app.setAdminPassword(it) },
                addresses = { app.deviceInfo.addresses() },
            )
            KeysViewModel::class.java -> KeysViewModel(app.adminState.keys, ready = { app.awaitAdminReady() })
            else -> error("Unknown ViewModel $modelClass")
        } as T
    }
}

private enum class Tab(val label: Int, val icon: Int) {
    Overview(R.string.tab_overview, android.R.drawable.ic_menu_info_details),
    Models(R.string.tab_models, android.R.drawable.ic_menu_agenda),
    Settings(R.string.tab_settings, android.R.drawable.ic_menu_preferences),
    Diagnosis(R.string.tab_diagnosis, android.R.drawable.ic_menu_manage),
}

/** Opens the keys screen; [createFirst] shows the create dialog straight away. */
private data class KeysEntry(val createFirst: Boolean)

@Composable
private fun PocketNodeUi(factory: ViewModelProvider.Factory, openServerMode: () -> Unit) {
    var tab by remember { mutableStateOf(Tab.Overview) }
    // The keys screen is a sub-screen of Overview and Settings, not a tab; null = closed.
    var keysEntry by remember { mutableStateOf<KeysEntry?>(null) }
    val context = LocalContext.current
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    LaunchedEffect(Unit) {
        val wanted = buildList {
            // From Android 13 the notification of the service needs a permission.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
            // From Android 17 without this permission there is no access from the local network.
            if (LocalNetworkAccess.isEnforced) add(LocalNetworkAccess.PERMISSION)
        }.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) askPermissions.launch(wanted.toTypedArray())
    }
    Scaffold(
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach {
                    NavigationBarItem(
                        selected = tab == it,
                        onClick = {
                            tab = it
                            keysEntry = null
                        },
                        icon = { Icon(painterResource(it.icon), contentDescription = null) },
                        label = { Text(stringResource(it.label)) },
                    )
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding)
        val entry = keysEntry
        if (entry != null) {
            KeysScreen(viewModel(factory = factory), modifier, entry.createFirst) { keysEntry = null }
            return@Scaffold
        }
        when (tab) {
            Tab.Overview -> OverviewScreen(
                viewModel(factory = factory), modifier, openServerMode,
                onOpenKeys = { createFirst -> keysEntry = KeysEntry(createFirst) },
            )
            Tab.Models -> ModelsScreen(viewModel(factory = factory), modifier)
            Tab.Settings -> SettingsScreen(viewModel(factory = factory), modifier, onOpenKeys = { keysEntry = KeysEntry(false) })
            Tab.Diagnosis -> DiagnosisScreen(viewModel(factory = factory), modifier)
        }
    }
}
