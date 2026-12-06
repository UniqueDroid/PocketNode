package com.pocketnode.server.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsStoreTest {
    @TempDir
    lateinit var dir: File
    private val scopes = mutableListOf<CoroutineScope>()

    private fun store(name: String = "settings"): SettingsStore = SettingsStore(dataStore(name))

    private fun dataStore(name: String = "settings") = run {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob()).also { scopes += it }
        PreferenceDataStoreFactory.create(scope = scope) { File(dir, "$name.preferences_pb") }
    }

    @AfterTest
    fun close() = scopes.forEach { it.cancel() }

    @Test
    fun `update persists across instances`() = runTest {
        val a = store("shared")
        a.update { it.copy(port = 9090, selectedModel = "gemma", accelerator = AcceleratorPreference.CPU, serverWanted = true) }
        // The first DataStore must be fully closed, otherwise DataStore reports two active instances for one file.
        scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }
        val b = store("shared")
        val read = b.current()
        assertEquals(9090, read.port)
        assertEquals("gemma", read.selectedModel)
        assertEquals(AcceleratorPreference.CPU, read.accelerator)
        assertTrue(read.serverWanted)
    }

    @Test
    fun `selected model can be cleared`() = runTest {
        val store = store()
        store.update { it.copy(selectedModel = "gemma") }
        store.update { it.copy(selectedModel = null) }
        assertEquals(null, store.current().selectedModel)
    }

    @Test
    fun `model folder defaults to null, is saved and can be cleared`() = runTest {
        val store = store()
        assertEquals(null, store.current().modelFolder)
        store.update { it.copy(modelFolder = "/storage/emulated/0/AI-Modelle") }
        assertEquals("/storage/emulated/0/AI-Modelle", store.current().modelFolder)
        store.update { it.copy(modelFolder = null) }
        assertEquals(null, store.current().modelFolder)
    }

    @Test
    fun `rejects ports outside 1024 to 65535`() = runTest {
        val store = store()
        for (port in listOf(80, 1023, 65536, 0, -1)) {
            assertFailsWith<IllegalArgumentException> { store.update { it.copy(port = port) } }
        }
        assertEquals(8080, store.current().port)
        store.update { it.copy(port = 1024) }
        store.update { it.copy(port = 65535) }
        assertEquals(65535, store.current().port)
    }

    @Test
    fun `defaults are safe`() = runTest {
        val s = store().current()
        assertFalse(s.authDisabled)
        assertFalse(s.corsEnabled)
        assertFalse(s.serverWanted)
        assertTrue(s.autoSwitch)
        assertEquals(8080, s.port)
        assertEquals(AcceleratorPreference.AUTO, s.accelerator)
        assertEquals(null, s.selectedModel)
    }

    @Test
    fun `server mode on start defaults to off and is saved`() = runTest {
        val store = store()
        assertFalse(store.current().serverModeOnStart)
        store.update { it.copy(serverModeOnStart = true) }
        assertTrue(store.current().serverModeOnStart)
    }

    @Test
    fun `autostart and idle unload default to off`() = runTest {
        val s = store().current()
        assertFalse(s.autostart)
        assertEquals(0, s.idleUnloadMinutes)
    }

    @Test
    fun `idle unload minutes outside 0 to 240 are rejected`() = runTest {
        val store = store()
        for (minutes in listOf(-1, 241, 10_000)) {
            assertFailsWith<IllegalArgumentException> { store.update { it.copy(idleUnloadMinutes = minutes) } }
        }
        store.update { it.copy(idleUnloadMinutes = 240, autostart = true) }
        assertEquals(240, store.current().idleUnloadMinutes)
        assertTrue(store.current().autostart)
    }

    @Test
    fun `internet access defaults to on and persists`() = runTest {
        val store = store()
        assertTrue(store.current().internetAccess)
        store.update { it.copy(internetAccess = false) }
        assertFalse(store.current().internetAccess)
        store.update { it.copy(internetAccess = true) }
        assertTrue(store.current().internetAccess)
    }

    @Test
    fun `conversation reuse defaults to on and can be switched off`() = runTest {
        val store = store()
        assertTrue(store.current().conversationReuse)
        store.update { it.copy(conversationReuse = false) }
        assertFalse(store.current().conversationReuse)
        store.update { it.copy(conversationReuse = true) }
        assertTrue(store.current().conversationReuse)
    }

    @Test
    fun `context size defaults to 16384 and persists`() = runTest {
        val store = store()
        assertEquals(16384, store.current().contextTokens)
        store.update { it.copy(contextTokens = 131072) }
        assertEquals(131072, store.current().contextTokens)
        store.update { it.copy(contextTokens = 4096) }
        assertEquals(4096, store.current().contextTokens)
    }

    @Test
    fun `a stored context size that is not offered reads as the default`() = runTest {
        val dataStore = dataStore()
        dataStore.edit { it[intPreferencesKey("context_tokens")] = 12000 }
        assertEquals(16384, SettingsStore(dataStore).current().contextTokens)
    }

    @Test
    fun `a context size that is not offered is refused`() = runTest {
        val store = store()
        assertFailsWith<IllegalArgumentException> { store.update { it.copy(contextTokens = 12000, autostart = true) } }
        assertEquals(16384, store.current().contextTokens)
        assertFalse(store.current().autostart)
    }
}
