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
)

/** Zustand ohne Profil und ohne Optimierung. */
fun noProfileStatus() = ProfileStatus(
    source = ProfileSource.NONE,
    deviceName = null,
    measuredOn = null,
    optimizing = null,
    lastResult = null,
    engineOutdated = false,
    lastProblem = null,
)

/** Meldung nach einer Aktion auf der Karte „NPU-Bibliotheken“. Die Oberfläche macht daraus den Text. */
sealed interface NpuMessage {
    /** [count] = Bibliotheken im Ordner nach der Übernahme. */
    data class Added(val count: Int) : NpuMessage
    data class Rejected(val problem: NpuImportProblem) : NpuMessage
    data object Removed : NpuMessage

    /** Lesen oder Löschen der Bibliotheken scheiterte (Einzelheiten im Protokoll). */
    data object Failed : NpuMessage
}

/** Kleine Merkzettel der Diagnose. */
interface DiagnosisPrefs {
    /** Der Warnhinweis vor dem ersten Hinzufügen von NPU-Bibliotheken wurde bestätigt. */
    var npuWarningAccepted: Boolean

    /**
     * Fingerabdruck der NPU-Bibliotheken zum Zeitpunkt der letzten erfolgreichen Optimierung (vom Koordinator gesetzt);
     * `""` = ohne Bibliotheken, `null` = noch nichts gemerkt.
     */
    var recordedFingerprint: String?
}

class MemoryDiagnosisPrefs : DiagnosisPrefs {
    override var npuWarningAccepted = false
    override var recordedFingerprint: String? = null
}

/** Ob [candidate] die gewählte Einstellung [choice] ist (bei der CPU zählt auch die Thread-Zahl). */
fun isWinner(candidate: CandidateResult, choice: EngineChoice?): Boolean =
    choice != null && candidate.accelerator == choice.accelerator &&
        (candidate.accelerator != Accelerator.CPU || candidate.cpuThreads == choice.cpuThreads)

/**
 * Zustand der Diagnose: Test-Chat, Engine-Optimierung und NPU-Bibliotheken. Lebt im ViewModel,
 * damit eine Antwort einen Tab-Wechsel übersteht. Alles, was Dateien liest oder hasht, läuft auf [io].
 */
class DiagnosisViewModel(
    private val ask: (String) -> Flow<TestChatEvent>,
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
    private val mutableTestChat = MutableStateFlow(TestChatUiState())
    val testChat: StateFlow<TestChatUiState> = mutableTestChat.asStateFlow()
    private var job: Job? = null

    /** Zustand der Optimierung: geltendes Profil, Fortschritt, letzte Messung und letztes Problem. */
    val optimization: StateFlow<ProfileStatus> = profile

    /** Starten ist möglich, wenn keine Optimierung läuft und der Serverstart nicht von einer blockiert wurde. */
    val canStartOptimization: StateFlow<Boolean> =
        combine(profile, serverStatus) { p, s -> p.optimizing == null && s !is ServerStatus.BlockedByOptimization }
            .stateIn(viewModelScope, SharingStarted.Eagerly, profile.value.optimizing == null && serverStatus.value !is ServerStatus.BlockedByOptimization)

    fun startOptimization() {
        if (canStartOptimization.value) startOptimization.invoke()
    }

    fun cancelOptimization() = cancelOptimization.invoke()

    private val mutableExportFailed = MutableStateFlow(false)

    /** Der Export lieferte keine Datei. */
    val exportFailed: StateFlow<Boolean> = mutableExportFailed.asStateFlow()

    /** Schreibt das lokale Profil und übergibt die Datei an [onReady] (auf dem Hauptthread). */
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

    /** Die Bibliotheken haben sich seit der letzten erfolgreichen Optimierung geändert: neu messen empfohlen. */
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

    /** Übernimmt eine Datei (`.so` oder ZIP). Es startet nie eine Messung. */
    fun importNpu(name: String, open: () -> InputStream?) = importNpu(listOf(name to open))

    /** Übernimmt mehrere Dateien; gemeldet wird die erste Ablehnung, sonst die Zahl der Bibliotheken. */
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
                log.log(ServerLog.Level.WARN, "NPU-Bibliotheken nicht entfernt", e)
                false
            }
            val refreshed = refreshNpu()
            mutableNpuMessage.value = if (removed && refreshed) NpuMessage.Removed else NpuMessage.Failed
        }
    }

    /**
     * Liest die Liste einmal (blockierend, deshalb auf [io]), leitet den Fingerabdruck daraus ab und vergleicht ihn
     * mit dem vom Koordinator gemerkten Stand. Ein Lesefehler lässt den alten Stand stehen. `false` bei Fehler.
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
        log.log(ServerLog.Level.WARN, "NPU-Bibliotheken nicht lesbar", e)
        false
    }

    init {
        viewModelScope.launch {
            // Einmal sofort lesen, auch wenn gerade eine Optimierung läuft; danach nach jedem Laufende.
            if (!refreshNpu()) mutableNpuMessage.value = NpuMessage.Failed
            var wasRunning = profile.value.optimizing != null
            profile.collect { status ->
                val running = status.optimizing != null
                // Der Koordinator merkt den Fingerabdruck vor dem Ende des Laufs; hier wird nur neu verglichen.
                if (wasRunning && !running) refreshNpu()
                wasRunning = running
            }
        }
    }

    fun setPrompt(text: String) = mutableTestChat.update { it.copy(prompt = text) }

    fun send() {
        val prompt = mutableTestChat.value.prompt.trim()
        if (prompt.isEmpty() || mutableTestChat.value.running) return
        mutableTestChat.update { it.copy(answer = "", metrics = null, error = null, running = true) }
        // LAZY: erst `job` setzen, dann starten. Sonst kann ein sofort fertiger Job sich selbst nicht erkennen.
        val next = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                ask(prompt).collect { event ->
                    when (event) {
                        is TestChatEvent.Text -> mutableTestChat.update { it.copy(answer = it.answer + event.delta) }
                        is TestChatEvent.Finished -> {
                            mutableTestChat.update { it.copy(metrics = event.metrics) }
                            log.log(ServerLog.Level.INFO, describe(event.metrics), null)
                        }
                        is TestChatEvent.Failed -> {
                            mutableTestChat.update { it.copy(error = event) }
                            log.log(ServerLog.Level.WARN, "Test-Chat fehlgeschlagen: ${event.code} ${event.message}".trim(), null)
                        }
                    }
                }
            } finally {
                // Eine abgebrochene Antwort kann später enden; dann gehört der Zustand schon der nächsten.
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
        append("Test-Chat: HTTP ${m.httpStatus}")
        m.completionTokens?.let { append(", $it Token") }
        m.tokensPerSecond?.let { append(", ${String.format(Locale.ROOT, "%.1f", it)} Token/s") }
        m.firstTokenMs?.let { append(", erstes Token nach $it ms") }
    }
}
