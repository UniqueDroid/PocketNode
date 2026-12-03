package com.pocketnode.server.hardware

import com.pocketnode.server.engine.EngineState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOn
import kotlin.coroutines.CoroutineContext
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

    /** Used bytes for the label: capped at the requirement when it is known, like the bar. */
    val labelUsedBytes: Long
        get() = requiredBytes?.takeIf { it > 0 }?.let { minOf(usedBytes, it) } ?: usedBytes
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

/** What the engine knows about a running load: model id, memory estimate and the RSS captured when the load began. */
data class LoadStart(val id: String, val requiredBytes: Long?, val startRssBytes: Long?)

/**
 * Turns the engine's load state into a progress value, sampled every [intervalMs] only while a model loads and only as
 * long as the result is collected. `null` when nothing loads. The baseline comes from the engine ([LoadStart.startRssBytes],
 * captured once when the load began), so every collector sees the same value however late it subscribes.
 * RSS reads run on [context] (IO by default).
 */
fun loadProgressFlow(
    loading: Flow<LoadStart?>,
    readRss: () -> Long?,
    intervalMs: Long = LOAD_PROGRESS_INTERVAL_MS,
    context: CoroutineContext = Dispatchers.IO,
): Flow<LoadProgress?> = loading.distinctUntilChanged().transformLatest { start ->
    if (start == null) {
        emit(null)
        return@transformLatest
    }
    while (true) {
        val rss = readRss()
        val base = start.startRssBytes
        val used = if (rss != null && base != null) maxOf(0L, rss - base) else 0L
        emit(LoadProgress(used, start.requiredBytes))
        delay(intervalMs)
    }
}.flowOn(context)

/** The load part of an engine state, or `null` when nothing loads. */
fun EngineState.loadStart(): LoadStart? = loading?.let { LoadStart(it, loadingRequiredBytes, loadStartRssBytes) }
