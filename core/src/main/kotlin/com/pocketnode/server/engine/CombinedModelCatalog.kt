package com.pocketnode.server.engine

import java.io.File

/**
 * The app's own models plus the models of an optional external folder. App models come first; the
 * folder's models follow, marked [ModelSource.FOLDER]. [folder] is read on every [list]/[find] because
 * the chosen folder can change at runtime. A `null` result, a missing or unreadable directory, or a
 * [folder] lambda that throws (e.g. a SecurityException after access was revoked) contributes nothing;
 * the catalog never fails because of the folder.
 *
 * If a folder model has the same id as an app model, the app model wins and the folder file is skipped.
 * [onDuplicate] is called for every skipped file on every [list] call that encounters it, so it may be
 * called repeatedly for the same duplicate; callers that log must de-duplicate themselves.
 */
class CombinedModelCatalog(
    private val app: ModelCatalog,
    private val folder: () -> File?,
    private val onDuplicate: (id: String, skippedPath: String) -> Unit = { _, _ -> },
) : ModelCatalog {
    override fun list(): List<ModelFile> {
        val appModels = app.list()
        val taken = appModels.mapTo(HashSet()) { it.id }
        val folderModels = folderModels().filter { model ->
            if (taken.add(model.id)) true else {
                onDuplicate(model.id, model.path)
                false
            }
        }
        return appModels + folderModels
    }

    override fun find(id: String): ModelFile? {
        if (id.isEmpty() || id.contains('/') || id.contains('\\') || id.contains("..")) return null
        return list().firstOrNull { it.id == id }
    }

    private fun folderModels(): List<ModelFile> = try {
        folder()?.let { DirectoryModelCatalog(it, ModelSource.FOLDER).list() } ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }
}
