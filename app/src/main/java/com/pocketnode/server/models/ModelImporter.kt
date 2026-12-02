package com.pocketnode.server.models

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream

private const val EXTENSION = MODEL_EXTENSION
const val PART_SUFFIX = ".part"
private const val BUFFER_BYTES = 64 * 1024

/** Copies model files into the models folder. Half-written files never end up under their final name. */
class ModelImporter(
    private val modelsDir: File,
    /** Partial files of running downloads that stay during cleanup. */
    keepParts: Set<String> = emptySet(),
) {
    init {
        // Leftovers of aborted imports and downloads, e.g. after a crash.
        modelsDir.listFiles { f -> f.isFile && f.name.endsWith("$EXTENSION$PART_SUFFIX", ignoreCase = true) && f.name !in keepParts }
            ?.forEach { it.delete() }
    }

    sealed interface Result {
        data class Imported(val id: String) : Result
        data class NameTaken(val id: String) : Result
        data class Failed(val reason: FailureReason) : Result
    }

    /**
     * Copies to `<name>.litertlm.part` and renames only after a complete copy.
     * An existing file of the same name is not overwritten. On error or cancellation
     * the partial file is deleted.
     */
    suspend fun import(displayName: String, source: InputStream, onProgress: (copiedBytes: Long) -> Unit = {}): Result =
        withContext(Dispatchers.IO) {
            val name = sanitizeModelFileName(displayName)
            if (!name.endsWith(EXTENSION, ignoreCase = true) || name.length == EXTENSION.length) {
                return@withContext Result.Failed(FailureReason.WrongExtension(EXTENSION))
            }
            val id = name.dropLast(EXTENSION.length)
            val target = File(modelsDir, "$id$EXTENSION")
            if (target.exists()) return@withContext Result.NameTaken(id)
            modelsDir.mkdirs()
            val part = File(modelsDir, "$id$EXTENSION$PART_SUFFIX")
            try {
                source.use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        var copied = 0L
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            copied += read
                            onProgress(copied)
                        }
                    }
                }
                if (target.exists()) return@withContext Result.NameTaken(id).also { part.delete() }
                if (!part.renameTo(target)) return@withContext Result.Failed(FailureReason.ImportRenameFailed).also { part.delete() }
                Result.Imported(id)
            } catch (e: CancellationException) {
                part.delete()
                throw e
            } catch (e: IOException) {
                part.delete()
                Result.Failed(e.message?.let { FailureReason.Raw(it) } ?: FailureReason.ReadError)
            } catch (e: Throwable) {
                part.delete()
                throw e
            }
        }

    /** Deletes the model [id]. Returns false if it does not exist or the id is invalid. */
    fun delete(id: String): Boolean {
        if (id.isEmpty() || id.contains('/') || id.contains('\\') || id.contains("..")) return false
        return File(modelsDir, "$id$EXTENSION").delete()
    }
}
