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
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.profile.Candidate
import com.pocketnode.server.profile.CandidateOutcome
import com.pocketnode.server.profile.CandidateResult
import com.pocketnode.server.profile.EngineChoice
import com.pocketnode.server.profile.ModelMeasurement
import com.pocketnode.server.profile.NpuImport
import com.pocketnode.server.profile.NpuImportProblem
import com.pocketnode.server.profile.NpuLibrary
import com.pocketnode.server.profile.OptimizationProblem
import com.pocketnode.server.profile.OptimizationProgress
import com.pocketnode.server.profile.ProfileSource
import com.pocketnode.server.service.ServerStatus
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.ByteArrayInputStream
import java.io.File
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
        // No real IO thread: the init refresh would otherwise continue after resetMain and hit the next test.
        io = io,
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
        answer = { flowOf(TestChatEvent.Text("a"), TestChatEvent.Failed("too_hot", "hot", 503)) }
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
        answer = { flowOf(TestChatEvent.Text("old"), TestChatEvent.Failed("too_hot", "hot", 503)) }
        val vm = viewModel().apply { ask("one") }
        answer = { flowOf(TestChatEvent.Text("new")) }
        vm.ask("two")
        val state = vm.testChat.value
        assertEquals("new", state.answer)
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
        answer = { flowOf(TestChatEvent.Failed("no_model", "no model", 503)) }
        vm.ask("Hi")
        assertEquals(2, logLines.size)
        assertEquals(ServerLog.Level.INFO, logLines[0].first)
        assertTrue("20 tokens" in logLines[0].second && "10.5" in logLines[0].second, logLines[0].second)
        assertEquals(ServerLog.Level.WARN, logLines[1].first)
        assertTrue("no_model" in logLines[1].second, logLines[1].second)
    }

    @Test
    fun `a stopped answer that ends late does not touch the next one`() {
        val gate = CompletableDeferred<Unit>()
        answer = {
            flow {
                emit(TestChatEvent.Text("old"))
                try { awaitCancellation() } finally { withContext(NonCancellable) { gate.await() } }
            }
        }
        val vm = viewModel().apply { ask("eins") }
        vm.stop()
        answer = { flow { emit(TestChatEvent.Text("new")); awaitCancellation() } }
        vm.ask("zwei")
        gate.complete(Unit)
        assertTrue(vm.testChat.value.running)
        assertEquals("new", vm.testChat.value.answer)
    }

    // --- Stage 4: optimization and NPU libraries ---

    private val io = UnconfinedTestDispatcher()
    private var started = 0
    private var cancelled = 0
    private val profile = MutableStateFlow(noProfileStatus())
    private val serverStatus = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
    private val npuFiles = mutableListOf<NpuLibrary>()
    private var fingerprint: String? = null
    private var listFails = false
    private var removeFails = false
    private var fingerprintFails = false
    private var importResult: (String) -> NpuImport = { name ->
        npuFiles += NpuLibrary(name, 10, "ab".repeat(32))
        fingerprint = npuFiles.joinToString { it.sha256 + it.name }
        NpuImport.Added(npuFiles.toList())
    }
    private val prefs = MemoryDiagnosisPrefs()
    private var exported: File? = null

    private fun profileVm() = DiagnosisViewModel(
        ask = { answer() },
        log = ServerLog { level, message, _ -> logLines += level to message },
        profile = profile,
        serverStatus = serverStatus,
        startOptimization = { started++ },
        cancelOptimization = { cancelled++ },
        exportFile = { exported },
        listNpu = { if (listFails) throw java.io.IOException("weg"); npuFiles.toList() },
        importNpuFile = { name, _ -> importResult(name) },
        removeAllNpu = { if (removeFails) throw java.io.IOException("locked"); npuFiles.clear(); fingerprint = null },
        npuFingerprint = { _ -> if (fingerprintFails) throw java.io.IOException("unreadable"); fingerprint },
        prefs = prefs,
        io = io,
    )

    private val winner = EngineChoice(Accelerator.GPU, 4, 0.8)
    private fun measurement(choice: EngineChoice? = winner, on: String = "2026-11-30") =
        ModelMeasurement("m.litertlm", 1, on, "0.20.0", choice, listOf(CandidateResult(Accelerator.GPU, null, CandidateOutcome.OK, 100, 50.0, 12.0, 900)))
    private fun success(on: String = "2026-11-30") = noProfileStatus().copy(source = ProfileSource.MEASURED, deviceName = "Pixel", measuredOn = on, lastResult = measurement(on = on))

    @Test
    fun `start and cancel reach the controller`() {
        val vm = profileVm()
        vm.startOptimization()
        vm.cancelOptimization()
        assertEquals(1, started)
        assertEquals(1, cancelled)
    }

    @Test
    fun `start is refused while a run is active or the server start is blocked`() {
        val vm = profileVm()
        assertTrue(vm.canStartOptimization.value)
        profile.value = noProfileStatus().copy(optimizing = OptimizationProgress(1, 3, Candidate(Accelerator.CPU, 4)))
        assertFalse(vm.canStartOptimization.value)
        vm.startOptimization()
        assertEquals(0, started)
        profile.value = noProfileStatus()
        serverStatus.value = ServerStatus.BlockedByOptimization
        assertFalse(vm.canStartOptimization.value)
    }

    @Test
    fun `npu import result becomes a message and updates the list`() {
        val vm = profileVm()
        vm.importNpu("libQnn.so") { ByteArrayInputStream(ByteArray(0)) }
        assertEquals(NpuMessage.Added(1), vm.npuMessage.value)
        assertEquals(listOf("libQnn.so"), vm.npuLibraries.value.map { it.name })

        importResult = { NpuImport.Rejected(NpuImportProblem.NOT_ARM64) }
        vm.importNpu("bad.so") { ByteArrayInputStream(ByteArray(0)) }
        assertEquals(NpuMessage.Rejected(NpuImportProblem.NOT_ARM64), vm.npuMessage.value)
        assertEquals(1, vm.npuLibraries.value.size)
    }

    @Test
    fun `an unreadable file is a read failure`() {
        val vm = profileVm()
        vm.importNpu("libQnn.so") { null }
        assertEquals(NpuMessage.Rejected(NpuImportProblem.READ_FAILED), vm.npuMessage.value)
        vm.importNpu("libQnn.so") { throw java.io.IOException("weg") }
        assertEquals(NpuMessage.Rejected(NpuImportProblem.READ_FAILED), vm.npuMessage.value)
    }

    @Test
    fun `several files report the first rejection`() {
        val vm = profileVm()
        importResult = { name -> if (name == "bad.so") NpuImport.Rejected(NpuImportProblem.NOT_ARM64) else NpuImport.Added(listOf(NpuLibrary(name, 1, "00"))) }
        vm.importNpu(listOf("bad.so" to { ByteArrayInputStream(ByteArray(0)) }, "ok.so" to { ByteArrayInputStream(ByteArray(0)) }))
        assertEquals(NpuMessage.Rejected(NpuImportProblem.NOT_ARM64), vm.npuMessage.value)
    }

    @Test
    fun `remove clears the list`() {
        val vm = profileVm()
        vm.importNpu("libQnn.so") { ByteArrayInputStream(ByteArray(0)) }
        vm.removeNpu()
        assertEquals(emptyList(), vm.npuLibraries.value)
        assertEquals(NpuMessage.Removed, vm.npuMessage.value)
    }

    @Test
    fun `importing never starts a measurement`() {
        val vm = profileVm()
        vm.importNpu("libQnn.so") { ByteArrayInputStream(ByteArray(0)) }
        assertEquals(0, started)
    }

    @Test
    fun `changed libraries since the recorded fingerprint raise the hint`() {
        fingerprint = "lib-a"
        prefs.recordedFingerprint = "lib-a"
        val vm = profileVm()
        assertFalse(vm.npuChanged.value)

        vm.importNpu("libQnn.so") { ByteArrayInputStream(ByteArray(0)) }
        assertTrue(vm.npuChanged.value)
    }

    @Test
    fun `nothing recorded means no hint`() {
        fingerprint = "lib-a"
        assertFalse(profileVm().npuChanged.value)
    }

    @Test
    fun `the viewmodel never records the fingerprint itself`() {
        fingerprint = "lib-a"
        val vm = profileVm()
        profile.value = success()
        vm.importNpu("libQnn.so") { ByteArrayInputStream(ByteArray(0)) }
        assertNull(prefs.recordedFingerprint)
    }

    @Test
    fun `a finished run compares again with the value the coordinator stored`() {
        fingerprint = "lib-a"
        prefs.recordedFingerprint = "older"
        val vm = profileVm()
        assertTrue(vm.npuChanged.value)
        profile.value = success().copy(optimizing = OptimizationProgress(1, 2, Candidate(Accelerator.CPU, 4)))
        prefs.recordedFingerprint = "lib-a" // as set by the coordinator after a successful measurement
        profile.value = success()
        assertFalse(vm.npuChanged.value)
    }

    @Test
    fun `removing all libraries after a recorded measurement raises the hint`() {
        fingerprint = "lib-a"
        prefs.recordedFingerprint = "lib-a"
        npuFiles += NpuLibrary("a.so", 1, "00")
        val vm = profileVm()
        vm.removeNpu()
        assertTrue(vm.npuChanged.value)
    }

    @Test
    fun `the warning is remembered once accepted`() {
        val vm = profileVm()
        assertFalse(vm.npuWarningAccepted.value)
        vm.acceptNpuWarning()
        assertTrue(vm.npuWarningAccepted.value)
        assertTrue(prefs.npuWarningAccepted)
        assertTrue(profileVm().npuWarningAccepted.value)
    }

    @Test
    fun `export hands the file over or reports a failure`() {
        val vm = profileVm()
        var got: File? = null
        vm.exportProfile { got = it }
        assertNull(got)
        assertTrue(vm.exportFailed.value)
        exported = File("profile.json")
        vm.exportProfile { got = it }
        assertEquals(File("profile.json"), got)
        assertFalse(vm.exportFailed.value)
    }

    @Test
    fun `only the chosen candidate is the winner`() {
        val gpu = CandidateResult(Accelerator.GPU, null, CandidateOutcome.OK)
        val cpu4 = CandidateResult(Accelerator.CPU, 4, CandidateOutcome.OK)
        val cpu6 = CandidateResult(Accelerator.CPU, 6, CandidateOutcome.OK)
        assertTrue(isWinner(gpu, EngineChoice(Accelerator.GPU, 4, 0.8)))
        assertFalse(isWinner(cpu4, EngineChoice(Accelerator.GPU, 4, 0.8)))
        assertTrue(isWinner(cpu4, EngineChoice(Accelerator.CPU, 4, 0.8)))
        assertFalse(isWinner(cpu6, EngineChoice(Accelerator.CPU, 4, 0.8)))
        assertFalse(isWinner(gpu, null))
    }

    @Test
    fun `the winner row is the one with the chosen engine options`() {
        val plain = CandidateResult(Accelerator.CPU, 4, CandidateOutcome.OK)
        val spec = CandidateResult(Accelerator.CPU, 4, CandidateOutcome.OK, speculativeDecoding = true)
        val both = CandidateResult(Accelerator.CPU, 4, CandidateOutcome.OK, speculativeDecoding = true, ynnpack = true)
        val withSpec = EngineChoice(Accelerator.CPU, 4, 0.8, speculativeDecoding = true)
        assertTrue(isWinner(spec, withSpec))
        assertFalse(isWinner(plain, withSpec))
        assertFalse(isWinner(both, withSpec))
        assertTrue(isWinner(plain, EngineChoice(Accelerator.CPU, 4, 0.8)))
        assertFalse(isWinner(spec, EngineChoice(Accelerator.CPU, 4, 0.8)))
    }

    @Test
    fun `the library list is read on creation even while a run is active`() {
        npuFiles += NpuLibrary("a.so", 1, "00")
        fingerprint = "lib-a"
        prefs.recordedFingerprint = "older"
        profile.value = noProfileStatus().copy(optimizing = OptimizationProgress(1, 3, Candidate(Accelerator.CPU, 4)))
        val vm = profileVm()
        assertEquals(listOf("a.so"), vm.npuLibraries.value.map { it.name })
        assertTrue(vm.npuChanged.value)
    }

    @Test
    fun `a library that cannot be read becomes a message instead of a crash`() {
        listFails = true
        val vm = profileVm()
        assertEquals(NpuMessage.Failed, vm.npuMessage.value)
        assertEquals(emptyList(), vm.npuLibraries.value)
        assertTrue(logLines.any { it.first == ServerLog.Level.WARN && "NPU" in it.second }, logLines.toString())

        listFails = false
        fingerprintFails = true
        vm.importNpu("libQnn.so") { ByteArrayInputStream(ByteArray(0)) }
        assertEquals(NpuMessage.Failed, vm.npuMessage.value)
    }

    @Test
    fun `a failing remove becomes a message and keeps the list`() {
        val vm = profileVm()
        vm.importNpu("libQnn.so") { ByteArrayInputStream(ByteArray(0)) }
        removeFails = true
        vm.removeNpu()
        assertEquals(NpuMessage.Failed, vm.npuMessage.value)
        assertEquals(1, vm.npuLibraries.value.size)
    }

    @Test
    fun `the list is read once per refresh without a second pass`() {
        var lists = 0
        val vm = DiagnosisViewModel(
            ask = { answer() }, log = ServerLog { _, _, _ -> },
            listNpu = { lists++; emptyList() }, npuFingerprint = { null }, io = io,
        )
        assertEquals(1, lists)
        vm.removeNpu()
        assertEquals(2, lists)
    }

    @Test
    fun `tool switch is remembered and uses the tool variant`() {
        val remembered = MemoryDiagnosisPrefs()
        val withTool = mutableListOf<String>()
        fun vm() = DiagnosisViewModel(
            ask = { asked += it; answer() },
            askWithTool = { withTool += it; answer() },
            log = ServerLog { _, _, _ -> },
            prefs = remembered,
            io = io,
        )
        val first = vm()
        assertFalse(first.testChat.value.useTool)
        first.setUseTool(true)
        assertTrue(vm().testChat.value.useTool)
        first.ask("Hi")
        assertEquals(listOf("Hi"), withTool)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `tool events show above the answer state and reset on the next send`() {
        answer = {
            flowOf(
                TestChatEvent.ToolCalled("get_current_time"), TestChatEvent.Text("x"),
                TestChatEvent.ToolLoopStopped, TestChatEvent.Finished(metrics),
            )
        }
        val vm = viewModel().apply { ask("Hi") }
        assertEquals(listOf("get_current_time"), vm.testChat.value.toolsCalled)
        assertTrue(vm.testChat.value.toolLoopStopped)
        answer = { flowOf(TestChatEvent.Finished(metrics)) }
        vm.send()
        assertTrue(vm.testChat.value.toolsCalled.isEmpty())
        assertFalse(vm.testChat.value.toolLoopStopped)
    }
}
