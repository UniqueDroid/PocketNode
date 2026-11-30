package com.pocketnode.server.profile

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class NpuLibrary(val name: String, val sizeBytes: Long, val sha256: String)

sealed interface NpuImport {
    data class Added(val libraries: List<NpuLibrary>) : NpuImport
    data class Rejected(val reason: String) : NpuImport
}

/**
 * Verwaltet die NPU-Bibliotheken des Herstellers im privaten Ordner der App.
 * Es werden nur arm64-`.so`-Dateien übernommen, schreibgeschützt abgelegt und nie außerhalb von [dir] geschrieben.
 */
class NpuLibraryStore(private val dir: File) {
    fun list(): List<NpuLibrary> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".so") }.orEmpty()
            .sortedBy { it.name }
            .map { NpuLibrary(it.name, it.length(), sha256Of(it)) }

    /** Übernimmt eine einzelne `.so` oder alle passenden Bibliotheken aus einer ZIP-Datei. */
    fun import(name: String, input: InputStream): NpuImport {
        if (!dir.isDirectory && !dir.mkdirs()) return NpuImport.Rejected("Ordner nicht beschreibbar")
        return try {
            if (name.endsWith(".zip", ignoreCase = true)) importZip(input) else importSingle(name, input)
        } catch (e: IOException) {
            NpuImport.Rejected(e.message ?: "Lesefehler")
        }
    }

    private fun importSingle(name: String, input: InputStream): NpuImport {
        val safe = safeLibraryName(name) ?: return NpuImport.Rejected("Keine passende Bibliothek (arm64-v8a)")
        val added = store(safe, input) ?: return NpuImport.Rejected("Keine passende Bibliothek (arm64-v8a)")
        return NpuImport.Added(listOf(added))
    }

    private fun importZip(input: InputStream): NpuImport {
        val added = LinkedHashMap<String, NpuLibrary>()
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val safe = safeLibraryName(entry.name) ?: continue
                // Der Strom endet am Eintragsende, `store` liest ihn nicht über den Eintrag hinaus.
                store(safe, zip)?.let { added[safe] = it }
            }
        }
        if (added.isEmpty()) return NpuImport.Rejected("Keine arm64-Bibliothek gefunden")
        return NpuImport.Added(added.values.toList())
    }

    /** Schreibt den Strom als [name] nach [dir], wenn er mit einem arm64-ELF-Kopf beginnt, sonst `null`. */
    private fun store(name: String, input: InputStream): NpuLibrary? {
        val target = File(dir, name)
        val canonicalDir = dir.canonicalFile
        if (target.canonicalFile.parentFile != canonicalDir) return null
        val header = ByteArray(HEADER_BYTES)
        var read = 0
        while (read < HEADER_BYTES) {
            val n = input.read(header, read, HEADER_BYTES - read)
            if (n < 0) break
            read += n
        }
        if (!isArm64Elf(header.copyOf(read))) return null

        val temp = File.createTempFile("import", ".tmp", dir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            temp.outputStream().use { out ->
                out.write(header, 0, read)
                digest.update(header, 0, read)
                size = read.toLong()
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    if (size > MAX_ENTRY_BYTES) throw IOException("Bibliothek zu groß")
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                }
            }
            temp.setReadOnly()
            if (target.exists()) {
                target.setWritable(true)
                target.delete()
            }
            if (!temp.renameTo(target)) throw IOException("Datei nicht ablegbar")
            return NpuLibrary(name, size, digest.digest().toHex())
        } finally {
            if (temp.exists()) {
                temp.setWritable(true)
                temp.delete()
            }
        }
    }

    /** Löscht alle Bibliotheken (auch schreibgeschützte); der Ordner bleibt. */
    fun removeAll() {
        dir.listFiles().orEmpty().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    /** Hash über alle Namen und SHA-256-Werte, `null` ohne Bibliotheken. Ändert sich mit jedem Austausch. */
    fun fingerprint(): String? {
        val libs = list()
        if (libs.isEmpty()) return null
        val text = libs.joinToString("\n") { "${it.name}:${it.sha256}" }
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHex()
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { it.copyTo(DigestSink(digest)) }
        return digest.digest().toHex()
    }

    private class DigestSink(private val digest: MessageDigest) : OutputStream() {
        override fun write(b: Int) = digest.update(b.toByte())
        override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    private companion object {
        const val HEADER_BYTES = 20
        const val BUFFER_BYTES = 64 * 1024
        const val MAX_ENTRY_BYTES = 512L * 1024 * 1024
    }
}
