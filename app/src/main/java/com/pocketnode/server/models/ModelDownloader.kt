package com.pocketnode.server.models

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

sealed interface DownloadResult {
    data class Started(val id: String) : DownloadResult
    data class NameTaken(val id: String) : DownloadResult
    data class Rejected(val reason: FailureReason) : DownloadResult
}

enum class DownloadStatus { RUNNING, DONE, NAME_TAKEN, FAILED }

/** What happens to a download that an earlier app process started. */
enum class AdoptAction { FINISH, RESUME, DROP }

fun adoptAction(status: Int): AdoptAction = when (status) {
    DownloadManager.STATUS_SUCCESSFUL -> AdoptAction.FINISH
    DownloadManager.STATUS_FAILED -> AdoptAction.DROP
    else -> AdoptAction.RESUME
}

/** Model ID from `<id>.litertlm.part`, or null if the name does not match. */
fun modelIdFromPartName(name: String): String? {
    val suffix = "$MODEL_EXTENSION$PART_SUFFIX"
    if (!name.endsWith(suffix) || sanitizeModelFileName(name) != name) return null
    return name.dropLast(suffix.length).takeIf { it.isNotEmpty() }
}

/** [totalBytes] is −1 as long as the server has not stated the size. */
data class DownloadProgress(val bytes: Long, val totalBytes: Long, val status: DownloadStatus, val reason: FailureReason? = null)

/**
 * Downloads models through the system DownloadManager to `<id>.litertlm.part` and renames only
 * after completion. The app does not store the Hugging Face token; it goes only as a header to the DownloadManager.
 */
