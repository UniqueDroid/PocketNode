package com.pocketnode.server.ui

import androidx.annotation.StringRes
import com.pocketnode.server.R
import com.pocketnode.server.hardware.ThermalLevel

/** Übersetzter Name einer Thermik-Stufe, für Übersicht und Diagnose. */
@StringRes
fun thermalLabel(level: ThermalLevel): Int = when (level) {
    ThermalLevel.NONE -> R.string.thermal_none
    ThermalLevel.LIGHT -> R.string.thermal_light
    ThermalLevel.MODERATE -> R.string.thermal_moderate
    ThermalLevel.SEVERE -> R.string.thermal_severe
    ThermalLevel.CRITICAL -> R.string.thermal_critical
    ThermalLevel.EMERGENCY -> R.string.thermal_emergency
    ThermalLevel.SHUTDOWN -> R.string.thermal_shutdown
}
