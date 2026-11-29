package com.pocketnode.server.hardware

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.edit
import androidx.core.net.toUri

/** Ausnahme vom Energiesparen. Ohne sie kann Android den Server im Hintergrund drosseln. */
object BatteryExemption {
    fun isExempt(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    // Für eine Server-App ohne Play-Store-Vertrieb ist die direkte Anfrage der vorgesehene Weg.
    @SuppressLint("BatteryLife")
    fun requestIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Beim ersten Server-Start einmal nachfragen. Danach nur noch über die Karte in der Übersicht. */
    fun askOnce(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (isExempt(context) || prefs.getBoolean(KEY_ASKED, false)) return
        prefs.edit { putBoolean(KEY_ASKED, true) }
        context.startActivity(requestIntent(context))
    }

    private const val PREFS = "battery_exemption"
    private const val KEY_ASKED = "asked"
}
