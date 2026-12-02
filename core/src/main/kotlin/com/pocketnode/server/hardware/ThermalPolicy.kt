package com.pocketnode.server.hardware

/** Mirrors PowerManager.THERMAL_STATUS_* (0 to 6). */
enum class ThermalLevel {
    NONE, LIGHT, MODERATE, SEVERE, CRITICAL, EMERGENCY, SHUTDOWN;

    companion object {
        /** Unknown negative values count as NONE, values above 6 as SHUTDOWN. */
        fun fromAndroid(status: Int): ThermalLevel = when {
            status < 0 -> NONE
            status >= entries.size -> SHUTDOWN
            else -> entries[status]
        }
    }
}

enum class ThermalAction { ADMIT, REJECT_NEW, ABORT_RUNNING }

/** How long clients should wait when the device is overheated. */
const val THERMAL_RETRY_AFTER_SECONDS = 30
