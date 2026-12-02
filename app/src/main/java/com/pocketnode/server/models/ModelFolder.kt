package com.pocketnode.server.models

/**
 * Converts the tree document id of an `ACTION_OPEN_DOCUMENT_TREE` result to an absolute path, or `null`
 * if the folder is not on the device's own storage (cloud providers, the downloads provider, `raw:` ids)
 * or the id tries to leave its volume with a `..` segment.
 *
 * `primary:<rel>` maps to `<externalRoot>/<rel>`, `<volume-id>:<rel>` (an SD card or USB volume such as
 * `1A2B-3C4D`) maps to `/storage/<volume-id>/<rel>`. Duplicate, leading and trailing slashes and `.`
 * segments are dropped. Pure: it never resolves symlinks and never touches the file system.
 */
fun treeDocumentIdToPath(documentId: String, externalRoot: String): String? {
    val colon = documentId.indexOf(':')
    if (colon <= 0) return null
    val volume = documentId.substring(0, colon)
    val segments = documentId.substring(colon + 1).split('/').filter { it.isNotEmpty() && it != "." }
    if (segments.any { it == ".." || '\u0000' in it }) return null
    val base = when {
        volume == PRIMARY_VOLUME -> externalRoot.trimEnd('/')
        VOLUME_ID.matches(volume) -> "/storage/$volume"
        else -> return null
    }
    return (listOf(base) + segments).joinToString("/")
}

/** The only provider whose tree ids [treeDocumentIdToPath] understands. */
const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

/**
 * Path for a picker result: only the system's external-storage provider is accepted (another provider
 * could use a look-alike id such as `primary:...`); anything else gives `null`.
 */
fun pickedFolderPath(authority: String?, documentId: String?, externalRoot: String): String? =
    if (authority == EXTERNAL_STORAGE_AUTHORITY && documentId != null) treeDocumentIdToPath(documentId, externalRoot) else null

/** Why the model folder contributes models or not; the Settings screen explains each state. */
enum class ModelFolderState { NONE, NO_PERMISSION, UNREADABLE, OK }

fun modelFolderState(path: String?, hasAllFilesAccess: Boolean, isReadableDir: (String) -> Boolean): ModelFolderState = when {
    path == null -> ModelFolderState.NONE
    !hasAllFilesAccess -> ModelFolderState.NO_PERMISSION
    !isReadableDir(path) -> ModelFolderState.UNREADABLE
    else -> ModelFolderState.OK
}

private const val PRIMARY_VOLUME = "primary"

/** Volume ids of removable storage: a FAT serial (`1A2B-3C4D`) or a UUID. */
private val VOLUME_ID = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}|[0-9A-Fa-f]{8}(-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}")
