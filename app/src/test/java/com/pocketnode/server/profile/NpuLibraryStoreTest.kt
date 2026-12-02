package com.pocketnode.server.profile

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NpuLibraryStoreTest {
    @TempDir
    lateinit var root: File

    private val dir get() = File(root, "npu")
    private fun store() = NpuLibraryStore(dir)

    private fun elf(machine: Int, extra: Int = 0): ByteArray = ByteArray(64 + extra) { 0 }.also {
        it[0] = 0x7F; it[1] = 'E'.code.toByte(); it[2] = 'L'.code.toByte(); it[3] = 'F'.code.toByte()
        it[4] = 2; it[5] = 1
        it[18] = (machine and 0xFF).toByte(); it[19] = (machine shr 8).toByte()
        if (extra > 0) it[64] = extra.toByte()
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            entries.forEach { (n, b) -> z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() }
        }
        return out.toByteArray()
    }

    @Test
    fun `single so file is added read only`() {
        val bytes = elf(0xB7, 5)
        val result = store().import("libQnnHtp.so", ByteArrayInputStream(bytes))
        val added = assertIs<NpuImport.Added>(result)
        assertEquals(listOf(NpuLibrary("libQnnHtp.so", bytes.size.toLong(), sha(bytes))), added.libraries)
        val file = File(dir, "libQnnHtp.so")
        assertTrue(file.exists())
        // As root canWrite() always returns true, hence check the permission bits.
        val perms = java.nio.file.Files.getPosixFilePermissions(file.toPath())
        assertFalse(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE in perms)
        assertEquals(added.libraries, store().list())
    }

    @Test
    fun `zip adds only arm64 so files from subfolders`() {
        val good = elf(0xB7, 1)
        val result = store().import(
            "npu.ZIP",
            ByteArrayInputStream(
                zip(
                    "lib/arm64-v8a/libA.so" to good,
                    "lib/x86/libB.so" to elf(0x3E),
                    "lib/libC.so" to "not elf".toByteArray(),
                    "readme.txt" to "hello".toByteArray(),
                ),
            ),
        )
        val added = assertIs<NpuImport.Added>(result)
        assertEquals(listOf("libA.so"), added.libraries.map { it.name })
        assertEquals(listOf("libA.so"), dir.list()!!.sorted())
    }

    @Test
    fun `zip with traversal entry is rejected as a whole`() {
        val s = store()
        val old = elf(0xB7, 3)
        s.import("libA.so", ByteArrayInputStream(old))
        val result = s.import(
            "npu.zip",
            ByteArrayInputStream(zip("libA.so" to elf(0xB7, 4), "../evil.so" to elf(0xB7, 2))),
        )
        assertEquals(NpuImport.Rejected(NpuImportProblem.UNSAFE_ZIP_ENTRY), result)
        assertEquals(listOf("libA.so"), dir.list()!!.sorted())
        assertEquals(sha(old), s.list().single().sha256)
        assertFalse(File(root, "evil.so").exists())
    }

    @Test
    fun `zip with absolute entry is rejected as a whole`() {
        val result = store().import("npu.zip", ByteArrayInputStream(zip("/etc/libA.so" to elf(0xB7, 1))))
        assertEquals(NpuImport.Rejected(NpuImportProblem.UNSAFE_ZIP_ENTRY), result)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `stream failing mid zip leaves folder unchanged`() {
        val s = store()
        val old = elf(0xB7, 3)
        s.import("libA.so", ByteArrayInputStream(old))
        val noise = ByteArray(8000).also { java.util.Random(1).nextBytes(it) }
        val bytes = zip("libA.so" to elf(0xB7, 4), "libB.so" to (elf(0xB7, 5) + noise))
        val failing = object : java.io.InputStream() {
            private var pos = 0
            override fun read(): Int {
                if (pos >= bytes.size / 2) throw java.io.IOException("Read error")
                return bytes[pos++].toInt() and 0xFF
            }
        }
        val result = s.import("npu.zip", failing)
        assertEquals(NpuImport.Rejected(NpuImportProblem.READ_FAILED), result)
        assertEquals(listOf("libA.so"), dir.list()!!.sorted())
        assertEquals(sha(old), s.list().single().sha256)
    }

    @Test
    fun `zip without arm64 library is rejected`() {
        val result = store().import("x.zip", ByteArrayInputStream(zip("a.so" to elf(0x3E))))
        assertEquals(NpuImport.Rejected(NpuImportProblem.NO_LIBRARY_IN_ZIP), result)
    }

    @Test
    fun `non elf is rejected`() {
        val result = store().import("libX.so", ByteArrayInputStream("not elf".toByteArray()))
        assertEquals(NpuImport.Rejected(NpuImportProblem.NOT_ARM64), result)
        assertTrue(store().list().isEmpty())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `importing again replaces a read only file`() {
        val s = store()
        s.import("libX.so", ByteArrayInputStream(elf(0xB7, 1)))
        val second = elf(0xB7, 9)
        s.import("libX.so", ByteArrayInputStream(second))
        assertEquals(sha(second), s.list().single().sha256)
    }

    @Test
    fun `remove all empties the folder`() {
        val s = store()
        s.import("libA.so", ByteArrayInputStream(elf(0xB7, 1)))
        s.import("libB.so", ByteArrayInputStream(elf(0xB7, 2)))
        s.removeAll()
        assertTrue(s.list().isEmpty())
        assertTrue(dir.isDirectory)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `fingerprint changes when libraries change`() {
        val s = store()
        assertNull(s.fingerprint())
        s.import("libA.so", ByteArrayInputStream(elf(0xB7, 1)))
        val one = s.fingerprint()
        s.import("libB.so", ByteArrayInputStream(elf(0xB7, 2)))
        val two = s.fingerprint()
        assertNotEquals(one, two)
        s.removeAll()
        assertNull(s.fingerprint())
    }

    @Test
    fun `fingerprintOf a read list equals fingerprint`() {
        val s = store()
        assertNull(NpuLibraryStore.fingerprintOf(s.list()))
        s.import("libA.so", ByteArrayInputStream(elf(0xB7, 1)))
        s.import("libB.so", ByteArrayInputStream(elf(0xB7, 2)))
        assertEquals(s.fingerprint(), NpuLibraryStore.fingerprintOf(s.list()))
    }
}
