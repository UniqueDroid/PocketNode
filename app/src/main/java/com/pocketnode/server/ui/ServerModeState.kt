package com.pocketnode.server.ui

import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.service.FailureCause
import com.pocketnode.server.service.ServerStatus
import kotlin.random.Random

/** Which state line the server mode screen shows. */
enum class ServerModeKind { RUNNING, STARTING, BLOCKED, FAILED, STOPPED }

/** What the server mode screen shows. The UI turns it into text. */
data class ServerModeLines(
    val address: String?,
    val model: String?,
    val accelerator: String?,
    val queue: Int,
    val thermal: ThermalLevel,
    val batteryC: Double?,
    val lastTokensPerSecond: Double?,
    val kind: ServerModeKind,
    /** Why the start failed; only set for [ServerModeKind.FAILED]. */
    val failureReason: FailureCause? = null,
) {
    val running: Boolean get() = kind == ServerModeKind.RUNNING
}

/**
 * Reads model, accelerator, queue and speed from the engine state exactly like the overview does.
 * [address] is only shown while the server runs.
 */
fun serverModeLines(status: ServerStatus, address: String?, heat: HeatReading): ServerModeLines {
    val running = status as? ServerStatus.Running
    val engine = running?.engine
    val loaded = engine?.loaded
    return ServerModeLines(
        address = if (running == null) null else address,
        model = loaded?.id,
        accelerator = loaded?.accelerator?.name,
        queue = engine?.waiting ?: 0,
        thermal = heat.level,
        batteryC = heat.batteryC,
        lastTokensPerSecond = engine?.lastTokensPerSecond,
        kind = when (status) {
            is ServerStatus.Running -> ServerModeKind.RUNNING
            ServerStatus.Starting -> ServerModeKind.STARTING
            ServerStatus.BlockedByOptimization -> ServerModeKind.BLOCKED
            is ServerStatus.Failed -> ServerModeKind.FAILED
            ServerStatus.Stopped -> ServerModeKind.STOPPED
        },
        failureReason = (status as? ServerStatus.Failed)?.cause,
    )
}

/** Random position of the text block, fully on screen: (x, y) in px. A block larger than the screen sits at (0, 0). */
fun nextPosition(screenW: Int, screenH: Int, blockW: Int, blockH: Int, random: Random): Pair<Int, Int> {
    val maxX = (screenW - blockW).coerceAtLeast(0)
    val maxY = (screenH - blockH).coerceAtLeast(0)
    return random.nextInt(maxX + 1) to random.nextInt(maxY + 1)
}

/** Double-tap to exit: the first tap only shows the hint, a second tap within [WINDOW_MS] exits. */
class ExitGesture(private val nowMs: () -> Long) {
    private var firstTap: Long? = null

    /** Returns true when this tap completes the exit gesture. */
    fun tap(): Boolean {
        val now = nowMs()
        val first = firstTap
        if (first != null && now - first <= WINDOW_MS) {
            firstTap = null
            return true
        }
        firstTap = now
        return false
    }

    companion object {
        const val WINDOW_MS = 5_000L
    }
}

/**
 * Opens server mode automatically at most once per server run. The flag lives in memory only. Only a real stop
 * ([ServerStatus.Stopped] or [ServerStatus.Failed]) starts a new run: a restart passes through Starting and does
 * not reopen, and leaving server mode does not reopen it either.
 */
class ServerModeAutoOpen {
    private var opened = false

    /**
     * Call with the current state while the main screen is visible; true means: open server mode now.
     * [batteryExempt]: without the battery-optimization exemption nothing opens, so the exemption dialog and the
     * overview card stay visible; the check is repeated on later calls. It is a lambda because the query is a
     * binder call: it only runs while the server is running, the setting is on and this run is not yet opened.
     */
    @Synchronized
    fun shouldOpen(status: ServerStatus, settingOn: Boolean, batteryExempt: () -> Boolean): Boolean {
        when (status) {
            ServerStatus.Stopped, is ServerStatus.Failed -> opened = false
            ServerStatus.Starting, ServerStatus.BlockedByOptimization -> Unit
            is ServerStatus.Running -> {
                if (!settingOn) {
                    // Turning the setting on later must not open the current run; it waits for the next real start.
                    opened = true
                    return false
                }
                if (opened || !batteryExempt()) return false
                opened = true
                return true
            }
        }
        return false
    }
}
