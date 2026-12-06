package com.pocketnode.server.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContextSizesTest {
    @Test
    fun `the sizes and the default are fixed`() {
        assertEquals(listOf(4096, 8192, 16384, 32768, 65536, 131072), CONTEXT_SIZES)
        assertEquals(16384, DEFAULT_CONTEXT_TOKENS)
        assertTrue(DEFAULT_CONTEXT_TOKENS in CONTEXT_SIZES)
    }

    @Test
    fun `stepDown gives the next smaller size`() {
        assertEquals(65536, stepDown(131072))
        assertEquals(16384, stepDown(32768))
        assertEquals(4096, stepDown(8192))
    }

    @Test
    fun `stepDown ends below 4096`() {
        assertNull(stepDown(4096))
        assertNull(stepDown(1024))
    }
}
