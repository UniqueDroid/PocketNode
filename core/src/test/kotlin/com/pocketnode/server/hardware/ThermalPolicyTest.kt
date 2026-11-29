package com.pocketnode.server.hardware

import kotlin.test.Test
import kotlin.test.assertEquals

class ThermalPolicyTest {
    @Test
    fun `levels up to moderate are admitted`() {
        for (level in listOf(ThermalLevel.NONE, ThermalLevel.LIGHT, ThermalLevel.MODERATE)) {
            assertEquals(ThermalAction.ADMIT, thermalAction(level), level.name)
        }
    }

    @Test
    fun `severe rejects new requests`() = assertEquals(ThermalAction.REJECT_NEW, thermalAction(ThermalLevel.SEVERE))

    @Test
    fun `critical and above abort running work`() {
        for (level in listOf(ThermalLevel.CRITICAL, ThermalLevel.EMERGENCY, ThermalLevel.SHUTDOWN)) {
            assertEquals(ThermalAction.ABORT_RUNNING, thermalAction(level), level.name)
        }
    }

    @Test
    fun `android status values map to levels`() {
        assertEquals(ThermalLevel.NONE, ThermalLevel.fromAndroid(0))
        assertEquals(ThermalLevel.SEVERE, ThermalLevel.fromAndroid(3))
        assertEquals(ThermalLevel.SHUTDOWN, ThermalLevel.fromAndroid(6))
        assertEquals(ThermalLevel.NONE, ThermalLevel.fromAndroid(-1))
        assertEquals(ThermalLevel.SHUTDOWN, ThermalLevel.fromAndroid(99))
    }
}
