package com.pocketnode.server.profile

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class NpuLibrary(val name: String, val sizeBytes: Long, val sha256: String)

/** Grund für eine abgelehnte Übernahme. Die Oberfläche ordnet jedem Wert einen (übersetzten) Text zu. */
enum class NpuImportProblem { NOT_ARM64, NO_LIBRARY_IN_ZIP, UNSAFE_ZIP_ENTRY, TOO_LARGE, READ_FAILED }

sealed interface NpuImport {
    data class Added(val libraries: List<NpuLibrary>) : NpuImport
    data class Rejected(val problem: NpuImportProblem) : NpuImport
}

/**
 * Verwaltet die NPU-Bibliotheken des Herstellers im privaten Ordner der App.
 * Es werden nur arm64-`.so`-Dateien übernommen, schreibgeschützt abgelegt und nie außerhalb von [dir] geschrieben.
 * Eine Übernahme ist alles-oder-nichts: Erst werden alle Dateien als Temp-Dateien bereitgestellt, erst nach
 * fehlerfreiem Lesen kommen sie an ihren Platz. Bei jedem Fehler bleibt der Ordner unverändert.
 */
class NpuLibraryStore(private val dir: File) {
    fun list(): List<NpuLibrary> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".so") }.orEmpty()
            .sortedBy { it.name }
            .map { NpuLibrary(it.name, it.length(), sha256Of(it)) }

    /** Übernimmt eine einzelne `.so` oder alle passenden Bibliotheken aus einer ZIP-Datei. Wirft nie. */
    fun import(name: String, input: InputStream): NpuImport {
        if (!dir.isDirectory && !dir.mkdirs()) return NpuImport.Rejected(NpuImportProblem.READ_FAILED)
        val staged = LinkedHashMap<String, Staged>()
        try {
            if (name.endsWith(".zip", ignoreCase = true)) stageZip(input, staged) else stageSingle(name, input, staged)
            val libraries = staged.values.map { commit(it) }
            staged.clear()
            return NpuImport.Added(libraries)
        } catch (e: ImportFailure) {
            return NpuImport.Rejected(e.problem)
        } catch (e: IOException) {
            return NpuImport.Rejected(NpuImportProblem.READ_FAILED)
        } catch (e: IllegalArgumentException) {
            // Manche Android-Versionen melden ungültige Eintragsnamen so.
            return NpuImport.Rejected(NpuImportProblem.READ_FAILED)
        } finally {
            staged.values.forEach { it.discard() }
        }
    }

    private fun stageSingle(name: String, input: InputStream, staged: MutableMap<String, Staged>) {
        val safe = safeLibraryName(name) ?: throw ImportFailure(NpuImportProblem.NOT_ARM64)
        stage(safe, input, staged) ?: throw ImportFailure(NpuImportProblem.NOT_ARM64)
    }

    private fun stageZip(input: InputStream, staged: MutableMap<String, Staged>) {
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (hasUnsafePath(entry.name)) throw ImportFailure(NpuImportProblem.UNSAFE_ZIP_ENTRY)
                if (entry.isDirectory) continue
                val safe = safeLibraryName(entry.name) ?: continue
                // Der Strom endet am Eintragsende, `stage` liest ihn nicht über den Eintrag hinaus.
                stage(safe, zip, staged)
            }
        }
        if (staged.isEmpty()) throw ImportFailure(NpuImportProblem.NO_LIBRARY_IN_ZIP)
    }

    private fun hasUnsafePath(raw: String): Boolean =
        raw.startsWith('/') || raw.startsWith('\\') || raw.split('/', '\\').any { it == ".." }

    private class ImportFailure(val problem: NpuImportProblem) : Exception()

    private class Staged(val name: String, val temp: File, val size: Long, val sha256: String) {
        fun discard() {
            if (temp.exists()) {
                temp.setWritable(true)
                temp.delete()
            }
        }
    }

    /** Schreibt den Strom in eine Temp-Datei in [dir], wenn er mit einem arm64-ELF-Kopf beginnt; sonst `null`. */
    private fun stage(name: String, input: InputStream, staged: MutableMap<String, Staged>): Staged? {
        val header = ByteArray(HEADER_BYTES)
        var read = 0
        while (read < HEADER_BYTES) {
            val n = input.read(header, read, HEADER_BYTES - read)
            if (n < 0) break
            read += n
        }
        if (!isArm64Elf(header.copyOf(read))) return null

        val temp = File.createTempFile("import", ".tmp", dir)
        var done = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = read.toLong()
            temp.outputStream().use { out ->
                out.write(header, 0, read)
                digest.update(header, 0, read)
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    if (size > MAX_ENTRY_BYTES) throw ImportFailure(NpuImportProblem.TOO_LARGE)
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                }
            }
            temp.setReadOnly()
            val result = Staged(name, temp, size, digest.digest().toHex())
            staged.put(name, result)?.discard() // gleicher Name im ZIP: der letzte Eintrag gewinnt
            done = true
            return result
        } finally {
            if (!done) {
                temp.setWritable(true)
                temp.delete()
            }
        }
    }

    /** Legt die Datei an ihren Platz. rename ersetzt eine vorhandene Datei atomar; nur wenn das scheitert, wird erst gelöscht. */
    private fun commit(staged: Staged): NpuLibrary {
        val target = File(dir, staged.name)
        if (target.canonicalFile.parentFile != dir.canonicalFile) throw ImportFailure(NpuImportProblem.UNSAFE_ZIP_ENTRY)
        if (!staged.temp.renameTo(target)) {
            target.setWritable(true)
            target.delete()
            if (!staged.temp.renameTo(target)) throw ImportFailure(NpuImportProblem.READ_FAILED)
        }
        return NpuLibrary(staged.name, staged.size, staged.sha256)
    }

    /** Löscht alle Bibliotheken (auch schreibgeschützte); der Ordner bleibt. */
    fun removeAll() {
        dir.listFiles().orEmpty().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    /** Hash über alle Namen und SHA-256-Werte, `null` ohne Bibliotheken. Ändert sich mit jedem Austausch. */
    fun fingerprint(): String? = fingerprintOf(list())

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { it.copyTo(DigestSink(digest)) }
        return digest.digest().toHex()
    }

    private class DigestSink(private val digest: MessageDigest) : OutputStream() {
        override fun write(b: Int) = digest.update(b.toByte())
        override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
    }

    companion object {
        /** Fingerabdruck einer schon gelesenen Liste (ohne die Dateien noch einmal zu hashen); `null` ohne Bibliotheken. */
        fun fingerprintOf(libs: List<NpuLibrary>): String? {
            if (libs.isEmpty()) return null
            val text = libs.joinToString("\n") { "${it.name}:${it.sha256}" }
            return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHex()
        }

        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

        private const val HEADER_BYTES = 20
        private const val BUFFER_BYTES = 64 * 1024
        private const val MAX_ENTRY_BYTES = 512L * 1024 * 1024
    }
}
