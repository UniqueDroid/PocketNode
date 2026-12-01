package com.pocketnode.server.ui

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineState
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.service.ServerStatus
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerModeStateTest {
    @Test
    fun `lines show address model queue and heat`() {
        val engine = EngineState(loaded = LoadedModel("gemma", Accelerator.GPU, 4096), waiting = 2, lastTokensPerSecond = 12.3)
        val lines = serverModeLines(ServerStatus.Running(8080, engine), "http://192.168.1.5:8080", HeatReading(ThermalLevel.MODERATE, 38.5))
        assertEquals(
            ServerModeLines("http://192.168.1.5:8080", "gemma", "GPU", 2, ThermalLevel.MODERATE, 38.5, 12.3, true),
            lines,
        )
    }

    @Test
    fun `stopped server is shown as stopped`() {
        val lines = serverModeLines(ServerStatus.Stopped, "http://192.168.1.5:8080", HeatReading(ThermalLevel.NONE, null))
        assertFalse(lines.running)
        assertNull(lines.address)
        assertNull(lines.model)
        assertNull(lines.accelerator)
        assertEquals(0, lines.queue)
    }

    @Test
    fun `position always keeps the block on screen`() {
        val random = Random(42)
        repeat(1000) {
            val (x, y) = nextPosition(1080, 2400, 400, 200, random)
            assertTrue(x in 0..680, "x=$x")
            assertTrue(y in 0..2200, "y=$y")
        }
        assertEquals(0 to 0, nextPosition(300, 300, 400, 500, random))
    }

    @Test
    fun `second tap within five seconds exits`() {
        var now = 1_000L
        val gesture = ExitGesture { now }
        assertFalse(gesture.tap())
        now += 4_999
        assertTrue(gesture.tap())

        val late = ExitGesture { now }
        assertFalse(late.tap())
        now += 5_001
        assertFalse(late.tap())
    }
}

class ServerModeAutoOpenTest {
    @Test
    fun `opens once per run and again after a stop`() {
        val auto = ServerModeAutoOpen()
        assertFalse(auto.shouldOpen(serverRunning = false, settingOn = true))
        assertTrue(auto.shouldOpen(serverRunning = true, settingOn = true))
        assertFalse(auto.shouldOpen(serverRunning = true, settingOn = true))
        assertFalse(auto.shouldOpen(serverRunning = false, settingOn = true))
        assertTrue(auto.shouldOpen(serverRunning = true, settingOn = true))
    }

    @Test
    fun `stays closed while the setting is off`() {
        val auto = ServerModeAutoOpen()
        assertFalse(auto.shouldOpen(serverRunning = true, settingOn = false))
        assertTrue(auto.shouldOpen(serverRunning = true, settingOn = true))
    }
}
