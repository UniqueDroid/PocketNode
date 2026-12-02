package com.pocketnode.server

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Permission for the local network. From Android 17 the system blocks, for apps with targetSdk 37
 * without this permission, all traffic with devices on the local network, including incoming connections.
 * Clients from a routed network (other subnet, VPN) are not affected.
 */
object LocalNetworkAccess {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    /** Android 17 (API 37). */
    private const val FIRST_ENFORCING_SDK = 37

    val isEnforced: Boolean get() = Build.VERSION.SDK_INT >= FIRST_ENFORCING_SDK

    fun isGranted(context: Context): Boolean =
        !isEnforced || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
}
