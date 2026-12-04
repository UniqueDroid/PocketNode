package com.pocketnode.server.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.diagnosis.TestChatEvent
import com.pocketnode.server.diagnosis.TestChatMetrics
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.profile.CandidateResult
import com.pocketnode.server.profile.EngineChoice
import com.pocketnode.server.profile.NpuImport
import com.pocketnode.server.profile.NpuImportProblem
import com.pocketnode.server.profile.NpuLibrary
import com.pocketnode.server.profile.ProfileSource
import com.pocketnode.server.profile.ProfileStatus
import com.pocketnode.server.service.ServerStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

data class TestChatUiState(
    val prompt: String = "",
    val answer: String = "",
    val running: Boolean = false,
    val metrics: TestChatMetrics? = null,
    val error: TestChatEvent.Failed? = null,
    /** The "Test tool" switch: the request carries the sample tool. */
    val useTool: Boolean = false,
    /** Names of the tools the model called (and the app answered locally) during this answer. */
    val toolsCalled: List<String> = emptyList(),
    /** The answer after the tool result called a tool again; the round trip was stopped. */
    val toolLoopStopped: Boolean = false,
)

/** State without a profile and without an optimization. */
fun noProfileStatus() = ProfileStatus(
    source = ProfileSource.NONE,
    deviceName = null,
    measuredOn = null,
    optimizing = null,
    lastResult = null,
    engineOutdated = false,
    lastProblem = null,
)

/** Message after an action on the "NPU libraries" card. The UI turns it into text. */
sealed interface NpuMessage {
    /** [count] = libraries in the folder after the import. */
    data class Added(val count: Int) : NpuMessage
    data class Rejected(val problem: NpuImportProblem) : NpuMessage
    data object Removed : NpuMessage

    /** Reading or deleting the libraries failed (details in the log). */
    data object Failed : NpuMessage
}

/** Small notes of the diagnosis. */
interface DiagnosisPrefs {
    /** The warning before the first addition of NPU libraries was confirmed. */
    var npuWarningAccepted: Boolean

    /**
     * Fingerprint of the NPU libraries at the time of the last successful optimization (set by the coordinator);
     * `""` = without libraries, `null` = nothing recorded yet.
     */
    var recordedFingerprint: String?

    /** The "Test tool" switch of the test chat. */
    var testToolEnabled: Boolean
}

class MemoryDiagnosisPrefs : DiagnosisPrefs {
    override var npuWarningAccepted = false
    override var recordedFingerprint: String? = null
    override var testToolEnabled = false
}

/**
 * Whether [candidate] is the chosen setting [choice] (for the CPU the thread count counts too). With engine options
 * kept, the winner is the refinement row measured with exactly those options, not the plain row.
 */
fun isWinner(candidate: CandidateResult, choice: EngineChoice?): Boolean =
    choice != null && candidate.accelerator == choice.accelerator &&
        (candidate.accelerator != Accelerator.CPU || candidate.cpuThreads == choice.cpuThreads) &&
        candidate.options == choice.options

/**
 * State of the diagnosis: test chat, engine optimization and NPU libraries. Lives in the ViewModel
 * so that an answer survives a tab switch. Everything that reads or hashes files runs on [io].
 */
