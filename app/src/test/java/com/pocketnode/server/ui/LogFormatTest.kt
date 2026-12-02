package com.pocketnode.server.ui

import com.pocketnode.server.LogEntry
import com.pocketnode.server.api.ServerLog
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class LogFormatTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private fun at(h: Int, m: Int, s: Int) = LocalDateTime.of(2026, 11, 29, h, m, s).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `log lines contain time level message and detail`() {
        val text = formatLog(
            listOf(
                LogEntry(at(9, 5, 7), ServerLog.Level.INFO, "Server running on port 8080", null),
                LogEntry(at(23, 59, 59), ServerLog.Level.WARN, "Model not loaded", "IOException: gone"),
            ),
            zone,
        )
        assertEquals(
            "09:05:07 INFO Server running on port 8080\n23:59:59 WARN Model not loaded (IOException: gone)",
            text,
        )
    }

    @Test
    fun `empty log yields an empty string`() {
        assertEquals("", formatLog(emptyList(), zone))
    }
}
