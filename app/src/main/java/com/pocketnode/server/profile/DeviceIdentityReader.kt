package com.pocketnode.server.profile

import android.os.Build

/** Reads the device identity from android.os.Build. */
object DeviceIdentityReader {
    fun current(): DeviceIdentity = DeviceIdentity(
        manufacturer = clean(Build.MANUFACTURER),
        model = clean(Build.MODEL),
        device = clean(Build.DEVICE),
        socManufacturer = clean(Build.SOC_MANUFACTURER),
        socModel = clean(Build.SOC_MODEL),
    )

    /** Empty values and "unknown" (how Build reports missing data) become "". */
    private fun clean(value: String?): String {
        val v = value?.trim().orEmpty()
        return if (v.equals("unknown", ignoreCase = true)) "" else v
    }
}
