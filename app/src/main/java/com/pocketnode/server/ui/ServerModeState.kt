package com.pocketnode.server.ui

import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.service.ServerStatus
import kotlin.random.Random

/** What the server mode screen shows. The UI turns it into text. */
data class ServerModeLines(
    val address: String?,
    val model: String?,
    val accelerator: String?,
    val queue: Int,
    val thermal: ThermalLevel,
    val batteryC: Double?,
    val lastTokensPerSecond: Double?,
    val running: Boolean,
)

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
        running = running != null,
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
 * Opens server mode automatically at most once per server run. The flag lives in memory only and is reset
 * when the server is seen stopped, so leaving server mode does not reopen it immediately.
 */
class ServerModeAutoOpen {
    private var opened = false

    /** Call with the current state while the main screen is visible; true means: open server mode now. */
    @Synchronized
    fun shouldOpen(serverRunning: Boolean, settingOn: Boolean): Boolean {
        if (!serverRunning) {
            opened = false
            return false
        }
        if (!settingOn || opened) return false
        opened = true
        return true
    }
}
