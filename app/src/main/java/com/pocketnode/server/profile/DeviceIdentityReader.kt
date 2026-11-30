package com.pocketnode.server.profile

import android.os.Build

/** Liest die Gerätekennung aus android.os.Build. */
object DeviceIdentityReader {
    fun current(): DeviceIdentity = DeviceIdentity(
        manufacturer = clean(Build.MANUFACTURER),
        model = clean(Build.MODEL),
        device = clean(Build.DEVICE),
        socManufacturer = clean(Build.SOC_MANUFACTURER),
        socModel = clean(Build.SOC_MODEL),
    )

    /** Leere Werte und "unknown" (so meldet Build fehlende Angaben) werden zu "". */
    private fun clean(value: String?): String {
        val v = value?.trim().orEmpty()
        return if (v.equals("unknown", ignoreCase = true)) "" else v
    }
}
