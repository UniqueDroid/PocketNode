package com.pocketnode.server.admin

import com.pocketnode.server.api.ApiJson
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RequestLogTest {
    private fun record(
        id: String,
        timeMillis: Long = 0,
        followUp: Boolean = false,
        reusedTokens: Int = 0,
        outcome: String = "ok",
    ) = RequestRecord(
        id = id,
        timeMillis = timeMillis,
        caller = CallerKind.KEY,
        keyName = "Open WebUI",
        model = "m1",
        promptTokens = 10,
        completionTokens = 5,
        reusedTokens = reusedTokens,
        followUp = followUp,
        durationMs = 120,
        outcome = outcome,
    )

    @Test
    fun `keeps the newest 50`() {
        val log = RequestLog()
        repeat(60) { log.record(record("r${it + 1}")) }
        val recent = log.recent()
        assertEquals(50, recent.size)
        assertEquals("r60", recent.first().id)
        assertEquals("r11", recent.last().id)
        assertNull(log.find("r10"))
        assertEquals("r11", log.find("r11")?.id)
    }

    @Test
    fun `today count resets at local midnight`() {
        val zone = ZoneId.of("Europe/Berlin")
        fun at(time: String) = LocalDateTime.parse(time).atZone(zone).toInstant().toEpochMilli()
        var now = at("2026-12-04T23:58:00")
        val log = RequestLog(clock = { now }, zone = zone)
        assertEquals(0, log.todayCount())
        log.record(record("a", timeMillis = now))
        now = at("2026-12-04T23:59:30")
        log.record(record("b", timeMillis = now))
        assertEquals(2, log.todayCount())
        // 23:30 UTC is already the next day in Berlin.
        now = at("2026-12-05T00:00:30")
        assertEquals(0, log.todayCount())
        log.record(record("c", timeMillis = now))
        assertEquals(1, log.todayCount())
        // The count covers all of today, not only the records still kept.
        repeat(60) { log.record(record("d$it", timeMillis = now)) }
        assertEquals(61, log.todayCount())
    }

    @Test
    fun `reuse share counts only follow-ups`() {
        val log = RequestLog()
        assertNull(log.reuseShare())
        log.record(record("first", followUp = false))
        assertNull(log.reuseShare())
        log.record(record("reused", followUp = true, reusedTokens = 40))
        assertEquals(1.0, log.reuseShare())
        log.record(record("fresh", followUp = true, reusedTokens = 0))
        assertEquals(0.5, log.reuseShare())
        log.record(record("not a follow-up", followUp = false, reusedTokens = 40))
        assertEquals(0.5, log.reuseShare())
    }

    @Test
    fun `reuse share ignores follow-ups that did not finish`() {
        val log = RequestLog()
        log.record(record("reused", followUp = true, reusedTokens = 40))
        log.record(record("failed", followUp = true, outcome = "error"))
        log.record(record("gone", followUp = true, outcome = "cancelled"))
        assertEquals(1.0, log.reuseShare())
    }

    @Test
    fun `reuse share counts beyond the kept records`() {
        val log = RequestLog(capacity = 2)
        log.record(record("reused", followUp = true, reusedTokens = 40))
        repeat(3) { log.record(record("fresh$it", followUp = true)) }
        assertEquals(0.25, log.reuseShare())
    }

    @Test
    fun `record uses snake_case wire names`() {
        val json = ApiJson.parseToJsonElement(
            ApiJson.encodeToString(record("chatcmpl-1", timeMillis = 5, followUp = true, reusedTokens = 3).copy(caller = CallerKind.WEB_CHAT)),
        ).jsonObject
        assertEquals(
            setOf(
                "id", "time_millis", "caller", "key_name", "model", "prompt_tokens", "completion_tokens",
                "reused_tokens", "follow_up", "duration_ms", "outcome",
            ),
            json.keys,
        )
        assertEquals("web_chat", json.getValue("caller").jsonPrimitive.content)
        assertNotNull(json["time_millis"])
    }

    @Test
    fun `error code is sent as error_code and left out when null`() {
        val failed = ApiJson.parseToJsonElement(
            ApiJson.encodeToString(record("chatcmpl-2", outcome = "error").copy(errorCode = "context_length_exceeded")),
        ).jsonObject
        assertEquals("context_length_exceeded", failed.getValue("error_code").jsonPrimitive.content)
        val ok = ApiJson.parseToJsonElement(ApiJson.encodeToString(record("chatcmpl-3"))).jsonObject
        assertFalse("error_code" in ok.keys)
    }
}
