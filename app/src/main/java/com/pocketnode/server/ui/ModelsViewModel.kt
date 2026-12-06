package com.pocketnode.server.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pocketnode.server.engine.EngineError
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.EngineState
import com.pocketnode.server.engine.ModelCapabilities
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.ModelSource
import com.pocketnode.server.engine.toEngineError
import com.pocketnode.server.models.DownloadProgress
import com.pocketnode.server.models.DownloadResult
import com.pocketnode.server.models.DownloadStatus
import com.pocketnode.server.models.FailureReason
import com.pocketnode.server.models.FileNotReadableException
import com.pocketnode.server.models.ModelImporter
import com.pocketnode.server.models.modelFileNameFromUrl
import com.pocketnode.server.service.ServerStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import com.pocketnode.server.hardware.LoadProgress
import com.pocketnode.server.hardware.loadProgressFlow
import com.pocketnode.server.hardware.loadStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import java.io.InputStream

data class ModelRow(val id: String, val sizeMb: Long, val loaded: Boolean, val loading: Boolean, val fromFolder: Boolean = false, val vision: Boolean = false)

sealed interface ModelsMessage {
    data class Imported(val id: String) : ModelsMessage
    data class NameTaken(val id: String) : ModelsMessage
    data class ImportFailed(val reason: FailureReason) : ModelsMessage
    data class DeleteLoaded(val id: String) : ModelsMessage
    /** [error] is typed so the screen can localize it; other failures carry code `load_failed` and the raw message. */
    data class LoadFailed(val id: String, val error: EngineError) : ModelsMessage
    data object ServerStopped : ModelsMessage
    data class DownloadStarted(val id: String) : ModelsMessage
    data class DownloadRejected(val reason: FailureReason) : ModelsMessage
    data class Downloaded(val id: String) : ModelsMessage
    data class DownloadFailed(val id: String, val reason: FailureReason?) : ModelsMessage
}

/** The message is a refusal for lack of memory: the screen offers to load the model anyway. */
fun loadAnywayOffered(message: ModelsMessage): Boolean =
    message is ModelsMessage.LoadFailed && message.error.code == "insufficient_memory"

data class ModelsUiState(
    val models: List<ModelRow> = emptyList(),
    /** MB copied so far during an import, otherwise `null`. */
    val importProgressMb: Long? = null,
    val message: ModelsMessage? = null,
    /** Running downloads, model ID → progress. */
    val downloads: Map<String, DownloadProgress> = emptyMap(),
)

private const val MB = 1024L * 1024L

fun modelRows(files: List<ModelFile>, engine: EngineState?, vision: Set<String> = emptySet()): List<ModelRow> = files.map {
    ModelRow(
        it.id, it.sizeBytes / MB, loaded = engine?.loaded?.id == it.id, loading = engine?.loading == it.id,
        fromFolder = it.source == ModelSource.FOLDER, vision = it.id in vision,
    )
}

