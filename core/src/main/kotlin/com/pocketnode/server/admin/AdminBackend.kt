package com.pocketnode.server.admin

/**
 * What the web admin needs from the app: settings, server control, models, measurements and the event log.
 * The app implements it on the objects its own screens use, so both show the same state.
 * Engine failures are thrown as `EngineException` and reach the browser in the API error shape.
 */
interface AdminBackend {
    /** The encoded admin password (see [PasswordHasher]); null when none is set and the web admin is off. */
    fun passwordHash(): String?

    fun status(): AdminStatus

    fun models(): List<AdminModel>

    /** [force]: load even if the memory check says the model does not fit ("load anyway"). */
    suspend fun load(modelId: String, force: Boolean = false)

    suspend fun unload()

    fun settings(): AdminSettings

    /**
     * Stores the change. Does not restart; the routes call [restartInBackground] after answering when needed.
     * Throws [IllegalArgumentException] for invalid values and [PortInUseException] for a new port that another
     * program holds while the server runs; nothing is saved then.
     */
    suspend fun updateSettings(patch: AdminSettingsPatch): SettingsChange

    /** Restarts a running server without blocking the caller (never stops it for good). */
    fun restartInBackground()

    /** Starts a measurement of [modelId] (null: the selected model); false when none could be started. */
    fun startOptimization(modelId: String?): Boolean

    fun cancelOptimization()

    fun optimization(): AdminOptimization

    /** Event log entries with a sequence number above [afterSeq], oldest first. */
    fun log(afterSeq: Long): List<AdminLogEntry>
}

/** The web admin's dependencies. [state] is created once per process, so sessions survive a server restart. */
class AdminDeps(val state: AdminState, val backend: AdminBackend)

/** The requested port is taken by another program; nothing was saved. */
class PortInUseException(val port: Int) : Exception("Port $port is in use")
