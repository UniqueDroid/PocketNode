package com.pocketnode.server.settings

/**
 * The one way settings are changed, by the app's settings screen and by the web admin alike.
 * A change to port, accelerator, auto switch, CORS or idle unload restarts a running server; everything
 * else is read per request (auth switch, conversation reuse, internet access) or needs no server at all.
 */
class SettingsChanges(
    private val store: SettingsStore,
    private val isRunning: () -> Boolean,
    /** Restarts the server without waiting for it (the server is read and started again in the background). */
    private val restart: () -> Unit,
) {
    /**
     * Saves [transform] and returns whether the running server needs a restart for it. With [restartNow] the
     * restart is triggered here; without, the caller does it (the web admin answers the request first).
     * Throws [IllegalArgumentException] for invalid values (see [SettingsStore.update]); nothing is saved then.
     */
    suspend fun apply(transform: (Settings) -> Settings, restartNow: Boolean = true): Boolean {
        var before: Settings? = null
        var after: Settings? = null
        store.update { current ->
            before = current
            transform(current).also { after = it }
        }
        val needed = needsRestart(before, after) && isRunning()
        if (needed && restartNow) restart()
        return needed
    }

    private fun needsRestart(before: Settings?, after: Settings?): Boolean {
        if (before == null || after == null) return false
        return before.port != after.port ||
            before.accelerator != after.accelerator ||
            before.autoSwitch != after.autoSwitch ||
            before.corsEnabled != after.corsEnabled ||
            before.idleUnloadMinutes != after.idleUnloadMinutes
    }
}