class ModelsViewModel(
    private val catalog: ModelCatalog,
    private val importer: ModelImporter,
    private val status: StateFlow<ServerStatus>,
    /** Loads a model; the flag skips the memory check ("load anyway"). */
    private val loadModel: suspend (id: String, force: Boolean) -> Unit,
    /** File accesses run here, never on the main thread. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val startDownload: (url: String, hfToken: String?) -> DownloadResult = { _, _ -> DownloadResult.Rejected(FailureReason.Raw("")) },
    private val downloads: StateFlow<Map<String, DownloadProgress>> = MutableStateFlow(emptyMap()),
    private val pollDownloads: () -> Unit = {},
    private val dismissDownload: (String) -> Unit = {},
    private val cancelDownload: (String) -> Unit = {},
    /** What a model file can do; read on [io] (the first read of a file opens it). */
    private val capabilities: (ModelFile) -> ModelCapabilities = { ModelCapabilities() },
    /** Emits when the model folder setting changes; the list is reloaded then. */
    private val modelFolder: Flow<String?> = emptyFlow(),
    /** Process RSS in bytes; `null` when unreadable. Sampled only while a model loads and the UI collects [loadProgress]. */
    readRss: () -> Long? = { null },
    /** Context for the RSS reads; tests pass `EmptyCoroutineContext`. */
    sampleContext: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ModelsUiState())
    val state: StateFlow<ModelsUiState> = mutableState.asStateFlow()

    /** RAM progress of the running model load (shown under the loading row); `null` when nothing loads. */
    val loadProgress: StateFlow<LoadProgress?> = loadProgressFlow(
        status.map { (it as? ServerStatus.Running)?.engine?.loadStart() },
        readRss,
        context = sampleContext,
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(0, 0), null)

    init {
        viewModelScope.launch { status.collect { reload() } }
        viewModelScope.launch { downloads.collect { onDownloads(it) } }
        viewModelScope.launch { modelFolder.collect { reload() } }
    }

    /** Checks the URL itself so that a wrong input gives a message immediately. */
    fun download(url: String, hfToken: String?) {
        if (modelFileNameFromUrl(url) == null) {
            mutableState.update { it.copy(message = ModelsMessage.DownloadRejected(FailureReason.OnlyHttpsModelLinks)) }
            return
        }
        val message = when (val result = startDownload(url, hfToken)) {
            is DownloadResult.Started -> ModelsMessage.DownloadStarted(result.id)
            is DownloadResult.NameTaken -> ModelsMessage.NameTaken(result.id)
            is DownloadResult.Rejected -> ModelsMessage.DownloadRejected(result.reason)
        }
        mutableState.update { it.copy(message = message) }
    }

    fun cancelDownload(id: String) = cancelDownload.invoke(id)

    /** Call regularly while the models screen is visible. */
    fun pollDownloads(): Job = viewModelScope.launch { withContext(io) { pollDownloads.invoke() } }

    private suspend fun onDownloads(all: Map<String, DownloadProgress>) {
        mutableState.update { it.copy(downloads = all.filterValues { p -> p.status == DownloadStatus.RUNNING }) }
        val finished = all.filterValues { it.status != DownloadStatus.RUNNING }
        if (finished.isEmpty()) return
        finished.forEach { (id, p) ->
            val message = when (p.status) {
                DownloadStatus.DONE -> ModelsMessage.Downloaded(id)
                DownloadStatus.NAME_TAKEN -> ModelsMessage.NameTaken(id)
                else -> ModelsMessage.DownloadFailed(id, p.reason)
            }
            mutableState.update { it.copy(message = message) }
            dismissDownload(id)
        }
        reload()
    }

    fun refresh(): Job = viewModelScope.launch { reload() }

    private suspend fun reload() {
        val (files, vision) = withContext(io) {
            val listed = catalog.list()
            listed to listed.filter { capabilities(it).vision }.mapTo(HashSet()) { it.id }
        }
        val engine = (status.value as? ServerStatus.Running)?.engine
        mutableState.update { it.copy(models = modelRows(files, engine, vision)) }
    }

    fun import(displayName: String, open: () -> InputStream): Job = viewModelScope.launch {
        mutableState.update { it.copy(importProgressMb = 0, message = null) }
        val result = try {
            importer.import(displayName, open()) { copied -> mutableState.update { s -> s.copy(importProgressMb = copied / MB) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // e.g. SecurityException if access to the file was revoked
            ModelImporter.Result.Failed(
                if (e is FileNotReadableException) FailureReason.FileNotReadable else FailureReason.Raw(e.message ?: e::class.simpleName.orEmpty()),
            )
        }
        val message = when (result) {
            is ModelImporter.Result.Imported -> ModelsMessage.Imported(result.id)
            is ModelImporter.Result.NameTaken -> ModelsMessage.NameTaken(result.id)
            is ModelImporter.Result.Failed -> ModelsMessage.ImportFailed(result.reason)
        }
        mutableState.update { it.copy(importProgressMb = null, message = message) }
        reload()
    }

    fun delete(id: String) {
        // Files in the model folder belong to the user; the app never deletes them.
        if (mutableState.value.models.firstOrNull { it.id == id }?.fromFolder == true) return
        val engine = (status.value as? ServerStatus.Running)?.engine
        if (engine?.loaded?.id == id || engine?.loading == id) {
            mutableState.update { it.copy(message = ModelsMessage.DeleteLoaded(id)) }
            return
        }
        importer.delete(id)
        refresh()
    }

    fun load(id: String) = load(id, force = false)

    /** Repeats a load refused for lack of memory, skipping the memory check. The load may still fail. */
    fun loadAnyway(id: String) {
        mutableState.update { it.copy(message = null) }
        load(id, force = true)
    }

    private fun load(id: String, force: Boolean) {
        if (status.value !is ServerStatus.Running) {
            mutableState.update { it.copy(message = ModelsMessage.ServerStopped) }
            return
        }
        viewModelScope.launch {
            runCatching { loadModel(id, force) }
                .onFailure { e ->
                    val error = (e as? EngineException)?.toEngineError() ?: EngineError("load_failed", e.message.orEmpty())
                    mutableState.update { it.copy(message = ModelsMessage.LoadFailed(id, error)) }
                }
        }
    }

    fun dismissMessage() = mutableState.update { it.copy(message = null) }
}
