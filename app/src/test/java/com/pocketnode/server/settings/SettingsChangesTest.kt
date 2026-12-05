package com.pocketnode.server.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsChangesTest {
    @TempDir
    lateinit var dir: File
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(dir, "s.preferences_pb") }) }
    private var running = true
    private var restarts = 0
    private val changes by lazy { SettingsChanges(store, isRunning = { running }, restart = { restarts++ }) }

    @AfterTest
    fun tearDown() = runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }

    @Test
    fun `settings change of port restarts a running server, autostart does not`() = runBlocking {
        assertTrue(changes.apply({ it.copy(port = 9090) }))
        assertEquals(9090, store.current().port)
        assertEquals(1, restarts)
        assertFalse(changes.apply({ it.copy(autostart = true) }))
        assertTrue(store.current().autostart)
        assertEquals(1, restarts)
    }

    @Test
    fun `accelerator, auto switch, cors and idle unload restart a running server`() = runBlocking {
        assertTrue(changes.apply({ it.copy(accelerator = AcceleratorPreference.CPU) }))
        assertTrue(changes.apply({ it.copy(autoSwitch = false) }))
        assertTrue(changes.apply({ it.copy(corsEnabled = true) }))
        assertTrue(changes.apply({ it.copy(idleUnloadMinutes = 30) }))
        assertEquals(4, restarts)
    }

    @Test
    fun `auth, reuse, server mode and folder apply without a restart`() = runBlocking {
        assertFalse(changes.apply({ it.copy(authDisabled = true) }))
        assertFalse(changes.apply({ it.copy(conversationReuse = false) }))
        assertFalse(changes.apply({ it.copy(serverModeOnStart = true) }))
        assertFalse(changes.apply({ it.copy(modelFolder = "/storage/emulated/0/AI") }))
        assertEquals(0, restarts)
        assertTrue(store.current().authDisabled)
    }

    @Test
    fun `an unchanged value does not restart`() = runBlocking {
        assertFalse(changes.apply({ it.copy(port = Settings.DEFAULT_PORT) }))
        assertEquals(0, restarts)
    }

    @Test
    fun `a stopped server is not started`() = runBlocking {
        running = false
        assertFalse(changes.apply({ it.copy(port = 9090) }))
        assertEquals(9090, store.current().port)
        assertEquals(0, restarts)
    }

    @Test
    fun `without restartNow a needed restart is only reported`() = runBlocking {
        assertTrue(changes.apply({ it.copy(port = 9090) }, restartNow = false))
        assertEquals(9090, store.current().port)
        assertEquals(0, restarts)
    }

    @Test
    fun `invalid values throw with the store's message and change nothing`() = runBlocking {
        val port = assertFailsWith<IllegalArgumentException> { changes.apply({ it.copy(port = 80) }) }
        assertEquals("The port must be between 1024 and 65535", port.message)
        val idle = assertFailsWith<IllegalArgumentException> { changes.apply({ it.copy(idleUnloadMinutes = 241) }) }
        assertEquals("Idle unload: 0 to 240 minutes", idle.message)
        assertEquals(Settings.DEFAULT_PORT, store.current().port)
        assertEquals(0, restarts)
    }
}
