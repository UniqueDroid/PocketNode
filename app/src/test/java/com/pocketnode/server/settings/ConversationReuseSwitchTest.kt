package com.pocketnode.server.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConversationReuseSwitchTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `is on until the setting is loaded`() {
        assertTrue(ConversationReuseSwitch().enabled)
    }

    @Test
    fun `follows the setting without blocking the reader`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(dir, "s.preferences_pb") })
            val switch = ConversationReuseSwitch()
            val job = switch.follow(scope, store.settings.map { it.conversationReuse })
            store.update { it.copy(conversationReuse = false) }
            awaitValue(switch, false)
            assertFalse(switch.enabled)
            store.update { it.copy(conversationReuse = true) }
            awaitValue(switch, true)
            assertTrue(switch.enabled)
            job.cancel()
        } finally {
            scope.cancel()
        }
    }

    private suspend fun awaitValue(switch: ConversationReuseSwitch, expected: Boolean) {
        repeat(200) {
            if (switch.enabled == expected) return
            kotlinx.coroutines.delay(10)
        }
    }
}
