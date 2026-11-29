package com.pocketnode.server.hardware

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Thermik-Stufe des Geräts (PowerManager) und Akkutemperatur. Lebt so lange wie die App. */
class ThermalMonitor(context: Context) {
    private val appContext = context.applicationContext
    private val power = appContext.getSystemService(PowerManager::class.java)
    private val mutableLevel = MutableStateFlow(ThermalLevel.fromAndroid(power.currentThermalStatus))
    val level: StateFlow<ThermalLevel> = mutableLevel.asStateFlow()

    init {
        power.addThermalStatusListener(appContext.mainExecutor) { status ->
            mutableLevel.value = ThermalLevel.fromAndroid(status)
        }
    }

    /** Akkutemperatur in °C aus dem letzten Akku-Broadcast, `null` wenn unbekannt. */
    fun batteryTemperatureC(): Double? {
        val intent: Intent? = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: return null
        return if (tenths == Int.MIN_VALUE) null else tenths / 10.0
    }
}
