package com.pocketnode.server.ui

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.diagnosis.TestChatEvent
import com.pocketnode.server.diagnosis.TestChatMetrics
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosisViewModelTest {
    private val metrics = TestChatMetrics(200, "m1", 120, 2_000, 20, 10.5)
    private val asked = mutableListOf<String>()
    private val logLines = mutableListOf<Pair<ServerLog.Level, String>>()
    private var answer: () -> Flow<TestChatEvent> = { flowOf(TestChatEvent.Finished(metrics)) }

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel() = DiagnosisViewModel(
        ask = { asked += it; answer() },
        log = ServerLog { level, message, _ -> logLines += level to message },
    )

    private fun DiagnosisViewModel.ask(prompt: String) {
        setPrompt(prompt)
        send()
    }

    @Test
    fun `answer text accumulates and metrics appear`() {
        answer = { flowOf(TestChatEvent.Text("a"), TestChatEvent.Text("b"), TestChatEvent.Finished(metrics)) }
        val vm = viewModel().apply { ask("Hi") }
        val state = vm.testChat.value
        assertEquals("ab", state.answer)
        assertEquals(metrics, state.metrics)
        assertFalse(state.running)
        assertEquals(listOf("Hi"), asked)
    }

    @Test
    fun `failure keeps text and shows the error`() {
        answer = { flowOf(TestChatEvent.Text("a"), TestChatEvent.Failed("too_hot", "heiß", 503)) }
        val state = viewModel().apply { ask("Hi") }.testChat.value
        assertEquals("a", state.answer)
        assertEquals("too_hot", state.error?.code)
        assertFalse(state.running)
    }

    @Test
    fun `blank prompt sends nothing`() {
        viewModel().ask("   ")
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `new question clears the previous answer`() {
        answer = { flowOf(TestChatEvent.Text("alt"), TestChatEvent.Failed("too_hot", "heiß", 503)) }
        val vm = viewModel().apply { ask("eins") }
        answer = { flowOf(TestChatEvent.Text("neu")) }
        vm.ask("zwei")
        val state = vm.testChat.value
        assertEquals("neu", state.answer)
        assertNull(state.error)
        assertNull(state.metrics)
    }

    @Test
    fun `stop cancels the running answer`() {
        var cancelled = false
        answer = {
            flow {
                emit(TestChatEvent.Text("a"))
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        val vm = viewModel().apply { ask("Hi") }
        assertTrue(vm.testChat.value.running)
        vm.stop()
        assertFalse(vm.testChat.value.running)
        assertEquals("a", vm.testChat.value.answer)
        assertTrue(cancelled)
    }

    @Test
    fun `each test writes one log line`() {
        val vm = viewModel().apply { ask("Hi") }
        answer = { flowOf(TestChatEvent.Failed("no_model", "kein Modell", 503)) }
        vm.ask("Hi")
        assertEquals(2, logLines.size)
        assertEquals(ServerLog.Level.INFO, logLines[0].first)
        assertTrue("20 Token" in logLines[0].second && "10.5" in logLines[0].second, logLines[0].second)
        assertEquals(ServerLog.Level.WARN, logLines[1].first)
        assertTrue("no_model" in logLines[1].second, logLines[1].second)
    }

    @Test
    fun `a stopped answer that ends late does not touch the next one`() {
        val gate = CompletableDeferred<Unit>()
        answer = {
            flow {
                emit(TestChatEvent.Text("alt"))
                try { awaitCancellation() } finally { withContext(NonCancellable) { gate.await() } }
            }
        }
        val vm = viewModel().apply { ask("eins") }
        vm.stop()
        answer = { flow { emit(TestChatEvent.Text("neu")); awaitCancellation() } }
        vm.ask("zwei")
        gate.complete(Unit)
        assertTrue(vm.testChat.value.running)
        assertEquals("neu", vm.testChat.value.answer)
    }
}