class DiagnosisViewModel(
    private val ask: (String) -> Flow<TestChatEvent>,
    /** Like [ask], but with the sample tool; defaults to [ask]. */
    private val askWithTool: (String) -> Flow<TestChatEvent> = ask,
    private val log: ServerLog,
    profile: StateFlow<ProfileStatus> = MutableStateFlow(noProfileStatus()),
    serverStatus: StateFlow<ServerStatus> = MutableStateFlow(ServerStatus.Stopped),
    private val startOptimization: () -> Unit = {},
    private val cancelOptimization: () -> Unit = {},
    private val exportFile: () -> File? = { null },
    private val listNpu: () -> List<NpuLibrary> = { emptyList() },
    private val importNpuFile: (String, InputStream) -> NpuImport = { _, _ -> NpuImport.Rejected(NpuImportProblem.READ_FAILED) },
    private val removeAllNpu: () -> Unit = {},
    private val npuFingerprint: (List<NpuLibrary>) -> String? = { null },
    private val prefs: DiagnosisPrefs = MemoryDiagnosisPrefs(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val mutableTestChat = MutableStateFlow(TestChatUiState(useTool = prefs.testToolEnabled))
    val testChat: StateFlow<TestChatUiState> = mutableTestChat.asStateFlow()
    private var job: Job? = null

    /** State of the optimization: applicable profile, progress, last measurement and last problem. */
    val optimization: StateFlow<ProfileStatus> = profile

    /** Starting is possible if no optimization is running and the server start was not blocked by one. */
    val canStartOptimization: StateFlow<Boolean> =
        combine(profile, serverStatus) { p, s -> p.optimizing == null && s !is ServerStatus.BlockedByOptimization }
            .stateIn(viewModelScope, SharingStarted.Eagerly, profile.value.optimizing == null && serverStatus.value !is ServerStatus.BlockedByOptimization)

    fun startOptimization() {
        if (canStartOptimization.value) startOptimization.invoke()
    }

    fun cancelOptimization() = cancelOptimization.invoke()

    private val mutableExportFailed = MutableStateFlow(false)

    /** The export yielded no file. */
    val exportFailed: StateFlow<Boolean> = mutableExportFailed.asStateFlow()

    /** Writes the local profile and hands the file to [onReady] (on the main thread). */
    fun exportProfile(onReady: (File) -> Unit) {
        viewModelScope.launch {
            val file = withContext(io) { runCatching { exportFile() }.getOrNull() }
            mutableExportFailed.value = file == null
            if (file != null) onReady(file)
        }
    }

    private val npuLock = Mutex()
    private val mutableNpuLibraries = MutableStateFlow<List<NpuLibrary>>(emptyList())
    val npuLibraries: StateFlow<List<NpuLibrary>> = mutableNpuLibraries.asStateFlow()
    private val mutableNpuChanged = MutableStateFlow(false)

    /** The libraries changed since the last successful optimization: measuring again is recommended. */
    val npuChanged: StateFlow<Boolean> = mutableNpuChanged.asStateFlow()
    private val mutableNpuMessage = MutableStateFlow<NpuMessage?>(null)
    val npuMessage: StateFlow<NpuMessage?> = mutableNpuMessage.asStateFlow()
    private val mutableWarningAccepted = MutableStateFlow(prefs.npuWarningAccepted)
    val npuWarningAccepted: StateFlow<Boolean> = mutableWarningAccepted.asStateFlow()

    fun acceptNpuWarning() {
        prefs.npuWarningAccepted = true
        mutableWarningAccepted.value = true
    }

    fun dismissNpuMessage() {
        mutableNpuMessage.value = null
    }

    /** Imports one file (`.so` or ZIP). It never starts a measurement. */
    fun importNpu(name: String, open: () -> InputStream?) = importNpu(listOf(name to open))

    /** Imports several files; the first rejection is reported, otherwise the number of libraries. */
    fun importNpu(files: List<Pair<String, () -> InputStream?>>) {
        viewModelScope.launch {
            val results = withContext(io) {
                npuLock.withLock {
                    files.map { (name, open) ->
                        try {
                            open()?.use { importNpuFile(name, it) } ?: NpuImport.Rejected(NpuImportProblem.READ_FAILED)
                        } catch (e: IOException) {
                            NpuImport.Rejected(NpuImportProblem.READ_FAILED)
                        } catch (e: SecurityException) {
                            NpuImport.Rejected(NpuImportProblem.READ_FAILED)
                        }
                    }
                }
            }
            val rejected = results.filterIsInstance<NpuImport.Rejected>().firstOrNull()
            val refreshed = refreshNpu()
            mutableNpuMessage.value = rejected?.let { NpuMessage.Rejected(it.problem) }
                ?: if (refreshed) NpuMessage.Added(mutableNpuLibraries.value.size) else NpuMessage.Failed
        }
    }

    fun removeNpu() {
        viewModelScope.launch {
            val removed = try {
                withContext(io) { npuLock.withLock { removeAllNpu() } }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.log(ServerLog.Level.WARN, "NPU libraries not removed", e)
                false
            }
            val refreshed = refreshNpu()
            mutableNpuMessage.value = if (removed && refreshed) NpuMessage.Removed else NpuMessage.Failed
        }
    }

    /**
     * Reads the list once (blocking, hence on [io]), derives the fingerprint from it and compares it
     * with the state recorded by the coordinator. A read error leaves the old state in place. `false` on error.
     */
    private suspend fun refreshNpu(): Boolean = try {
        val (libraries, changed) = withContext(io) {
            npuLock.withLock {
                val libraries = listNpu()
                val current = npuFingerprint(libraries).orEmpty()
                val recorded = prefs.recordedFingerprint
                libraries to (recorded != null && recorded != current)
            }
        }
        mutableNpuLibraries.value = libraries
        mutableNpuChanged.value = changed
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.log(ServerLog.Level.WARN, "NPU libraries not readable", e)
        false
    }

    init {
        viewModelScope.launch {
            // Read once immediately, even if an optimization is running; afterwards after every run end.
            if (!refreshNpu()) mutableNpuMessage.value = NpuMessage.Failed
            var wasRunning = profile.value.optimizing != null
            profile.collect { status ->
                val running = status.optimizing != null
                // The coordinator records the fingerprint before the run ends; here only the comparison is redone.
                if (wasRunning && !running) refreshNpu()
                wasRunning = running
            }
        }
    }

    fun setPrompt(text: String) = mutableTestChat.update { it.copy(prompt = text) }

    fun setUseTool(enabled: Boolean) {
        prefs.testToolEnabled = enabled
        mutableTestChat.update { it.copy(useTool = enabled) }
    }

    fun send() {
        val prompt = mutableTestChat.value.prompt.trim()
        if (prompt.isEmpty() || mutableTestChat.value.running) return
        val withTool = mutableTestChat.value.useTool
        mutableTestChat.update {
            it.copy(answer = "", metrics = null, error = null, running = true, toolsCalled = emptyList(), toolLoopStopped = false)
        }
        // LAZY: set `job` first, then start. Otherwise an immediately finished job cannot recognize itself.
        val next = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                (if (withTool) askWithTool(prompt) else ask(prompt)).collect { event ->
                    when (event) {
                        is TestChatEvent.Text -> mutableTestChat.update { it.copy(answer = it.answer + event.delta) }
                        is TestChatEvent.ToolCalled -> mutableTestChat.update { it.copy(toolsCalled = it.toolsCalled + event.name) }
                        TestChatEvent.ToolLoopStopped -> mutableTestChat.update { it.copy(toolLoopStopped = true) }
                        is TestChatEvent.Finished -> {
                            mutableTestChat.update { it.copy(metrics = event.metrics) }
                            log.log(ServerLog.Level.INFO, describe(event.metrics), null)
                        }
                        is TestChatEvent.Failed -> {
                            mutableTestChat.update { it.copy(error = event) }
                            log.log(ServerLog.Level.WARN, "Test chat failed: ${event.code} ${event.message}".trim(), null)
                        }
                    }
                }
            } finally {
                // A cancelled answer may end later; the state then already belongs to the next one.
                if (job === self) mutableTestChat.update { it.copy(running = false) }
            }
        }
        job = next
        next.start()
    }

    fun stop() {
        job?.cancel()
        job = null
        mutableTestChat.update { it.copy(running = false) }
    }

    private fun describe(m: TestChatMetrics): String = buildString {
        append("Test chat: HTTP ${m.httpStatus}")
        m.completionTokens?.let { append(", $it tokens") }
        m.tokensPerSecond?.let { append(", ${String.format(Locale.ROOT, "%.1f", it)} tokens/s") }
        m.firstTokenMs?.let { append(", first token after $it ms") }
    }
}