class ModelDownloader(context: Context, private val modelsDir: File) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(DownloadManager::class.java)
    /** DownloadManager ID → model ID. Restored from the DownloadManager after a process restart. */
    private val active = mutableMapOf<Long, String>()
    private val mutableProgress = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    val progress: StateFlow<Map<String, DownloadProgress>> = mutableProgress.asStateFlow()

    init {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val downloadId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                finish(downloadId)
            }
        }
        // The broadcast comes from the system download provider, i.e. from outside the app.
        ContextCompat.registerReceiver(
            appContext, receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED,
        )
        adoptEarlierDownloads()
    }

    /** Partial files that belong to running downloads. The ModelImporter leaves them alone when cleaning up. */
    @Synchronized
    fun ownedPartNames(): Set<String> = active.values.map { "$it$MODEL_EXTENSION$PART_SUFFIX" }.toSet()

    /**
     * The DownloadManager keeps downloading even if Android kills the app process. At startup,
     * finished downloads are adopted, running ones are tracked again and failed ones are removed.
     */
    @Synchronized
    private fun adoptEarlierDownloads() {
        val rows = runCatching { queryAll() }.getOrDefault(emptyList())
        rows.forEach { (downloadId, title) ->
            val id = modelIdFromPartName("$title$PART_SUFFIX") ?: return@forEach
            active[downloadId] = id
            when (adoptAction(query(downloadId)?.status ?: DownloadManager.STATUS_FAILED)) {
                AdoptAction.FINISH -> finish(downloadId)
                AdoptAction.RESUME -> mutableProgress.update { it + (id to DownloadProgress(0, -1, DownloadStatus.RUNNING)) }
                AdoptAction.DROP -> fail(downloadId, id, FailureReason.DownloadCancelled)
            }
        }
    }

    /** Cancels a running download and deletes the partial file. */
    @Synchronized
    fun cancel(id: String) {
        val downloadId = active.entries.firstOrNull { it.value == id }?.key ?: return
        active.remove(downloadId)
        manager.remove(downloadId)
        File(modelsDir, "$id$MODEL_EXTENSION$PART_SUFFIX").delete()
        mutableProgress.update { it - id }
    }

    @Synchronized
    fun start(url: String, hfToken: String?): DownloadResult {
        val name = modelFileNameFromUrl(url) ?: return DownloadResult.Rejected(FailureReason.OnlyHttpsModelLinks)
        val id = name.dropLast(MODEL_EXTENSION.length)
        if (File(modelsDir, name).exists()) return DownloadResult.NameTaken(id)
        if (id in active.values) return DownloadResult.Rejected(FailureReason.DownloadAlreadyRunning(id))
        modelsDir.mkdirs()
        if (!hasSpaceFor(0, modelsDir.usableSpace)) return DownloadResult.Rejected(FailureReason.LowStorage)
        val part = File(modelsDir, "$name$PART_SUFFIX").apply { delete() }
        val request = DownloadManager.Request(normalizeModelUrl(url).toUri())
            .setTitle(name)
            .setDestinationUri(Uri.fromFile(part))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .apply { hfToken?.trim()?.takeIf { it.isNotEmpty() }?.let { addRequestHeader("Authorization", "Bearer $it") } }
        active[manager.enqueue(request)] = id
        mutableProgress.update { it + (id to DownloadProgress(0, -1, DownloadStatus.RUNNING)) }
        return DownloadResult.Started(id)
    }

    /** Queries the progress of running downloads. Aborts if the announced size no longer fits. */
    @Synchronized
    fun poll() {
        active.toMap().forEach { (downloadId, id) ->
            val row = query(downloadId) ?: return@forEach
            if (row.status == DownloadManager.STATUS_SUCCESSFUL || row.status == DownloadManager.STATUS_FAILED) {
                finish(downloadId)
                return@forEach
            }
            if (row.total > 0 && !hasSpaceFor(row.total - row.bytes, modelsDir.usableSpace)) {
                fail(downloadId, id, FailureReason.InsufficientStorage(row.total / MIB))
                return@forEach
            }
            mutableProgress.update { it + (id to DownloadProgress(row.bytes, row.total, DownloadStatus.RUNNING)) }
        }
    }

    /** Removes finished entries from the display. */
    fun dismiss(id: String) = mutableProgress.update { it - id }

    @Synchronized
    private fun finish(downloadId: Long) {
        val id = active[downloadId] ?: return
        val row = query(downloadId)
        if (row?.status != DownloadManager.STATUS_SUCCESSFUL) {
            fail(downloadId, id, row?.reason?.let { FailureReason.DownloadError(it) } ?: FailureReason.DownloadCancelled)
            return
        }
        active.remove(downloadId)
        val name = "$id$MODEL_EXTENSION"
        val part = File(modelsDir, "$name$PART_SUFFIX")
        val target = File(modelsDir, name)
        // Remove finished entries; remove() also deletes the file on success, hence only after the rename.
        val isHtml = part.isFile && looksLikeHtml(part.inputStream().use { input -> ByteArray(HEAD_BYTES).let { it.copyOf(input.read(it).coerceAtLeast(0)) } })
        val (status, reason) = when {
            !part.isFile -> DownloadStatus.FAILED to FailureReason.DownloadFileMissing
            isHtml -> DownloadStatus.FAILED.also { part.delete() } to FailureReason.LinkIsWebPage
            target.exists() -> DownloadStatus.NAME_TAKEN.also { part.delete() } to null
            part.renameTo(target) -> DownloadStatus.DONE to null
            else -> DownloadStatus.FAILED.also { part.delete() } to FailureReason.DownloadRenameFailed
        }
        manager.remove(downloadId)
        mutableProgress.update { it + (id to DownloadProgress(row.bytes, row.total, status, reason)) }
    }

    private fun fail(downloadId: Long, id: String, reason: FailureReason) {
        active.remove(downloadId)
        manager.remove(downloadId) // also deletes the DownloadManager's partial file
        File(modelsDir, "$id$MODEL_EXTENSION$PART_SUFFIX").delete()
        mutableProgress.update { it + (id to DownloadProgress(0, -1, DownloadStatus.FAILED, reason)) }
    }

    /** All downloads of this app: ID and title (the file name `<id>.litertlm`). */
    private fun queryAll(): List<Pair<Long, String>> =
        manager.query(DownloadManager.Query())?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)) to c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)).orEmpty())
                }
            }
        }.orEmpty()

    private data class Row(val status: Int, val bytes: Long, val total: Long, val reason: Int)

    private fun query(downloadId: Long): Row? =
        manager.query(DownloadManager.Query().setFilterById(downloadId))?.use { c ->
            if (!c.moveToFirst()) return@use null
            Row(
                status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                bytes = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)),
            )
        }

    private companion object {
        const val MIB = 1024L * 1024
        const val HEAD_BYTES = 64
    }
}
