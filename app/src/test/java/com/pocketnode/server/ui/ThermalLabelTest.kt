package com.pocketnode.server.ui

import com.pocketnode.server.R
import com.pocketnode.server.hardware.ThermalLevel
import kotlin.test.Test
import kotlin.test.assertEquals

class ThermalLabelTest {
    @Test
    fun `every thermal level has its own translated label`() {
        val labels = ThermalLevel.entries.map { thermalLabel(it) }
        assertEquals(ThermalLevel.entries.size, labels.toSet().size)
        assertEquals(R.string.thermal_none, thermalLabel(ThermalLevel.NONE))
    }
}
