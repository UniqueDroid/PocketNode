package com.pocketnode.server.hardware

/** Battery temperature (deg C) at which new requests are rejected. */
const val BATTERY_REJECT_C = 45.0

/** Battery temperature (deg C) at which running requests are aborted. */
const val BATTERY_ABORT_C = 50.0

/** Once rejecting, the battery must cool to this temperature (deg C) before requests are admitted again. */
const val BATTERY_READMIT_C = 42.0

private const val PLAUSIBLE_MIN_C = -20.0
private const val PLAUSIBLE_MAX_C = 90.0

/** One heat sample: system thermal level plus battery temperature, if known. */
data class HeatReading(val level: ThermalLevel, val batteryC: Double?)

/** Plausible battery temperature or null (outside -20..90 deg C, NaN or infinite counts as unknown). */
fun plausibleBatteryC(value: Double?): Double? {
    if (value == null || !value.isFinite()) return null
    return value.takeIf { it in PLAUSIBLE_MIN_C..PLAUSIBLE_MAX_C }
}

/**
 * Decides how to react to heat. Abort at level EMERGENCY or battery [BATTERY_ABORT_C]; reject new requests
 * at level CRITICAL or battery [BATTERY_REJECT_C]. After rejecting, requests are admitted again only when the
 * level is below CRITICAL and the battery is unknown or at most [BATTERY_READMIT_C] (anti-flapping).
 * Thread-safe.
 */
class HeatGuard {
    private var rejectingState = false
    private val lock = Any()

    val rejecting: Boolean
        get() = synchronized(lock) { rejectingState }

    fun evaluate(reading: HeatReading): ThermalAction = synchronized(lock) {
        val level = reading.level
        val battery = reading.batteryC
        if (level >= ThermalLevel.EMERGENCY || (battery != null && battery >= BATTERY_ABORT_C)) {
            rejectingState = true
            return ThermalAction.ABORT_RUNNING
        }
        if (!rejectingState) {
            if (level >= ThermalLevel.CRITICAL || (battery != null && battery >= BATTERY_REJECT_C)) {
                rejectingState = true
                ThermalAction.REJECT_NEW
            } else {
                ThermalAction.ADMIT
            }
        } else if (level < ThermalLevel.CRITICAL && (battery == null || battery <= BATTERY_READMIT_C)) {
            rejectingState = false
            ThermalAction.ADMIT
        } else {
            ThermalAction.REJECT_NEW
        }
    }
}
