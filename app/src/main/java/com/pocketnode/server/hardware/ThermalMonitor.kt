package com.pocketnode.server.hardware

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Device thermal level (PowerManager) and battery temperature (ACTION_BATTERY_CHANGED), combined in [heat].
 * The same battery broadcast also feeds [charge].
 * Lives as long as the app; the receiver and the listener are registered once and never removed.
 */
class ThermalMonitor(context: Context) {
    private val appContext = context.applicationContext
    private val power = appContext.getSystemService(PowerManager::class.java)
    private val lock = Any()

    private val mutableLevel = MutableStateFlow(ThermalLevel.fromAndroid(power.currentThermalStatus))
    val level: StateFlow<ThermalLevel> = mutableLevel.asStateFlow()

    private val mutableBattery = MutableStateFlow<Double?>(null)

    /** Battery temperature in deg C, `null` when unknown or implausible. */
    val battery: StateFlow<Double?> = mutableBattery.asStateFlow()

    private val mutableHeat = MutableStateFlow(HeatReading(mutableLevel.value, null))

    /** Thermal level and battery temperature together. */
    val heat: StateFlow<HeatReading> = mutableHeat.asStateFlow()

    private val batteryManager = appContext.getSystemService(BatteryManager::class.java)
    private val mutableCharge = MutableStateFlow(ChargeState(charging = false, levelPercent = null, limited = null))

    /** Charging situation: plugged in, level, and whether the system limits charging. */
    val charge: StateFlow<ChargeState> = mutableCharge.asStateFlow()

    init {
        power.addThermalStatusListener(appContext.mainExecutor) { status ->
            synchronized(lock) {
                mutableLevel.value = ThermalLevel.fromAndroid(status)
                mutableHeat.value = HeatReading(mutableLevel.value, mutableBattery.value)
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onBattery(intent)
        }
        // ACTION_BATTERY_CHANGED is sticky: registering returns the current value as the initial reading.
        ContextCompat.registerReceiver(
            appContext, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )?.let(::onBattery)
    }

    private fun onBattery(intent: Intent) {
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        // Every raw value goes through plausibleBatteryC: a bogus sensor reading must not abort requests.
        val celsius = plausibleBatteryC(if (tenths == Int.MIN_VALUE) null else tenths / 10.0)
        synchronized(lock) {
            mutableBattery.value = celsius
            mutableHeat.value = HeatReading(mutableLevel.value, celsius)
        }
        mutableCharge.value = chargeStateOf(
            status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1),
            level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
            scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
            policy = chargingPolicy(),
        )
    }

    /** Raw charging policy (API 34+); `null` when unavailable or not readable without special permissions. */
    private fun chargingPolicy(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return try {
            batteryManager.getIntProperty(BATTERY_PROPERTY_CHARGING_POLICY)
        } catch (_: Exception) {
            // SecurityException or anything vendor-specific: treat the limit as unknown.
            null
        }
    }
}
