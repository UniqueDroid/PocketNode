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

/** Nur wenn der Nutzer Autostart will und der Server vor dem Neustart lief. */
fun shouldStartOnBoot(settings: Settings): Boolean = settings.autostart && settings.serverWanted

/**
 * Startet den Server nach dem Booten. Bewusst BOOT_COMPLETED und nicht LOCKED_BOOT_COMPLETED:
 * Der DataStore liegt im geräteverschlüsselten Speicher und ist erst nach dem Entsperren lesbar.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        val app = context.container
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (shouldStartOnBoot(app.settingsStore.current())) {
                    app.eventLog.log(ServerLog.Level.INFO, "Autostart nach dem Booten", null)
                    PocketNodeService.start(context.applicationContext)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
