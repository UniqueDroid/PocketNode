package com.pocketnode.server.ui

import com.pocketnode.server.LogEntry
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss")

/** Eine Zeile je Eintrag: `HH:mm:ss LEVEL Nachricht (Detail)`. Zum Kopieren in Fehlerberichte. */
fun formatLog(entries: List<LogEntry>, zone: ZoneId): String = entries.joinToString("\n") { entry ->
    val time = TIME.format(Instant.ofEpochMilli(entry.timeMillis).atZone(zone))
    "$time ${entry.level} ${entry.message}" + (entry.detail?.let { " ($it)" } ?: "")
}
