package com.pocketnode.server.admin

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Who made a request: an API key, the web admin chat, the app's own test chat, or anyone while auth is off. */
@Serializable
enum class CallerKind {
    @SerialName("key") KEY,
    @SerialName("web_chat") WEB_CHAT,
    @SerialName("app_test") APP_TEST,
    @SerialName("open") OPEN,
}

/** The authenticated caller of a request. [keyId] and [name] are only set for [CallerKind.KEY] callers with a stored key. */
data class Caller(val kind: CallerKind, val keyId: String?, val name: String?)

/**
 * One finished chat request. [outcome] is `ok`, `error` or `cancelled`; token counts are null without a usage report.
 * [errorCode] is the API error code (e.g. `context_length_exceeded`) of an `error` outcome, null otherwise.
 */
@Serializable
data class RequestRecord(
    val id: String,
    @SerialName("time_millis") val timeMillis: Long,
    val caller: CallerKind,
    @SerialName("key_name") val keyName: String?,
    val model: String?,
    @SerialName("prompt_tokens") val promptTokens: Int?,
    @SerialName("completion_tokens") val completionTokens: Int?,
    @SerialName("reused_tokens") val reusedTokens: Int,
    @SerialName("follow_up") val followUp: Boolean,
    @SerialName("duration_ms") val durationMs: Long,
    val outcome: String,
    @SerialName("error_code") val errorCode: String? = null,
) {
    companion object {
        const val OK = "ok"
        const val ERROR = "error"
        const val CANCELLED = "cancelled"
    }
}

/**
 * The newest [capacity] requests in memory, plus counters since the server started. Thread-safe.
 * [clock] gives the current time; [zone] decides where "today" begins.
 */
class RequestLog(
    private val capacity: Int = 50,
    val clock: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val records = ArrayDeque<RequestRecord>()
    private var countDay: LocalDate? = null
    private var dayCount = 0
    private var followUps = 0
    private var reusedFollowUps = 0

    fun record(r: RequestRecord) = synchronized(this) {
        records.addFirst(r)
        while (records.size > capacity) records.removeLast()
        val day = dayOf(r.timeMillis)
        val current = countDay
        when {
            current == null || day.isAfter(current) -> {
                countDay = day
                dayCount = 1
            }
            day == current -> dayCount++
        }
        // Only a finished follow-up says whether its history was reused; a failed or cancelled one never reports it.
        if (r.followUp && r.outcome == RequestRecord.OK) {
            followUps++
            if (r.reusedTokens > 0) reusedFollowUps++
        }
    }

    /** Kept records, newest first. */
    fun recent(): List<RequestRecord> = synchronized(this) { records.toList() }

    fun find(id: String): RequestRecord? = synchronized(this) { records.firstOrNull { it.id == id } }

    /** Requests recorded today (local time), including ones no longer kept. */
    fun todayCount(): Int = synchronized(this) { if (countDay == dayOf(clock())) dayCount else 0 }

    /** Share of finished follow-ups that continued a kept conversation, since start; null before the first one. */
    fun reuseShare(): Double? = synchronized(this) {
        if (followUps == 0) null else reusedFollowUps.toDouble() / followUps
    }

    private fun dayOf(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
}
