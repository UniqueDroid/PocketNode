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
        assertNull(modelFileNameFromUrl("not a link"))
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

    @Test
    fun `hugging face blob links become resolve links`() {
        assertEquals(
            "https://huggingface.co/org/repo/resolve/main/m.litertlm",
            normalizeModelUrl("https://huggingface.co/org/repo/blob/main/m.litertlm"),
        )
        val other = "https://example.com/blob/main/m.litertlm"
        assertEquals(other, normalizeModelUrl(other))
    }

    @Test
    fun `html pages are not model files`() {
        assertTrue(looksLikeHtml("  <!DOCTYPE html><html>".toByteArray()))
        assertTrue(looksLikeHtml("<html lang=en>".toByteArray()))
        assertTrue(looksLikeHtml("\uFEFF<!doctype html>".toByteArray()))
        assertFalse(looksLikeHtml(byteArrayOf(0x4C, 0x49, 0x54, 0x45, 0x52, 0x54, 0x4C, 0x4D, 0, 1, 2)))
        assertFalse(looksLikeHtml(ByteArray(0)))
    }
}
