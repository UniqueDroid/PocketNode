package com.pocketnode.server.engine.litert

import kotlin.test.Test
import kotlin.test.assertEquals

class SessionContextTest {
    @Test
    fun `a dynamic model reports the requested size, not the file's default`() {
        // ModelInfo states 4096 for gemma-4-E2B-it although the engine was created with 16384.
        assertEquals(16384, sessionContext(maxTokens = 16384, modelContext = 4096))
        assertEquals(4096, sessionContext(maxTokens = 4096, modelContext = 32768))
    }

    @Test
    fun `a fixed model reports its file size`() {
        assertEquals(1280, sessionContext(maxTokens = null, modelContext = 1280))
        assertEquals(0, sessionContext(maxTokens = null, modelContext = 0))
    }
}
