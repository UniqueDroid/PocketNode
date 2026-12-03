package com.pocketnode.server.hardware

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest
import java.io.File

/** Sampling interval of the load progress bar. */
const val LOAD_PROGRESS_INTERVAL_MS = 250L

/**
 * Progress of a model load: memory the process gained since the load began, against the memory estimate.
 *
 * @property usedBytes RSS growth since the load started, never negative.
 * @property requiredBytes the engine's memory estimate for the model, `null` when unknown.
 */
data class LoadProgress(val usedBytes: Long, val requiredBytes: Long?) {
    /** `used / required` capped to 0..1; `null` without a usable estimate (bar stays indeterminate). */
    val fraction: Float?
        get() = requiredBytes?.takeIf { it > 0 }?.let { (usedBytes.toDouble() / it).toFloat().coerceIn(0f, 1f) }
}

/** Reads `VmRSS` (kB) from the contents of `/proc/self/status` and returns bytes; `null` if missing or garbled. */
fun parseVmRssBytes(status: String): Long? {
    val line = status.lineSequence().firstOrNull { it.startsWith("VmRSS:") } ?: return null
    val kb = Regex("""^VmRSS:\s*(\d+)\s*kB\s*$""").find(line.trim())?.groupValues?.get(1)?.toLongOrNull() ?: return null
    return kb * 1024
}

/** Current resident set size of this process, or `null` if it cannot be read. */
fun readOwnRssBytes(): Long? =
    runCatching { parseVmRssBytes(File("/proc/self/status").readText()) }.getOrNull()

/**
 * Turns the engine's `(loading model id, required bytes)` into a progress value, sampled every [intervalMs] only while
 * a model loads and only as long as the result is collected. `null` when nothing loads.
 * The baseline is the RSS when the id first appears; a different id or loading→idle→loading starts over.
 */
fun loadProgressFlow(
    loading: Flow<Pair<String?, Long?>>,
    readRss: () -> Long?,
    intervalMs: Long = LOAD_PROGRESS_INTERVAL_MS,
): Flow<LoadProgress?> = loading.distinctUntilChanged().transformLatest { (id, required) ->
    if (id == null) {
        emit(null)
        return@transformLatest
    }
    val baseline = readRss()
    while (true) {
        val rss = readRss()
        val used = if (rss != null && baseline != null) maxOf(0L, rss - baseline) else 0L
        emit(LoadProgress(used, required))
        delay(intervalMs)
    }
}
