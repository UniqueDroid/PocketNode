package com.pocketnode.server

import android.util.Log
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.api.causeChainText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** [seq] grows by one per entry of the log, from 1 on; the web admin asks for entries after the last one it saw. */
data class LogEntry(val timeMillis: Long, val level: ServerLog.Level, val message: String, val detail: String?, val seq: Long = 0)

/** Server log of the app: writes to Logcat (tag "PocketNode") and keeps the latest entries for the UI. */
class EventLog(private val capacity: Int = 200) : ServerLog {
    private val mutableEntries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = mutableEntries.asStateFlow()

    /** Guarded by `this`: numbering and appending happen together, so the list is always in [LogEntry.seq] order. */
    private var lastSeq = 0L

    override fun log(level: ServerLog.Level, message: String, error: Throwable?) {
        when (level) {
            ServerLog.Level.INFO -> Log.i(TAG, message, error)
            ServerLog.Level.WARN -> Log.w(TAG, message, error)
            ServerLog.Level.ERROR -> Log.e(TAG, message, error)
        }
        val detail = error?.causeChainText()
        synchronized(this) {
            val entry = LogEntry(System.currentTimeMillis(), level, message, detail, ++lastSeq)
            mutableEntries.value = (mutableEntries.value + entry).takeLast(capacity)
        }
    }

    /** Entries with a [LogEntry.seq] above [afterSeq], oldest first. */
    fun after(afterSeq: Long): List<LogEntry> = entries.value.filter { it.seq > afterSeq }

    companion object {
        const val TAG = "PocketNode"
    }
}
