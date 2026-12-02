package com.pocketnode.server.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.pocketnode.server.LocalNetworkAccess
import com.pocketnode.server.R
import com.pocketnode.server.container
import com.pocketnode.server.ui.MainActivity
import com.pocketnode.server.ui.causeText
import com.pocketnode.server.ui.format
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Keeps the server alive in the foreground. If the system restarts the service (`intent == null`),
 * the [ServerController] reads the saved settings.
 */
class PocketNodeService : LifecycleService() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var statusJob: Job? = null
    private val commandLock = Mutex()

    /** true while the service is foreground-promoted; cleared when a stop detaches it. Main thread only. */
    private var foregroundPromoted = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val controller = container.controller
        if (intent?.action == ACTION_STOP) {
            lifecycleScope.launch {
                // Commands run one after another, so a quick stop/start pair cannot interleave.
                commandLock.withLock {
                    val job = statusJob
                    statusJob = null
                    runStopSequence(
                        statusJob = job,
                        markNotWanted = { container.settingsStore.update { it.copy(serverWanted = false) } },
                        stopController = { controller.stop() },
                        // DETACH keeps the final notification; REMOVE would delete it.
                        detachForeground = {
                            foregroundPromoted = false
                            ServiceCompat.stopForeground(this@PocketNodeService, ServiceCompat.STOP_FOREGROUND_DETACH)
                        },
                        postFinal = { post(getString(R.string.notification_stopped), listOf(NotificationAction.START), ongoing = false) },
                    )
                    // Only stops when no newer start command arrived meanwhile.
                    stopSelf(startId)
                }
            }
            return START_NOT_STICKY
        }
        createChannel()
        promoteToForeground(getString(R.string.notification_starting), listOf(NotificationAction.STOP))
        acquireLocks()
        if (!LocalNetworkAccess.isGranted(this)) {
            container.eventLog.log(
                com.pocketnode.server.api.ServerLog.Level.WARN,
                "Permission 'Local network' missing: devices on the same network cannot reach the server",
                null,
            )
        }
        val explicitStart = intent?.action == ACTION_START
        lifecycleScope.launch {
            commandLock.withLock {
                statusJob = runStartSequence(
                    oldStatusJob = statusJob,
                    ensureForeground = {
                        // Only when a preceding stop detached the service; this command already promoted it otherwise.
                        if (!foregroundPromoted) {
                            try {
                                promoteToForeground(getString(R.string.notification_starting), listOf(NotificationAction.STOP))
                            } catch (e: Exception) {
                                // E.g. ForegroundServiceStartNotAllowedException while the app is in the background.
                                container.eventLog.log(
                                    com.pocketnode.server.api.ServerLog.Level.WARN,
                                    "Cannot return to the foreground after a stop: ${e.message}",
                                    null,
                                )
                                stopSelf(startId)
                                throw CancellationException("Foreground promotion refused", e)
                            }
                        }
                    },
                    // Same as the app's start; a system restart (null intent) keeps the saved setting.
                    markWanted = { if (explicitStart) container.settingsStore.update { it.copy(serverWanted = true) } },
                    startController = { controller.start() },
                    launchCollector = { launchStatusCollector(controller) },
                )
            }
        }
        return START_STICKY
    }

    private fun launchStatusCollector(controller: ServerController): Job = lifecycleScope.launch {
        val texts = texts()
        controller.status
            .map { status ->
                // Addresses come from NetworkInterface: not on the main thread.
                val address = withContext(Dispatchers.IO) { container.deviceInfo.primaryAddress() }
                notificationText(status, address, texts) to notificationActions(status)
            }
            .distinctUntilChanged()
            .collect { (text, actions) -> post(text, actions, ongoing = true) }
    }

    private fun promoteToForeground(text: String, actions: List<NotificationAction>) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(text, actions, ongoing = true),
            // The specialUse type exists only from Android 14.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        foregroundPromoted = true
    }

    /** Without the notification permission the system drops the notification; a failure must never crash the service. */
    private fun post(text: String, actions: List<NotificationAction>, ongoing: Boolean) {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text, actions, ongoing))
        } catch (e: Exception) {
            container.eventLog.log(com.pocketnode.server.api.ServerLog.Level.WARN, "Cannot post notification: ${e.message}", null)
        }
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }

    private fun texts() = NotificationTexts(
        stopped = getString(R.string.notification_stopped),
        starting = getString(R.string.notification_starting),
        running = { address, model, accelerator -> getString(R.string.notification_running, address, model, accelerator) },
        noModel = getString(R.string.notification_no_model),
        loading = { model -> getString(R.string.notification_loading, model) },
        failed = { cause -> getString(R.string.notification_failed, causeText(cause).format { id, args -> getString(id, *args) }) },
        blockedByOptimization = getString(R.string.notification_blocked_by_optimization),
    )

    private fun acquireLocks() {
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketNode:Wake")
                // Without a time limit: the server should run until the user stops it. Released in onDestroy.
                .apply { setReferenceCounted(false); @Suppress("WakelockTimeout") acquire() }
        }
        if (wifiLock == null) {
            // HIGH_PERF is deprecated since Android 14 and has no effect. LOW_LATENCY only works while the
            // screen is on and the app is in the foreground; with the screen off, normal Wi-Fi
            // power saving applies again. For continuous operation with short response times: run the device with the screen on.
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "PocketNode:Wifi")
                .apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLocks() {
        wifiLock?.takeIf { it.isHeld }?.release()
        wifiLock = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, actions: List<NotificationAction>, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_stat_pocketnode)
            .setColor(getColor(R.color.pocketnode_green_dark))
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        actions.forEach { action ->
            when (action) {
            NotificationAction.STOP -> builder.addAction(
                0, getString(R.string.action_stop),
                PendingIntent.getService(
                    this, 1, Intent(this, PocketNodeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            NotificationAction.START -> builder.addAction(
                0, getString(R.string.action_start_short),
                PendingIntent.getForegroundService(
                    this, 2, Intent(this, PocketNodeService::class.java).setAction(ACTION_START), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            }
        }
        return builder.build()
    }

    companion object {
        const val ACTION_START = "com.pocketnode.server.START"
        const val ACTION_STOP = "com.pocketnode.server.STOP"
        private const val CHANNEL_ID = "pocketnode_server"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            context.startForegroundService(Intent(context, PocketNodeService::class.java).setAction(ACTION_START))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, PocketNodeService::class.java).setAction(ACTION_STOP))
        }
    }
}
