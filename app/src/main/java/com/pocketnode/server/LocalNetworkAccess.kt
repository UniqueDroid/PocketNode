package com.pocketnode.server

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Berechtigung für das lokale Netz. Ab Android 17 blockiert das System für Apps mit targetSdk 37
 * ohne diese Berechtigung jeden Verkehr mit Geräten im lokalen Netz, auch eingehende Verbindungen.
 * Clients aus einem gerouteten Netz (anderes Subnetz, VPN) sind davon nicht betroffen.
 */
object LocalNetworkAccess {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    /** Android 17 (API 37). */
    private const val FIRST_ENFORCING_SDK = 37

    val isEnforced: Boolean get() = Build.VERSION.SDK_INT >= FIRST_ENFORCING_SDK

    fun isGranted(context: Context): Boolean =
        !isEnforced || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
}
