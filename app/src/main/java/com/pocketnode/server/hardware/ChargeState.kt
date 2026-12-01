package com.pocketnode.server.hardware

import android.os.BatteryManager

/**
 * Charging situation of the phone.
 *
 * @property charging the phone is plugged in and charging (or full).
 * @property levelPercent battery level 0..100, `null` when unknown.
 * @property limited the system limits charging (e.g. "adaptive/limit to 80 %"); `null` when it cannot be read.
 */
data class ChargeState(val charging: Boolean, val levelPercent: Int?, val limited: Boolean?)

/**
 * Hidden `BatteryManager` constants (@hide/@SystemApi, not in the public SDK; reading the property needs the privileged
 * BATTERY_STATS permission, so normal apps get a `SecurityException` and `limited` stays `null`).
 */
const val BATTERY_PROPERTY_CHARGING_POLICY = 9
const val CHARGING_POLICY_DEFAULT = 1
const val CHARGING_POLICY_ADAPTIVE_LONGLIFE = 4

/** Level from which the charge-limit hint is worth showing. */
const val CHARGE_HINT_LEVEL_PERCENT = 90

/** The hint shows when charging at [CHARGE_HINT_LEVEL_PERCENT] or more, not dismissed and not known to be limited. */
fun chargeHintVisible(state: ChargeState, dismissed: Boolean): Boolean =
    !dismissed && state.charging && state.limited != true && (state.levelPercent ?: 0) >= CHARGE_HINT_LEVEL_PERCENT

/**
 * Builds a [ChargeState] from raw `ACTION_BATTERY_CHANGED` extras (-1 / absent extras are passed as -1).
 * [policy] is the raw `BATTERY_PROPERTY_CHARGING_POLICY` value, or `null` when it was not readable.
 */
fun chargeStateOf(status: Int, level: Int, scale: Int, policy: Int?): ChargeState = ChargeState(
    charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
    levelPercent = if (level < 0 || scale <= 0) null else (level * 100L / scale).toInt().coerceIn(0, 100),
    limited = when (policy) {
        CHARGING_POLICY_ADAPTIVE_LONGLIFE -> true
        CHARGING_POLICY_DEFAULT -> false
        // Adaptive AC/AONC, unknown values and "not supported" say nothing reliable about a limit.
        else -> null
    },
)
