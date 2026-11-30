package com.pocketnode.server.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.diagnosis.TestChatEvent
import com.pocketnode.server.diagnosis.TestChatMetrics
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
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

/** Zustand des Test-Chats. Lebt im ViewModel, damit eine Antwort einen Tab-Wechsel übersteht. */
class DiagnosisViewModel(
    private val ask: (String) -> Flow<TestChatEvent>,
    private val log: ServerLog,
) : ViewModel() {
    private val mutableTestChat = MutableStateFlow(TestChatUiState())
    val testChat: StateFlow<TestChatUiState> = mutableTestChat.asStateFlow()
    private var job: Job? = null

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
