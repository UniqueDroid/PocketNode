package com.pocketnode.server.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.container
import com.pocketnode.server.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Only if the user wants autostart and the server was running before the restart. */
fun shouldStartOnBoot(settings: Settings): Boolean = settings.autostart && settings.serverWanted

/**
 * Starts the server after booting. Deliberately BOOT_COMPLETED and not LOCKED_BOOT_COMPLETED:
 * The DataStore lives in device-encrypted storage and is readable only after unlocking.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        val app = context.container
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (shouldStartOnBoot(app.settingsStore.current())) {
                    app.eventLog.log(ServerLog.Level.INFO, "Autostart after boot", null)
                    PocketNodeService.start(context.applicationContext)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
