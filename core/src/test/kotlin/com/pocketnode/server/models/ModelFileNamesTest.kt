package com.pocketnode.server.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelFileNamesTest {
    @Test
    fun `sanitizes traversal and odd characters`() {
        assertEquals("b_se_name.litertlm", sanitizeModelFileName("../../böse name.litertlm"))
        assertEquals("a_b.litertlm", sanitizeModelFileName("a..b.litertlm"))
        assertEquals("x.litertlm", sanitizeModelFileName("C:\\tmp\\x.litertlm"))
    }

    @Test
    fun `file name from a hugging face resolve url`() {
        assertEquals(
            "gemma-4-E2B-it.litertlm",
            modelFileNameFromUrl("https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm?download=true"),
        )
    }

    @Test
    fun `non https or non litertlm urls are rejected`() {
        assertNull(modelFileNameFromUrl("http://huggingface.co/x/resolve/main/model.litertlm"))
        assertNull(modelFileNameFromUrl("https://huggingface.co/x/resolve/main/model.task"))
        assertNull(modelFileNameFromUrl("kein link"))
        assertNull(modelFileNameFromUrl("https://huggingface.co/.litertlm"))
        assertNull(modelFileNameFromUrl("https://huggingface.co/"))
    }

    @Test
    fun `space check keeps one gigabyte free`() {
        val gib = 1024L * 1024 * 1024
        assertTrue(hasSpaceFor(2 * gib, 3 * gib))
        assertFalse(hasSpaceFor(2 * gib, 3 * gib - 1))
        assertTrue(hasSpaceFor(-1, 0))
    }
}
