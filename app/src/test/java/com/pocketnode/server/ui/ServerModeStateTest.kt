package com.pocketnode.server.ui

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineState
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.service.FailureCause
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
            ServerModeLines("http://192.168.1.5:8080", "gemma", "GPU", 2, ThermalLevel.MODERATE, 38.5, 12.3, ServerModeKind.RUNNING),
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
    fun `each status maps to its own kind`() {
        val heat = HeatReading(ThermalLevel.NONE, null)
        fun kind(status: ServerStatus) = serverModeLines(status, "http://x", heat).kind
        assertEquals(ServerModeKind.RUNNING, kind(ServerStatus.Running(8080, EngineState())))
        assertEquals(ServerModeKind.STARTING, kind(ServerStatus.Starting))
        assertEquals(ServerModeKind.BLOCKED, kind(ServerStatus.BlockedByOptimization))
        assertEquals(ServerModeKind.FAILED, kind(ServerStatus.Failed(FailureCause.PortInUse(8080))))
        assertEquals(ServerModeKind.STOPPED, kind(ServerStatus.Stopped))
    }

    @Test
    fun `failure reason is carried only for a failed server`() {
        val heat = HeatReading(ThermalLevel.NONE, null)
        val failed = serverModeLines(ServerStatus.Failed(FailureCause.PortInUse(8080)), null, heat)
        assertEquals(FailureCause.PortInUse(8080), failed.failureReason)
        assertFalse(failed.running)
        assertNull(serverModeLines(ServerStatus.Stopped, null, heat).failureReason)
        assertNull(serverModeLines(ServerStatus.Starting, null, heat).failureReason)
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
    private val running = ServerStatus.Running(8080, EngineState())

    private var exemptChecks = 0

    private fun ServerModeAutoOpen.check(status: ServerStatus, settingOn: Boolean = true, exempt: Boolean = true) =
        shouldOpen(status, settingOn) { exemptChecks++; exempt }

    @Test
    fun `opens once per run and again after a real stop`() {
        val auto = ServerModeAutoOpen()
        assertFalse(auto.check(ServerStatus.Stopped))
        assertTrue(auto.check(running))
        assertFalse(auto.check(running))
        assertFalse(auto.check(ServerStatus.Stopped))
        assertTrue(auto.check(running))
    }

    @Test
    fun `a restart through starting does not reopen`() {
        val auto = ServerModeAutoOpen()
        assertTrue(auto.check(running))
        assertFalse(auto.check(ServerStatus.Starting))
        assertFalse(auto.check(running))
        assertFalse(auto.check(ServerStatus.BlockedByOptimization))
        assertFalse(auto.check(running))
    }

    @Test
    fun `a failed start counts as a stop`() {
        val auto = ServerModeAutoOpen()
        assertTrue(auto.check(running))
        assertFalse(auto.check(ServerStatus.Failed(FailureCause.PortInUse(8080))))
        assertTrue(auto.check(running))
    }

    @Test
    fun `setting turned on while running waits for the next real start`() {
        val auto = ServerModeAutoOpen()
        assertFalse(auto.check(running, settingOn = false))
        assertFalse(auto.check(running, settingOn = true))
        assertFalse(auto.check(ServerStatus.Stopped))
        assertTrue(auto.check(running, settingOn = true))
    }

    @Test
    fun `stays closed while the setting is off`() {
        val auto = ServerModeAutoOpen()
        assertFalse(auto.check(ServerStatus.Stopped, settingOn = false))
        assertFalse(auto.check(running, settingOn = false))
    }

    @Test
    fun `waits for the battery exemption and opens once afterwards`() {
        val auto = ServerModeAutoOpen()
        assertFalse(auto.check(running, exempt = false))
        assertFalse(auto.check(running, exempt = false))
        assertTrue(auto.check(running, exempt = true))
        assertFalse(auto.check(running, exempt = true))
    }

    @Test
    fun `exempt becomes true while running opens once`() {
        val auto = ServerModeAutoOpen()
        assertFalse(auto.check(running, exempt = false))
        assertTrue(auto.check(running, exempt = true))
        assertFalse(auto.check(running, exempt = true))
    }

    @Test
    fun `the exemption is only queried while running with the setting on and not yet opened`() {
        val auto = ServerModeAutoOpen()
        auto.check(ServerStatus.Stopped)
        auto.check(ServerStatus.Starting)
        auto.check(ServerStatus.BlockedByOptimization)
        auto.check(running, settingOn = false)
        assertEquals(0, exemptChecks)
        auto.check(ServerStatus.Stopped)
        assertTrue(auto.check(running))
        assertEquals(1, exemptChecks)
        auto.check(running)
        auto.check(running)
        assertEquals(1, exemptChecks)
    }
}
