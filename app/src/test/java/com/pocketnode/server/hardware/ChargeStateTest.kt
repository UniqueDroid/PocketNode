package com.pocketnode.server.hardware

import android.os.BatteryManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChargeStateTest {
    @Test
    fun `hint shows when charging at ninety percent or more`() {
        assertTrue(chargeHintVisible(ChargeState(true, 90, null), dismissed = false))
        assertTrue(chargeHintVisible(ChargeState(true, 100, false), dismissed = false))
        assertFalse(chargeHintVisible(ChargeState(true, 89, null), dismissed = false))
        assertFalse(chargeHintVisible(ChargeState(false, 100, null), dismissed = false))
    }

    @Test
    fun `hint stays hidden after dismiss`() {
        assertFalse(chargeHintVisible(ChargeState(true, 100, null), dismissed = true))
    }

    @Test
    fun `hint hidden when the system reports a limit`() {
        assertFalse(chargeHintVisible(ChargeState(true, 100, true), dismissed = false))
    }

    @Test
    fun `unknown level hides the hint`() {
        assertFalse(chargeHintVisible(ChargeState(true, null, null), dismissed = false))
    }

    @Test
    fun `charging covers charging and full only`() {
        val full = chargeStateOf(BatteryManager.BATTERY_STATUS_FULL, 100, 100, null)
        val charging = chargeStateOf(BatteryManager.BATTERY_STATUS_CHARGING, 50, 100, null)
        val discharging = chargeStateOf(BatteryManager.BATTERY_STATUS_DISCHARGING, 50, 100, null)
        assertTrue(full.charging)
        assertTrue(charging.charging)
        assertFalse(discharging.charging)
        assertFalse(chargeStateOf(-1, 50, 100, null).charging)
    }

    @Test
    fun `level is a rounded down percentage and null when unreadable`() {
        assertEquals(89, chargeStateOf(BatteryManager.BATTERY_STATUS_CHARGING, 179, 200, null).levelPercent)
        assertEquals(50, chargeStateOf(BatteryManager.BATTERY_STATUS_CHARGING, 50, 100, null).levelPercent)
        assertNull(chargeStateOf(BatteryManager.BATTERY_STATUS_CHARGING, -1, 100, null).levelPercent)
        assertNull(chargeStateOf(BatteryManager.BATTERY_STATUS_CHARGING, 50, -1, null).levelPercent)
        assertNull(chargeStateOf(BatteryManager.BATTERY_STATUS_CHARGING, 50, 0, null).levelPercent)
    }

    @Test
    fun `only the default and longlife policies decide limited`() {
        fun limited(policy: Int?) = chargeStateOf(BatteryManager.BATTERY_STATUS_CHARGING, 95, 100, policy).limited
        assertEquals(true, limited(CHARGING_POLICY_ADAPTIVE_LONGLIFE))
        assertEquals(false, limited(CHARGING_POLICY_DEFAULT))
        assertNull(limited(3))
        assertNull(limited(2))
        assertNull(limited(Int.MIN_VALUE))
        assertNull(limited(0))
        assertNull(limited(null))
    }
}
