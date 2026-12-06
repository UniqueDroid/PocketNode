package com.pocketnode.server.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.pocketnode.server.engine.MeasurementKey
import com.pocketnode.server.engine.MemoryMeasurements
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Memory factors measured on real loads, kept in the Preferences DataStore under `measured_memory` so they survive
 * restarts. The engine reads and records without suspending: the stored values are read once (in the background
 * from construction on; a lookup before that waits for the read), and each record is saved in [scope].
 *
 * A save merges this process's records into what is stored at that moment, inside the DataStore update, so a read
 * that failed (an I/O error) never makes a save drop stored measurements; the read is retried on the next lookup.
 *
 * Stored as one line per measurement: `sizeBytes<TAB>contextTokens<TAB>factor<TAB>modelId` (the id last, so it may
 * hold any character but a line break). Lines that do not parse are dropped; unreadable data reads as empty.
 */
class MemoryMeasurementStore(
    private val dataStore: DataStore<Preferences>,
    private val scope: CoroutineScope,
) : MemoryMeasurements {
    private val lock = Any()

    /** What the DataStore held at the last successful read; `null` before it (or while reading fails). Guarded by [lock]. */
    private var stored: Map<MeasurementKey, Double>? = null

    /** Measurements recorded by this process; they win over [stored]. Guarded by [lock]. */
    private val recorded = mutableMapOf<MeasurementKey, Double>()

    /** Saves not yet finished, for [flush]. Guarded by [lock]. */
    private val pending = mutableListOf<Job>()

    init {
        scope.launch { synchronized(lock) { ensureRead() } }
    }

    override fun factorFor(key: MeasurementKey): Double? = synchronized(lock) {
        recorded[key] ?: run { ensureRead(); stored?.get(key) }
    }

    override fun record(key: MeasurementKey, factor: Double) {
        synchronized(lock) {
            recorded[key] = factor
            pending.removeAll { it.isCompleted }
            pending += scope.launch { save() }
        }
    }

    /** Waits until every recorded measurement is saved. */
    suspend fun flush() {
        val jobs = synchronized(lock) { pending.toList() }
        jobs.joinAll()
    }

    /** The stored measurements, read from the DataStore. Empty when unreadable. */
    suspend fun read(): Map<MeasurementKey, Double> = readOrNull().orEmpty()

    /** The stored measurements, or `null` if the read threw (garbage text is no error: it reads as empty). */
    private suspend fun readOrNull(): Map<MeasurementKey, Double>? = try {
        decode(dataStore.data.first()[KEY])
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * Call with [lock] held. Reads the stored values until a read succeeds. Blocks the caller only for the first
     * lookup after the process starts (the background read usually finishes first) or while reads keep failing.
     */
    private fun ensureRead() {
        if (stored == null) stored = runBlocking { readOrNull() }
    }

    private suspend fun save() {
        try {
            dataStore.edit { prefs ->
                val ours = synchronized(lock) { recorded.toMap() }
                prefs[KEY] = encode(decode(prefs[KEY]) + ours)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Kept in memory; the next record tries to save again.
        }
    }

    private companion object {
        val KEY = stringPreferencesKey("measured_memory")

        fun encode(values: Map<MeasurementKey, Double>): String =
            values.entries.joinToString("\n") { (k, factor) -> "${k.sizeBytes}\t${k.contextTokens}\t$factor\t${k.modelId}" }

        fun decode(text: String?): Map<MeasurementKey, Double> {
            if (text.isNullOrEmpty()) return emptyMap()
            return text.lineSequence().mapNotNull { line ->
                val parts = line.split('\t', limit = 4)
                if (parts.size != 4 || parts[3].isEmpty()) return@mapNotNull null
                val size = parts[0].toLongOrNull() ?: return@mapNotNull null
                val context = parts[1].toIntOrNull() ?: return@mapNotNull null
                val factor = parts[2].toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: return@mapNotNull null
                MeasurementKey(parts[3], size, context) to factor
            }.toMap()
        }
    }
}
