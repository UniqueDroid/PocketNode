package com.pocketnode.server.engine

import java.io.File

private const val EXTENSION = ".litertlm"

/**
 * The models in a directory: all non-empty `.litertlm` files. The directory is re-read on every call
 * so that files from `adb push` or an import appear immediately and deleted ones disappear.
 */
class DirectoryModelCatalog(private val directory: File) : ModelCatalog {
    override fun list(): List<ModelFile> =
        (directory.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(EXTENSION, ignoreCase = true) && it.length() > 0 }
            .sortedBy { it.name }
            .map { ModelFile(it.name.dropLast(EXTENSION.length), it.absolutePath, it.length()) }

    override fun find(id: String): ModelFile? {
        if (id.isEmpty() || id.contains('/') || id.contains('\\') || id.contains("..")) return null
        return list().firstOrNull { it.id == id }
    }
}
