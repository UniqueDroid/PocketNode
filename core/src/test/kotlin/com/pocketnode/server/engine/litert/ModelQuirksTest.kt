package com.pocketnode.server.engine.litert

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelQuirksTest {
    @Test
    fun `recognises Qwen3_5 files by name`() {
        assertTrue(isQwen35("/models/Qwen3.5-2B_int8_gpu_composite_v0200.litertlm"))
        assertTrue(isQwen35("/models/qwen3.5-0.8b.litertlm"))
        assertFalse(isQwen35("/Qwen3.5/gemma-4-E2B-it.litertlm"))
        assertFalse(isQwen35("/models/Qwen3-4B.litertlm"))
    }

    @Test
    fun `Qwen3_5 holds 4096 tokens`() {
        assertEquals(4096, knownContextLimit("/models/Qwen3.5-2B_int8_gpu_composite_v0200.litertlm"))
        assertNull(knownContextLimit("/models/gemma-4-E2B-it.litertlm"))
    }

    @Test
    fun `reads the limit from the engine's error`() {
        assertEquals(4096, engineContextLimit("Input token ids are too long. Exceeding the maximum number of tokens allowed: 5226 >= 4096"))
        assertNull(engineContextLimit("Input token ids are too long."))
        assertNull(engineContextLimit(null))
    }
}
