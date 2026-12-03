package com.pocketnode.server.ui

import android.content.Context
import androidx.core.content.edit

/** [DiagnosisPrefs] in a small SharedPreferences file. */
class SharedDiagnosisPrefs(context: Context) : DiagnosisPrefs {
    private val prefs = context.getSharedPreferences("diagnosis", Context.MODE_PRIVATE)

    override var npuWarningAccepted: Boolean
        get() = prefs.getBoolean(KEY_WARNING, false)
        set(value) = prefs.edit { putBoolean(KEY_WARNING, value) }

    override var recordedFingerprint: String?
        get() = prefs.getString(KEY_FINGERPRINT, null)
        set(value) = prefs.edit { if (value == null) remove(KEY_FINGERPRINT) else putString(KEY_FINGERPRINT, value) }

    override var testToolEnabled: Boolean
        get() = prefs.getBoolean(KEY_TEST_TOOL, false)
        set(value) = prefs.edit { putBoolean(KEY_TEST_TOOL, value) }

    private companion object {
        const val KEY_WARNING = "npu_warning_accepted"
        const val KEY_TEST_TOOL = "test_tool_enabled"
        const val KEY_FINGERPRINT = "npu_fingerprint_at_last_optimization"
    }
}
