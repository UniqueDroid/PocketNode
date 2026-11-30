package com.pocketnode.server.ui

import android.content.Context
import androidx.core.content.edit

/** [DiagnosisPrefs] in einer kleinen SharedPreferences-Datei. */
class SharedDiagnosisPrefs(context: Context) : DiagnosisPrefs {
    private val prefs = context.getSharedPreferences("diagnosis", Context.MODE_PRIVATE)

    override var npuWarningAccepted: Boolean
        get() = prefs.getBoolean(KEY_WARNING, false)
        set(value) = prefs.edit { putBoolean(KEY_WARNING, value) }

    override var recordedFingerprint: String?
        get() = prefs.getString(KEY_FINGERPRINT, null)
        set(value) = prefs.edit { if (value == null) remove(KEY_FINGERPRINT) else putString(KEY_FINGERPRINT, value) }

    private companion object {
        const val KEY_WARNING = "npu_warning_accepted"
        const val KEY_FINGERPRINT = "npu_fingerprint_at_last_optimization"
    }
}
