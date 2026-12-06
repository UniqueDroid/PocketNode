package com.pocketnode.server.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.pocketnode.server.engine.MeasurementKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MemoryMeasurementStoreTest {
    @TempDir
    lateinit var dir: File
    private val scopes = mutableListOf<CoroutineScope>()

    private fun dataStore() = run {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob()).also { scopes += it }
        PreferenceDataStoreFactory.create(scope = scope) { File(dir, "settings.preferences_pb") }
    }

    private fun store(data: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> = dataStore()) =
        MemoryMeasurementStore(data, CoroutineScope(Dispatchers.IO + SupervisorJob()).also { scopes += it })

    @AfterTest
    fun close() = scopes.forEach { it.cancel() }

    private val qwen = MeasurementKey("Qwen3.5-9B_mixed_int4", 6_030_000_000, 16384)
    private val gemma = MeasurementKey("gemma\twith tab", 2_600_000_000, 4096)

    @Test
    fun `two measurements survive a new instance`() = runTest {
        val a = store()
        a.record(qwen, 1.25)
        a.record(gemma, 1.0)
        a.flush()
        // The first DataStore must be fully closed, otherwise DataStore reports two active instances for one file.
        scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }
        val b = store()
        assertEquals(mapOf(qwen to 1.25, gemma to 1.0), b.read())
        assertEquals(1.25, b.factorFor(qwen))
        assertEquals(1.0, b.factorFor(gemma))
        assertNull(b.factorFor(qwen.copy(contextTokens = 65536)))
    }

    @Test
    fun `a newer record replaces the older one`() = runTest {
        val a = store()
        a.record(qwen, 1.4)
        a.record(qwen, 1.2)
        assertEquals(1.2, a.factorFor(qwen))
        a.flush()
        scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }
        assertEquals(1.2, store().factorFor(qwen))
    }

    @Test
    fun `a failing read never makes a record drop the stored measurements`() = runTest {
        val first = store()
        first.record(qwen, 1.25)
        first.flush()
        scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }
        val real = dataStore()
        // Reading fails (an I/O error, not corrupt data); writing still works.
        val failingReads = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = kotlinx.coroutines.flow.flow<androidx.datastore.preferences.core.Preferences> { throw java.io.IOException("disk busy") }
            override suspend fun updateData(
                transform: suspend (androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
            ) = real.updateData(transform)
        }
        val s = store(failingReads)
        assertNull(s.factorFor(qwen))
        s.record(gemma, 1.0)
        assertEquals(1.0, s.factorFor(gemma))
        s.flush()
        assertEquals(mapOf(qwen to 1.25, gemma to 1.0), MemoryMeasurementStore(real, CoroutineScope(Dispatchers.IO + SupervisorJob()).also { scopes += it }).read())
    }

    @Test
    fun `unreadable data reads as empty`() = runTest {
        val data = dataStore()
        data.edit { it[stringPreferencesKey("measured_memory")] = "not a measurement\n\u0000garbage" }
        val s = store(data)
        assertEquals(emptyMap(), s.read())
        assertNull(s.factorFor(qwen))
        // A new measurement replaces the unreadable text.
        s.record(qwen, 1.1)
        s.flush()
        assertEquals(mapOf(qwen to 1.1), s.read())
    }
}
