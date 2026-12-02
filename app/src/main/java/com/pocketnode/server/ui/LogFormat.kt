package com.pocketnode.server.ui

import com.pocketnode.server.LogEntry
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss")

/** One line per entry: `HH:mm:ss LEVEL message (detail)`. For copying into bug reports. */
fun formatLog(entries: List<LogEntry>, zone: ZoneId): String = entries.joinToString("\n") { entry ->
    val time = TIME.format(Instant.ofEpochMilli(entry.timeMillis).atZone(zone))
    "$time ${entry.level} ${entry.message}" + (entry.detail?.let { " ($it)" } ?: "")
}
