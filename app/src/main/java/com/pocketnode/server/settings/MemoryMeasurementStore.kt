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
 * Stored as one line per measurement: `sizeBytes<TAB>contextTokens<TAB>factor<TAB>modelId` (the id last, so it may
 * hold any character but a line break). Lines that do not parse are dropped; unreadable data reads as empty.
 */
class MemoryMeasurementStore(
    private val dataStore: DataStore<Preferences>,
    private val scope: CoroutineScope,
) : MemoryMeasurements {
    private val lock = Any()

    /** Guarded by [lock]; `null` until the stored values were read. */
    private var cache: MutableMap<MeasurementKey, Double>? = null

    /** Saves not yet finished, for [flush]. Guarded by [lock]. */
    private val pending = mutableListOf<Job>()

    init {
        scope.launch { synchronized(lock) { loaded() } }
    }

    override fun factorFor(key: MeasurementKey): Double? = synchronized(lock) { loaded()[key] }

    override fun record(key: MeasurementKey, factor: Double) {
        synchronized(lock) {
            loaded()[key] = factor
            pending.removeAll { it.isCompleted }
            // Each save writes the whole current map, so saves finishing out of order still end with the newest values.
            pending += scope.launch { save() }
        }
    }

    /** Waits until every recorded measurement is saved. */
    suspend fun flush() {
        val jobs = synchronized(lock) { pending.toList() }
        jobs.joinAll()
    }

    /** The stored measurements, read from the DataStore. Empty when unreadable. */
    suspend fun read(): Map<MeasurementKey, Double> = try {
        decode(dataStore.data.first()[KEY])
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyMap()
    }

    /** Call with [lock] held. Reads the stored values on first use. */
    private fun loaded(): MutableMap<MeasurementKey, Double> =
        cache ?: runBlocking { read() }.toMutableMap().also { cache = it }

    private suspend fun save() {
        try {
            // The map is loaded here: a save is only started by record, which loads it first.
            dataStore.edit { prefs -> prefs[KEY] = encode(synchronized(lock) { cache.orEmpty().toMap() }) }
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
