package com.pocketnode.server.admin

import java.util.concurrent.CopyOnWriteArrayList

/** In-memory [AdminBackend] for route tests. [events] records the calls that change something, in order. */
class FakeAdminBackend(
    @Volatile var hash: String? = null,
    /** Shared with the test so it can interleave its own markers, e.g. when a response was sent. */
    val events: MutableList<String> = CopyOnWriteArrayList(),
) : AdminBackend {
    @Volatile var settings = AdminSettings(
        port = 8080,
        authDisabled = false,
        accelerator = "auto",
        autoSwitch = true,
        corsEnabled = false,
        autostart = false,
        idleUnloadMinutes = 0,
        conversationReuse = true,
        internetAccess = true,
        contextTokens = 16384,
    )
    @Volatile var optimizationStarts = true

    /** Ports [updateSettings] reports as taken by another program. */
    @Volatile var busyPorts: Set<Int> = emptySet()

    /** Called after every [passwordHash] read, e.g. to change the password while a sign-in verifies the old one. */
    @Volatile var onPasswordHashRead: (() -> Unit)? = null
    val logEntries = listOf(
        AdminLogEntry(1, 1_000, "info", "Server started", null),
        AdminLogEntry(2, 2_000, "warn", "Hot", "41 °C"),
        AdminLogEntry(3, 3_000, "error", "Load failed", null),
    )

    override fun passwordHash(): String? {
        val current = hash
        onPasswordHashRead?.invoke()
        return current
    }

    override fun status() = AdminStatus(
        running = true, port = settings.port, endpoints = listOf("http://192.168.1.5:${settings.port}/v1"),
        model = "m1", loading = null, loadProgress = null, accelerator = "cpu", profile = "measured",
        tokensPerSecond = 12.5, modelMemoryMb = 1200, freeMemoryMb = 3000, queue = 0, runningRequests = 0,
        batteryC = 31.0, thermal = "none", heat = "admit", reuseShare = null, requestsToday = 3, activeKeys = 1,
        authDisabled = settings.authDisabled, contextTokens = 4096,
    )

    override fun models() = listOf(AdminModel("m1", "M1", 1_000, "folder", loaded = true, profiled = true, vision = true))

    override suspend fun load(modelId: String, force: Boolean) {
        events += if (force) "load:$modelId:force" else "load:$modelId"
    }

    override suspend fun unload() {
        events += "unload"
    }

    override fun settings() = settings

    override suspend fun updateSettings(patch: AdminSettingsPatch): SettingsChange {
        events += "updateSettings"
        val old = settings
        patch.port?.takeIf { it != old.port && it in busyPorts }?.let { throw PortInUseException(it) }
        settings = old.copy(
            port = patch.port ?: old.port,
            authDisabled = patch.authDisabled ?: old.authDisabled,
            accelerator = patch.accelerator ?: old.accelerator,
            autoSwitch = patch.autoSwitch ?: old.autoSwitch,
            corsEnabled = patch.corsEnabled ?: old.corsEnabled,
            autostart = patch.autostart ?: old.autostart,
            idleUnloadMinutes = patch.idleUnloadMinutes ?: old.idleUnloadMinutes,
            conversationReuse = patch.conversationReuse ?: old.conversationReuse,
            internetAccess = patch.internetAccess ?: old.internetAccess,
            contextTokens = patch.contextTokens ?: old.contextTokens,
        )
        val new = settings
        val restart = new.port != old.port || new.accelerator != old.accelerator || new.autoSwitch != old.autoSwitch ||
            new.corsEnabled != old.corsEnabled || new.idleUnloadMinutes != old.idleUnloadMinutes
        return SettingsChange(restarting = restart, port = new.port)
    }

    override fun restartInBackground() {
        events += "restart"
    }

    override fun startOptimization(modelId: String?): Boolean {
        events += "optimize:${modelId ?: "selected"}"
        return optimizationStarts
    }

    override fun cancelOptimization() {
        events += "cancelOptimization"
    }

    override fun optimization() = AdminOptimization(running = false, modelId = null, progress = null, result = null)

    override fun log(afterSeq: Long) = logEntries.filter { it.seq > afterSeq }
}
