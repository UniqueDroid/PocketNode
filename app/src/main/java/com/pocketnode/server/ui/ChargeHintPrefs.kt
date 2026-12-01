package com.pocketnode.server.ui

import android.content.Context
import androidx.core.content.edit

/** Remembers that the charge-limit hint was dismissed, in a small SharedPreferences file. */
class SharedChargeHintPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("charge_hint", Context.MODE_PRIVATE)

    var dismissed: Boolean
        get() = prefs.getBoolean(KEY_DISMISSED, false)
        set(value) = prefs.edit { putBoolean(KEY_DISMISSED, value) }

    private companion object {
        const val KEY_DISMISSED = "dismissed"
    }
}
