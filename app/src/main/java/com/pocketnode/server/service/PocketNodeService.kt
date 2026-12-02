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
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps the server alive in the foreground. If the system restarts the service (`intent == null`),
 * the [ServerController] reads the saved settings.
 */
class PocketNodeService : LifecycleService() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var statusJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val controller = container.controller
        if (intent?.action == ACTION_STOP) {
            lifecycleScope.launch {
                container.settingsStore.update { it.copy(serverWanted = false) }
                controller.stop()
                ServiceCompat.stopForeground(this@PocketNodeService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        createChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(getString(R.string.notification_starting)),
            // The specialUse type exists only from Android 14.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        acquireLocks()
        if (statusJob == null) {
            statusJob = lifecycleScope.launch {
                val texts = texts()
                controller.status
                    .map { status ->
                        // Addresses come from NetworkInterface: not on the main thread.
                        val address = withContext(Dispatchers.IO) { container.deviceInfo.primaryAddress() }
                        notificationText(status, address, texts)
                    }
                    .distinctUntilChanged()
                    .collect { text ->
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
                    }
            }
        }
        if (!LocalNetworkAccess.isGranted(this)) {
            container.eventLog.log(
                com.pocketnode.server.api.ServerLog.Level.WARN,
                "Permission 'Local network' missing: devices on the same network cannot reach the server",
                null,
            )
        }
        lifecycleScope.launch { controller.start() }
        return START_STICKY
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

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, PocketNodeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_stat_pocketnode)
            .setColor(getColor(R.color.pocketnode_green_dark))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.action_stop), stop)
            .build()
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
