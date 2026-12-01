package com.pocketnode.server.hardware

import com.pocketnode.server.hardware.ThermalAction.ABORT_RUNNING
import com.pocketnode.server.hardware.ThermalAction.ADMIT
import com.pocketnode.server.hardware.ThermalAction.REJECT_NEW
import com.pocketnode.server.hardware.ThermalLevel.CRITICAL
import com.pocketnode.server.hardware.ThermalLevel.EMERGENCY
import com.pocketnode.server.hardware.ThermalLevel.NONE
import com.pocketnode.server.hardware.ThermalLevel.SEVERE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeatGuardTest {
    private fun HeatGuard.at(level: ThermalLevel, batteryC: Double?) = evaluate(HeatReading(level, batteryC))

    @Test
    fun `severe alone is admitted now`() {
        assertEquals(ADMIT, HeatGuard().at(SEVERE, 30.0))
    }

    @Test
    fun `critical rejects`() {
        val guard = HeatGuard()
        assertEquals(REJECT_NEW, guard.at(CRITICAL, null))
        assertTrue(guard.rejecting)
    }

    @Test
    fun `emergency aborts`() {
        val guard = HeatGuard()
        assertEquals(ABORT_RUNNING, guard.at(EMERGENCY, null))
        assertTrue(guard.rejecting)
    }

    @Test
    fun `battery 45 rejects`() {
        assertEquals(REJECT_NEW, HeatGuard().at(NONE, 45.0))
    }

    @Test
    fun `battery 44 point 9 admits`() {
        assertEquals(ADMIT, HeatGuard().at(NONE, 44.9))
    }

    @Test
    fun `battery 50 aborts`() {
        val guard = HeatGuard()
        assertEquals(ABORT_RUNNING, guard.at(NONE, 50.0))
        assertTrue(guard.rejecting)
    }

    @Test
    fun `hysteresis keeps rejecting until 42`() {
        val guard = HeatGuard()
        assertEquals(REJECT_NEW, guard.at(NONE, 45.0))
        assertEquals(REJECT_NEW, guard.at(NONE, 43.0))
        assertEquals(ADMIT, guard.at(NONE, 42.0))
        assertFalse(guard.rejecting)
        assertEquals(ADMIT, guard.at(NONE, 44.0))
        assertEquals(REJECT_NEW, guard.at(NONE, 45.0))
    }

    @Test
    fun `level drop alone readmits when battery is cool`() {
        val guard = HeatGuard()
        assertEquals(REJECT_NEW, guard.at(CRITICAL, 30.0))
        assertEquals(ADMIT, guard.at(SEVERE, 30.0))
    }

    @Test
    fun `unknown battery counts only the level`() {
        val guard = HeatGuard()
        assertEquals(ADMIT, guard.at(NONE, null))
        assertEquals(REJECT_NEW, guard.at(NONE, 46.0))
        assertEquals(ADMIT, guard.at(NONE, null))
    }

    @Test
    fun `implausible battery values are ignored`() {
        assertNull(plausibleBatteryC(-273.0))
        assertNull(plausibleBatteryC(Int.MIN_VALUE / 10.0))
        assertNull(plausibleBatteryC(150.0))
        assertNull(plausibleBatteryC(null))
        assertNull(plausibleBatteryC(Double.NaN))
        assertNull(plausibleBatteryC(Double.POSITIVE_INFINITY))
        assertEquals(31.5, plausibleBatteryC(31.5))
    }
}
