package com.pocketnode.server.profile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeLibraryCheckTest {
    private fun header(machine: Int = 0xB7, elfClass: Int = 2, data: Int = 1): ByteArray {
        val h = ByteArray(64)
        h[0] = 0x7F; h[1] = 'E'.code.toByte(); h[2] = 'L'.code.toByte(); h[3] = 'F'.code.toByte()
        h[4] = elfClass.toByte(); h[5] = data.toByte()
        h[18] = (machine and 0xFF).toByte(); h[19] = (machine shr 8).toByte()
        return h
    }

    @Test
    fun `arm64 header is accepted`() = assertTrue(isArm64Elf(header()))

    @Test
    fun `x86-64 header is rejected`() = assertFalse(isArm64Elf(header(machine = 0x3E)))

    @Test
    fun `32 bit header is rejected`() = assertFalse(isArm64Elf(header(elfClass = 1)))

    @Test
    fun `big endian header is rejected`() = assertFalse(isArm64Elf(header(data = 2)))

    @Test
    fun `text and empty and short input are rejected`() {
        assertFalse(isArm64Elf("Dies ist keine Bibliothek, nur Text.".toByteArray()))
        assertFalse(isArm64Elf(ByteArray(0)))
        assertFalse(isArm64Elf(header().copyOf(19)))
    }

    @Test
    fun `safe name keeps plain so names`() {
        assertEquals("libX.so", safeLibraryName("libX.so"))
        assertEquals("libX.so", safeLibraryName("a/b/libX.so"))
        assertEquals("libX.so", safeLibraryName("../libX.so"))
        assertEquals("libX.so", safeLibraryName("a\\b\\libX.so"))
    }

    @Test
    fun `safe name rejects other files`() {
        assertNull(safeLibraryName("libX.txt"))
        assertNull(safeLibraryName(".so"))
        assertNull(safeLibraryName(".hidden.so"))
        assertNull(safeLibraryName("libX.SO"))
        assertNull(safeLibraryName("a/"))
        assertNull(safeLibraryName("lib X.so"))
    }
}
