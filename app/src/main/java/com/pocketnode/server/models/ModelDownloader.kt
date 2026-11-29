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
    data class Rejected(val reason: String) : DownloadResult
}

enum class DownloadStatus { RUNNING, DONE, NAME_TAKEN, FAILED }

/** [totalBytes] ist −1, solange der Server die Größe nicht genannt hat. */
data class DownloadProgress(val bytes: Long, val totalBytes: Long, val status: DownloadStatus, val reason: String? = null)

/**
 * Lädt Modelle über den DownloadManager des Systems nach `<id>.litertlm.part` und benennt erst
 * nach Abschluss um. Den Hugging-Face-Token speichert die App nicht; er geht nur als Header an den DownloadManager.
 */
class ModelDownloader(context: Context, private val modelsDir: File) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(DownloadManager::class.java)
    /** DownloadManager-ID → Modell-ID. Lebt nur im Speicher; nach einem Neustart räumt der ModelImporter die Teildatei weg. */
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
        // Der Broadcast kommt vom Download-Anbieter des Systems, also von außerhalb der App.
        ContextCompat.registerReceiver(
            appContext, receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED,
        )
    }

    @Synchronized
    fun start(url: String, hfToken: String?): DownloadResult {
        val name = modelFileNameFromUrl(url) ?: return DownloadResult.Rejected("Nur https-Links auf eine $MODEL_EXTENSION-Datei")
        val id = name.dropLast(MODEL_EXTENSION.length)
        if (File(modelsDir, name).exists()) return DownloadResult.NameTaken(id)
        if (id in active.values) return DownloadResult.Rejected("Download für $id läuft bereits")
        modelsDir.mkdirs()
        if (!hasSpaceFor(0, modelsDir.usableSpace)) return DownloadResult.Rejected("Weniger als 1 GB Speicher frei")
        val part = File(modelsDir, "$name$PART_SUFFIX").apply { delete() }
        val request = DownloadManager.Request(url.trim().toUri())
            .setTitle(name)
            .setDestinationUri(Uri.fromFile(part))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .apply { hfToken?.trim()?.takeIf { it.isNotEmpty() }?.let { addRequestHeader("Authorization", "Bearer $it") } }
        active[manager.enqueue(request)] = id
        mutableProgress.update { it + (id to DownloadProgress(0, -1, DownloadStatus.RUNNING)) }
        return DownloadResult.Started(id)
    }

    /** Fragt den Fortschritt laufender Downloads ab. Bricht ab, wenn die angekündigte Größe nicht mehr passt. */
    @Synchronized
    fun poll() {
        active.toMap().forEach { (downloadId, id) ->
            val row = query(downloadId) ?: return@forEach
            if (row.status == DownloadManager.STATUS_SUCCESSFUL || row.status == DownloadManager.STATUS_FAILED) {
                finish(downloadId)
                return@forEach
            }
            if (row.total > 0 && !hasSpaceFor(row.total - row.bytes, modelsDir.usableSpace)) {
                fail(downloadId, id, "Nicht genug Speicher für ${row.total / MIB} MB")
                return@forEach
            }
            mutableProgress.update { it + (id to DownloadProgress(row.bytes, row.total, DownloadStatus.RUNNING)) }
        }
    }

    /** Entfernt beendete Einträge aus der Anzeige. */
    fun dismiss(id: String) = mutableProgress.update { it - id }

    @Synchronized
    private fun finish(downloadId: Long) {
        val id = active[downloadId] ?: return
        val row = query(downloadId)
        if (row?.status != DownloadManager.STATUS_SUCCESSFUL) {
            fail(downloadId, id, row?.reason?.let { "Fehler $it" } ?: "Abgebrochen")
            return
        }
        active.remove(downloadId)
        val name = "$id$MODEL_EXTENSION"
        val part = File(modelsDir, "$name$PART_SUFFIX")
        val target = File(modelsDir, name)
        val status = when {
            target.exists() -> DownloadStatus.NAME_TAKEN.also { part.delete() }
            part.renameTo(target) -> DownloadStatus.DONE
            else -> DownloadStatus.FAILED.also { part.delete() }
        }
        mutableProgress.update { it + (id to DownloadProgress(row.bytes, row.total, status)) }
    }

    private fun fail(downloadId: Long, id: String, reason: String) {
        active.remove(downloadId)
        manager.remove(downloadId) // löscht auch die Teildatei des DownloadManagers
        File(modelsDir, "$id$MODEL_EXTENSION$PART_SUFFIX").delete()
        mutableProgress.update { it + (id to DownloadProgress(0, -1, DownloadStatus.FAILED, reason)) }
    }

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
    }
}
