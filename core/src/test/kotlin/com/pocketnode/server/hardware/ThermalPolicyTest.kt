package com.pocketnode.server.hardware

import kotlin.test.Test
import kotlin.test.assertEquals

class ThermalPolicyTest {
    @Test
    fun `android status values map to levels`() {
        assertEquals(ThermalLevel.NONE, ThermalLevel.fromAndroid(0))
        assertEquals(ThermalLevel.SEVERE, ThermalLevel.fromAndroid(3))
        assertEquals(ThermalLevel.SHUTDOWN, ThermalLevel.fromAndroid(6))
        assertEquals(ThermalLevel.NONE, ThermalLevel.fromAndroid(-1))
        assertEquals(ThermalLevel.SHUTDOWN, ThermalLevel.fromAndroid(99))
    }
}
