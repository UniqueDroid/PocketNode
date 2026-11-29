package com.pocketnode.server.hardware

/** Entspricht PowerManager.THERMAL_STATUS_* (0 bis 6). */
enum class ThermalLevel {
    NONE, LIGHT, MODERATE, SEVERE, CRITICAL, EMERGENCY, SHUTDOWN;

    companion object {
        /** Unbekannte negative Werte gelten als NONE, Werte über 6 als SHUTDOWN. */
        fun fromAndroid(status: Int): ThermalLevel = when {
            status < 0 -> NONE
            status >= entries.size -> SHUTDOWN
            else -> entries[status]
        }
    }
}

enum class ThermalAction { ADMIT, REJECT_NEW, ABORT_RUNNING }

/** So lange sollen Clients bei Überhitzung warten. */
const val THERMAL_RETRY_AFTER_SECONDS = 30

/** Spec Abschnitt 8: bis MODERATE normal, SEVERE keine neuen Anfragen, ab CRITICAL auch laufende abbrechen. */
fun thermalAction(level: ThermalLevel): ThermalAction = when {
    level >= ThermalLevel.CRITICAL -> ThermalAction.ABORT_RUNNING
    level >= ThermalLevel.SEVERE -> ThermalAction.REJECT_NEW
    else -> ThermalAction.ADMIT
}
