package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.Accelerator.CPU
import com.pocketnode.server.engine.Accelerator.GPU
import com.pocketnode.server.engine.Accelerator.NPU
import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.InMemoryModelCatalog
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.Usage
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.hardware.ThermalLevel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EngineOptimizerTest {
    private val mib = 1024L * 1024
    private val model = ModelFile("gemma", "/data/user/0/com.pocketnode/files/models/gemma.litertlm", 1_000 * mib)
    private val cpu = Candidate(CPU, 4)
    private val gpu = Candidate(GPU, 4)
    private val speeds = mapOf(GPU to 50L, CPU to 100L)
    private val promptWords = BENCHMARK_PROMPT.split(Regex("\\s+")).count(String::isNotBlank)

    private fun engine(backend: InferenceBackend) = EngineManager(backend, InMemoryModelCatalog(listOf(model)))

    private fun TestScope.optimizer(
        engine: EngineManager,
        heat: () -> HeatReading = { HeatReading(ThermalLevel.NONE, null) },
        free: () -> Long? = { 16_000 * mib },
        settleDelayMs: Long = 0,
    ) = EngineOptimizer(
        engine,
        heat,
        free,
        litertlmVersion = "0.9.0",
        today = { "2026-11-30" },
        nanoTime = { testScheduler.currentTime * 1_000_000 },
        settleDelayMs = settleDelayMs,
    )

    private val specOn = EngineOptions(speculativeDecoding = true)
    private val adaptiveOn = EngineOptions(speculativeDecoding = true, speculativeAdaptive = true)
    private val ynnOn = EngineOptions(ynnpack = true)
    private val bothOn = EngineOptions(speculativeDecoding = true, ynnpack = true)

    /** The plain (no engine options) result of a candidate. */
    private fun ModelMeasurement.result(accelerator: Accelerator, threads: Int? = null) =
        candidates.single { it.accelerator == accelerator && (threads == null || it.cpuThreads == threads) && !it.options.any }

    /** The refinement result measured with exactly [options]. */
    private fun ModelMeasurement.refinement(accelerator: Accelerator, options: EngineOptions) =
        candidates.single { it.accelerator == accelerator && it.options == options }

    @Test
    fun `measures every candidate and picks the fastest`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds, loadDelayMs = 300)
        val result = optimizer(engine(backend)).optimize(model, listOf(cpu, gpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(GPU, measurement.choice?.accelerator)
        assertEquals(4, measurement.choice?.cpuThreads)
        assertEquals("gemma.litertlm", measurement.modelName)
        assertEquals(model.sizeBytes, measurement.sizeBytes)
        assertEquals("2026-11-30", measurement.measuredOn)
        assertEquals("0.9.0", measurement.litertlmVersion)
        val gpuResult = measurement.result(GPU)
        val cpuResult = measurement.result(CPU)
        assertEquals(CandidateOutcome.OK, gpuResult.outcome)
        assertEquals(CandidateOutcome.OK, cpuResult.outcome)
        assertEquals(20.0, gpuResult.decodeTps!!, 0.001)
        assertEquals(10.0, cpuResult.decodeTps!!, 0.001)
        // Prefill: input tokens divided by the time to the first token.
        assertEquals(promptWords / 0.05, gpuResult.prefillTps!!, 0.001)
        assertEquals(promptWords / 0.1, cpuResult.prefillTps!!, 0.001)
        assertEquals(300L, gpuResult.loadMs)
        assertEquals(4, cpuResult.cpuThreads)
        assertNull(gpuResult.cpuThreads)
        assertNull(gpuResult.error)
        assertEquals(true, backend.lastStrict)
    }

    @Test
    fun `prefill uses the prompt tokens reported by the backend`() = runTest {
        val backend = PromptTokensBackend(FakeBackend(tokenDelayMsFor = speeds), promptTokens = 300)
        val result = optimizer(engine(backend)).optimize(model, listOf(gpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        // 300 input tokens in 50 ms to the first token; the prompt's word count is a different number.
        assertTrue(promptWords != 300)
        assertEquals(300 / 0.05, measurement.result(GPU).prefillTps!!, 0.001)
    }

    @Test
    fun `first run is warm up`() = runTest {
        val fake = FakeBackend(tokenDelayMsFor = speeds)
        val backend = SlowFirstRunBackend(fake)
        val result = optimizer(engine(backend)).optimize(model, listOf(cpu, gpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        // CPU, GPU and the GPU winner with both modes of speculative decoding: warm-up, prose, code and long prompt each.
        assertEquals(16, fake.generateCalls)
        // The first run per candidate is slowed by 1 s per token; only the second may count.
        assertEquals(20.0, measurement.result(GPU).decodeTps!!, 0.001)
        assertEquals(10.0, measurement.result(CPU).decodeTps!!, 0.001)
        assertEquals(20.0, measurement.refinement(GPU, specOn).decodeTps!!, 0.001)
        val expected = listOf(BENCHMARK_PROMPT to 64, BENCHMARK_PROMPT to 64, CODE_BENCHMARK_PROMPT to 64, LONG_BENCHMARK_PROMPT to 8)
        assertEquals(List(4) { expected }.flatten(), backend.requests.map { it.messages.single().text to it.maxTokens })
        assertTrue(backend.requests.all { it.messages.single().role == Role.USER && it.sampling.topK == 1 })
    }

    @Test
    fun `failed candidate is a result not an abort`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds, failAccelerators = setOf(GPU))
        val result = optimizer(engine(backend)).optimize(model, listOf(gpu, cpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(CPU, measurement.choice?.accelerator)
        val gpuResult = measurement.result(GPU)
        assertEquals(CandidateOutcome.FAILED, gpuResult.outcome)
        assertEquals("IllegalStateException: GPU is not usable in the FakeBackend", gpuResult.error)
        assertNull(gpuResult.decodeTps)
        assertEquals(CandidateOutcome.OK, measurement.result(CPU).outcome)
    }

    @Test
    fun `error text hides paths and addresses`() = runTest {
        val message = "File /data/user/0/com.pocketnode/files/models/gemma.litertlm not readable, " +
            "Server 192.168.1.20 and fe80::1%wlan0 not responding, connect to ::ffff:192.168.1.20 failed. " + "x".repeat(300)
        val backend = FailingLoadBackend(FakeBackend(), IllegalArgumentException(message))
        val result = optimizer(engine(backend)).optimize(model, listOf(cpu), emptyList()) {}
        val error = assertNotNull(assertIs<OptimizationResult.AllFailed>(result).measurement.result(CPU).error)
        assertTrue(
            error.startsWith("IllegalArgumentException: File … not readable, Server … and … not responding, connect to … failed."),
            error,
        )
        assertFalse("/" in error, error)
        assertFalse("192" in error, error)
        assertFalse("168" in error, error)
        assertFalse("ffff" in error, error)
        assertFalse("fe80" in error, error)
        assertEquals(200, error.length)
    }

    @Test
    fun `error text names the root cause, not the wrapper`() = runTest {
        // This is how LiteRtLmBackend reports with strict: its own wrapper, the engine's real cause underneath.
        val root = UnsupportedOperationException("NPU delegate failed: libQnnHtp.so not found in /vendor/lib64")
        val wrapped = IllegalStateException("Model 'gemma' could not be loaded on NPU", RuntimeException("init failed", root))
        val backend = FailingLoadBackend(FakeBackend(), wrapped)
        val result = optimizer(engine(backend)).optimize(model, listOf(cpu), emptyList()) {}
        val error = assertNotNull(assertIs<OptimizationResult.AllFailed>(result).measurement.result(CPU).error)
        assertEquals("UnsupportedOperationException: NPU delegate failed: libQnnHtp.so not found in …", error)
    }

    @Test
    fun `too few tokens reports the produced count`() = runTest {
        val one = optimizer(engine(FailingTokensBackend(FakeBackend()))).optimize(model, listOf(cpu), emptyList()) {}
        assertEquals("too_few_tokens: 1 tokens", assertIs<OptimizationResult.AllFailed>(one).measurement.result(CPU).error)
        val none = optimizer(engine(FailingTokensBackend(FakeBackend(), tokens = 0))).optimize(model, listOf(cpu), emptyList()) {}
        assertEquals("too_few_tokens: 0 tokens", assertIs<OptimizationResult.AllFailed>(none).measurement.result(CPU).error)
    }

    @Test
    fun `error text of a root cause without message keeps the nearest message`() {
        val e = IllegalStateException("load failed at 10.0.0.2", NullPointerException())
        assertEquals("NullPointerException: load failed at …", errorText(e))
        assertEquals("IllegalStateException", errorText(IllegalStateException()))
        // A cause loop does not hang.
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertTrue(errorText(a).startsWith("RuntimeException: "))
    }

    @Test
    fun `fixed error texts are stable english codes`() = runTest {
        val tooFew = FailingTokensBackend(FakeBackend())
        val failed = optimizer(engine(tooFew)).optimize(model, listOf(cpu), emptyList()) {}
        assertEquals("too_few_tokens: 1 tokens", assertIs<OptimizationResult.AllFailed>(failed).measurement.result(CPU).error)

        val oom = optimizer(engine(FakeBackend()), free = { 1_700 * mib }).optimize(model, listOf(cpu), emptyList()) {}
        assertEquals(
            "insufficient_memory: 1712 MiB required, 1700 MiB free",
            assertIs<OptimizationResult.AllFailed>(oom).measurement.result(CPU).error,
        )
        assertEquals(
            listOf(CandidateErrors.GPU_UNAVAILABLE, CandidateErrors.NPU_LIBRARIES_MISSING),
            unavailableResults(gpuAvailable = false, npuAvailable = false).map { it.error },
        )
    }

    @Test
    fun `insufficient memory is out of memory`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        // Requirement: 1000 MiB × 1.2 + 512 MiB = 1712 MiB.
        val result = optimizer(engine(backend), free = { 1_700 * mib }).optimize(model, listOf(cpu, gpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.AllFailed>(result).measurement
        assertEquals(listOf(CandidateOutcome.OUT_OF_MEMORY, CandidateOutcome.OUT_OF_MEMORY), measurement.candidates.map { it.outcome })
        assertEquals(emptyList(), backend.loadCalls)
        assertNotNull(measurement.result(CPU).error)
    }

    @Test
    fun `all failed gives no choice`() = runTest {
        val backend = FakeBackend(failAccelerators = setOf(CPU, GPU))
        val result = optimizer(engine(backend)).optimize(model, listOf(cpu, gpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.AllFailed>(result).measurement
        assertNull(measurement.choice)
        assertEquals(listOf(CandidateOutcome.FAILED, CandidateOutcome.FAILED), measurement.candidates.map { it.outcome })
    }

    @Test
    fun `waits for the device to cool down`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val thermal = { HeatReading(if (testScheduler.currentTime < 30_000) ThermalLevel.MODERATE else ThermalLevel.LIGHT, null) }
        val result = optimizer(engine(backend), heat = thermal).optimize(model, listOf(cpu, gpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(10.0, measurement.result(CPU).decodeTps!!, 0.001)
        assertEquals(20.0, measurement.result(GPU).decodeTps!!, 0.001)
        // 30 s of waiting, then CPU 4 × 400 ms, GPU 4 × 200 ms and the GPU winner with both speculative modes, 4 × 200 ms each.
        assertEquals(34_000L, testScheduler.currentTime)
    }

    @Test
    fun `too warm after two minutes`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val npu = CandidateResult(NPU, null, CandidateOutcome.UNAVAILABLE, error = CandidateErrors.NPU_LIBRARIES_MISSING)
        val thermal = { HeatReading(if (backend.loadCalls.isEmpty()) ThermalLevel.NONE else ThermalLevel.SEVERE, null) }
        val result = optimizer(engine(backend), heat = thermal).optimize(model, listOf(cpu, gpu), listOf(npu)) {}
        val partial = assertIs<OptimizationResult.TooWarm>(result).partial
        assertEquals(listOf(CPU to CandidateOutcome.OK, NPU to CandidateOutcome.UNAVAILABLE), partial.map { it.accelerator to it.outcome })
        assertEquals(listOf("gemma"), backend.loadCalls)
        assertEquals(1_600L + 120_000L, testScheduler.currentTime)
    }

    @Test
    fun `waits while the battery is at 45 or above and starts once it drops below`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val heat = { HeatReading(ThermalLevel.NONE, if (testScheduler.currentTime < 30_000) 46.0 else 44.9) }
        val result = optimizer(engine(backend), heat = heat).optimize(model, listOf(cpu, gpu), emptyList()) {}
        assertIs<OptimizationResult.Done>(result)
        // 30 s of waiting, then CPU 4 x 400 ms, GPU 4 x 200 ms and GPU with both speculative modes, 4 x 200 ms each.
        assertEquals(34_000L, testScheduler.currentTime)
    }

    @Test
    fun `a battery of exactly 45 degrees still waits`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val heat = { HeatReading(ThermalLevel.NONE, if (testScheduler.currentTime < 10_000) 45.0 else 44.0) }
        val result = optimizer(engine(backend), heat = heat).optimize(model, listOf(cpu), emptyList()) {}
        assertIs<OptimizationResult.Done>(result)
        // 10 s of waiting, then CPU 4 x 400 ms: plain, with both speculative modes and with YNNPACK.
        assertEquals(16_400L, testScheduler.currentTime)
    }

    @Test
    fun `an unknown battery with level none does not wait`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val heat = { HeatReading(ThermalLevel.NONE, null) }
        val result = optimizer(engine(backend), heat = heat).optimize(model, listOf(cpu), emptyList()) {}
        assertIs<OptimizationResult.Done>(result)
        // CPU 4 x 400 ms: plain, with both speculative modes and with YNNPACK.
        assertEquals(6_400L, testScheduler.currentTime)
    }

    @Test
    fun `too warm after two minutes when the battery stays at 46`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val heat = { HeatReading(ThermalLevel.NONE, 46.0) }
        val result = optimizer(engine(backend), heat = heat).optimize(model, listOf(cpu, gpu), emptyList()) {}
        val partial = assertIs<OptimizationResult.TooWarm>(result).partial
        assertTrue(partial.isEmpty())
        assertTrue(backend.loadCalls.isEmpty())
        assertEquals(120_000L, testScheduler.currentTime)
    }

    @Test
    fun `memory growth becomes the memory factor`() = runTest {
        // The GPU is slower but needs more memory: its factor still applies to the winner.
        val fake = FakeBackend(tokenDelayMsFor = mapOf(GPU to 200L, CPU to 100L))
        val backend = MemoryBackend(fake, startFree = 16_000 * mib, growth = mapOf(CPU to 1.25, GPU to 1.5), size = model.sizeBytes)
        val result = optimizer(engine(backend), free = { backend.free }).optimize(model, listOf(cpu, gpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(EngineChoice(CPU, 4, 1.5), measurement.choice)
        assertEquals(1_250L, measurement.result(CPU).memoryMb)
        assertEquals(1_500L, measurement.result(GPU).memoryMb)
        assertEquals(16_000 * mib, backend.free)
    }

    @Test
    fun `memory growth uses the larger of after load and after the measured run`() = runTest {
        // Lazily mapped weights: little at load, most of it touched during the run.
        val backend = LazyMemoryBackend(FakeBackend(tokenDelayMsFor = speeds), 16_000 * mib, loadBytes = mapOf(CPU to 100 * mib), runBytes = mapOf(CPU to 800 * mib))
        val measurement = assertIs<OptimizationResult.Done>(
            optimizer(engine(backend), free = { backend.free }).optimize(model, listOf(cpu), emptyList()) {},
        ).measurement
        assertEquals(900L, measurement.result(CPU).memoryMb)
        // Memory that is already returned after the run does not hide the growth at load.
        val shrinking = LazyMemoryBackend(FakeBackend(tokenDelayMsFor = speeds), 16_000 * mib, loadBytes = mapOf(CPU to 700 * mib), runBytes = mapOf(CPU to -200 * mib))
        val second = assertIs<OptimizationResult.Done>(
            optimizer(engine(shrinking), free = { shrinking.free }).optimize(model, listOf(cpu), emptyList()) {},
        ).measurement
        assertEquals(700L, second.result(CPU).memoryMb)
    }

    @Test
    fun `memory growth is never negative`() = runTest {
        val backend = LazyMemoryBackend(FakeBackend(tokenDelayMsFor = speeds), 16_000 * mib, loadBytes = mapOf(CPU to -300 * mib), runBytes = mapOf(CPU to -100 * mib))
        val measurement = assertIs<OptimizationResult.Done>(
            optimizer(engine(backend), free = { backend.free }).optimize(model, listOf(cpu), emptyList()) {},
        ).measurement
        assertEquals(0L, measurement.result(CPU).memoryMb)
    }

    @Test
    fun `memory factor reflects the larger growth`() = runTest {
        val backend = LazyMemoryBackend(FakeBackend(tokenDelayMsFor = speeds), 16_000 * mib, loadBytes = mapOf(CPU to 200 * mib), runBytes = mapOf(CPU to 1_300 * mib))
        val measurement = assertIs<OptimizationResult.Done>(
            optimizer(engine(backend), free = { backend.free }).optimize(model, listOf(cpu), emptyList()) {},
        ).measurement
        assertEquals(1.5, measurement.choice?.memoryFactor)
        assertEquals(1_500L, measurement.result(CPU).memoryMb)
    }

    @Test
    fun `first candidate after an unload is not 0 when memory grows during the run`() = runTest {
        val backend = LazyMemoryBackend(FakeBackend(tokenDelayMsFor = speeds), 16_000 * mib, loadBytes = mapOf(CPU to 0L), runBytes = mapOf(CPU to 800 * mib))
        // The serving model was just unloaded: its pages are still returning to the system.
        val returning = ArrayDeque(listOf(10_000 * mib, 13_000 * mib, 16_000 * mib))
        val measurement = assertIs<OptimizationResult.Done>(
            optimizer(engine(backend), free = { returning.removeFirstOrNull() ?: backend.free }).optimize(model, listOf(cpu), emptyList()) {},
        ).measurement
        assertEquals(800L, measurement.result(CPU).memoryMb)
    }

    @Test
    fun `settling stops as soon as two readings are close`() = runTest {
        val readings = ArrayDeque(listOf(10_000 * mib, 16_000 * mib, 16_010 * mib))
        val times = mutableListOf<Long>()
        val backend = LazyMemoryBackend(FakeBackend(tokenDelayMsFor = speeds), 16_000 * mib, loadBytes = mapOf(CPU to 0L), runBytes = mapOf(CPU to 0L))
        optimizer(engine(backend), free = { times += testScheduler.currentTime; readings.removeFirstOrNull() ?: backend.free }, settleDelayMs = 300)
            .optimize(model, listOf(cpu), emptyList()) {}
        // Candidate: 3 settle readings (the third is close to the second) + after load + after run.
        // Each refinement (two speculative modes, YNNPACK): 2 settle readings (already settled) + after load + after run.
        assertEquals(5 + 4 + 4 + 4, times.size)
        assertEquals(600L, times[2] - times[0])
    }

    @Test
    fun `settling is bounded per candidate`() = runTest {
        val times = mutableListOf<Long>()
        val backend = LazyMemoryBackend(FakeBackend(tokenDelayMsFor = speeds), 16_000 * mib, loadBytes = mapOf(CPU to 0L), runBytes = mapOf(CPU to 0L))
        // Free memory keeps moving by 100 MiB on every read: it never settles.
        optimizer(engine(backend), free = { times += testScheduler.currentTime; 16_000 * mib + times.size * 100 * mib }, settleDelayMs = 300)
            .optimize(model, listOf(cpu), emptyList()) {}
        // 3 settle readings + after load + after run, for the candidate and its three refinements.
        assertEquals(4 * (3 + 2), times.size)
        assertTrue(times[2] - times[0] <= 1_000, "${times[2] - times[0]} ms")
    }

    @Test
    fun `without a memory source the default factor is used`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val result = optimizer(engine(backend), free = { null }).optimize(model, listOf(cpu, gpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(1.2, measurement.choice?.memoryFactor)
        assertNull(measurement.result(GPU).memoryMb)
    }

    @Test
    fun `cancel unloads and leaves the engine free`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val engine = engine(backend)
        val progress = mutableListOf<OptimizationProgress>()
        val job = launch { optimizer(engine).optimize(model, listOf(cpu, gpu), emptyList()) { progress += it } }
        // The CPU takes 1600 ms; then the GPU runs.
        advanceTimeBy(1_660)
        runCurrent()
        assertEquals(2, progress.size)
        assertEquals(1, backend.activeGenerations)
        assertTrue(engine.state.value.optimizing)
        job.cancelAndJoin()
        assertNull(engine.state.value.loaded)
        assertFalse(engine.state.value.optimizing)
        assertEquals(0, backend.activeGenerations)
        val request = GenerationRequest(listOf(ChatMessage(Role.USER, "hi")))
        val tokens = engine.generate("gemma", request).toList().filterIsInstance<GenerationEvent.Token>()
        assertEquals(4, tokens.size)
    }

    @Test
    fun `unavailable results are kept in the measurement`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val unavailable = unavailableResults(gpuAvailable = false, npuAvailable = false)
        val result = optimizer(engine(backend)).optimize(model, listOf(cpu), unavailable) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(CPU, measurement.choice?.accelerator)
        // CPU, its three refinements and the two unavailable accelerators.
        assertEquals(6, measurement.candidates.size)
        assertTrue(measurement.candidates.containsAll(unavailable))
    }

    @Test
    fun `progress reports each candidate`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val cpu8 = Candidate(CPU, 8)
        val progress = mutableListOf<OptimizationProgress>()
        optimizer(engine(backend)).optimize(model, listOf(cpu, cpu8, gpu), emptyList()) { progress += it }
        // The plan counts the possible refinements (two speculative modes, YNNPACK for a CPU winner); once the GPU has
        // won, only the speculative modes remain.
        assertEquals(
            listOf(
                OptimizationProgress(1, 6, cpu),
                OptimizationProgress(2, 6, cpu8),
                OptimizationProgress(3, 6, gpu),
                OptimizationProgress(4, 5, Candidate(GPU, 4, specOn)),
                OptimizationProgress(5, 5, Candidate(GPU, 4, adaptiveOn)),
            ),
            progress,
        )
    }

    @Test
    fun `refinement measures winner with speculative decoding`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds, tokenDelayMsWithOptions = { a, o -> if (a == GPU && o == specOn) 40L else null })
        val result = optimizer(engine(backend)).optimize(model, listOf(cpu, gpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        val spec = measurement.refinement(GPU, specOn)
        assertEquals(CandidateOutcome.OK, spec.outcome)
        assertEquals(25.0, spec.decodeTps!!, 0.001)
        assertNull(spec.cpuThreads)
        assertEquals(GPU, measurement.choice?.accelerator)
        assertEquals(specOn, measurement.choice?.options)
        // A GPU winner is not measured with YNNPACK (a CPU option).
        assertTrue(measurement.candidates.none { it.ynnpack })
        assertEquals(listOf(EngineOptions(), EngineOptions(), specOn, adaptiveOn), backend.loadOptions)
        assertEquals(GPU, backend.lastPreferred)
        assertEquals(true, backend.lastStrict)
        // The plain winner stays in the results unchanged.
        assertEquals(20.0, measurement.result(GPU).decodeTps!!, 0.001)
    }

    @Test
    fun `cpu winner is also measured with ynnpack`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds, tokenDelayMsWithOptions = { _, o -> if (o == ynnOn) 80L else null })
        val unavailable = unavailableResults(gpuAvailable = false, npuAvailable = false)
        val result = optimizer(engine(backend)).optimize(model, listOf(cpu), unavailable) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(
            listOf(CPU to EngineOptions(), CPU to specOn, CPU to adaptiveOn, CPU to ynnOn, GPU to EngineOptions(), NPU to EngineOptions()),
            measurement.candidates.map { it.accelerator to it.options },
        )
        val ynn = measurement.refinement(CPU, ynnOn)
        assertEquals(CandidateOutcome.OK, ynn.outcome)
        assertEquals(4, ynn.cpuThreads)
        assertEquals(12.5, ynn.decodeTps!!, 0.001)
        assertEquals(EngineChoice(CPU, 4, 1.0, ynnpack = true), measurement.choice)
        assertEquals(listOf(EngineOptions(), specOn, adaptiveOn, ynnOn), backend.loadOptions)
        assertEquals(4, backend.lastCpuThreads)
    }

    @Test
    fun `ynnpack is measured on top of kept speculative decoding`() = runTest {
        val delays = mapOf(specOn to 90L, bothOn to 80L)
        val backend = FakeBackend(tokenDelayMsFor = speeds, tokenDelayMsWithOptions = { _, o -> delays[o] })
        val result = optimizer(engine(backend)).optimize(model, listOf(cpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(listOf(EngineOptions(), specOn, adaptiveOn, bothOn), measurement.candidates.map { it.options })
        assertEquals(bothOn, measurement.choice?.options)
    }

    @Test
    fun `option kept only if 5 percent faster`() = runTest {
        suspend fun choiceWith(specDelayMs: Long): EngineChoice? {
            val backend = FakeBackend(tokenDelayMsFor = speeds, tokenDelayMsWithOptions = { _, o -> if (o == specOn) specDelayMs else null })
            val result = optimizer(engine(backend)).optimize(model, listOf(cpu), emptyList()) {}
            val measurement = assertIs<OptimizationResult.Done>(result).measurement
            assertEquals(CandidateOutcome.OK, measurement.refinement(CPU, specOn).outcome)
            return measurement.choice
        }
        // 4 % faster: measured, but not kept.
        assertEquals(EngineChoice(CPU, 4, 1.0), choiceWith(96))
        // 6 % faster: kept.
        assertEquals(EngineChoice(CPU, 4, 1.0, speculativeDecoding = true), choiceWith(94))
        // Slower: not kept.
        assertEquals(EngineChoice(CPU, 4, 1.0), choiceWith(150))
    }

    @Test
    fun `failing option is unavailable and winner unchanged`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds, failOptions = { it.speculativeDecoding })
        val result = optimizer(engine(backend)).optimize(model, listOf(cpu, gpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        val spec = measurement.refinement(GPU, specOn)
        assertEquals(CandidateOutcome.UNAVAILABLE, spec.outcome)
        assertTrue(spec.error!!.startsWith("IllegalStateException: "), spec.error)
        assertNull(spec.decodeTps)
        assertNull(spec.memoryMb)
        assertFalse(measurement.refinementSkipped)
        // Without a drafter the other mode cannot work either: the model is not loaded again for it.
        assertTrue(measurement.candidates.none { it.speculativeAdaptive })
        // Serving uses the plain winner.
        assertEquals(EngineChoice(GPU, 4, 1.0), measurement.choice)

        // A CPU winner still tries YNNPACK on the plain setting when speculative decoding fails.
        val cpuOnly = FakeBackend(tokenDelayMsFor = speeds, failOptions = { it.speculativeDecoding }, tokenDelayMsWithOptions = { _, o -> if (o == ynnOn) 50L else null })
        val second = assertIs<OptimizationResult.Done>(optimizer(engine(cpuOnly)).optimize(model, listOf(cpu), emptyList()) {}).measurement
        assertEquals(CandidateOutcome.UNAVAILABLE, second.refinement(CPU, specOn).outcome)
        assertEquals(CandidateOutcome.OK, second.refinement(CPU, ynnOn).outcome)
        assertEquals(EngineChoice(CPU, 4, 1.0, ynnpack = true), second.choice)
    }

    @Test
    fun `an option that fails during the run is unavailable without a memory value`() = runTest {
        val backend = RunFailsWithOptionsBackend(FakeBackend(tokenDelayMsFor = speeds))
        // Load succeeds, so memory after the load is read; the run then fails.
        val free = { 16_000 * mib - (if (backend.optionsLoaded) 300 * mib else 0L) }
        val result = optimizer(engine(backend), free = free).optimize(model, listOf(cpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        val spec = measurement.refinement(CPU, specOn)
        assertEquals(CandidateOutcome.UNAVAILABLE, spec.outcome)
        assertNotNull(spec.loadMs)
        // A memory value of an engine that could not run would mislead (and is never used for the memory factor).
        assertNull(spec.memoryMb)
        assertEquals(EngineChoice(CPU, 4, 1.0), measurement.choice)
    }

    @Test
    fun `refinement uses the memory check`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        // Enough memory for the candidate, too little afterwards. Requirement: 1712 MiB.
        val free = { if (backend.loadCalls.isEmpty()) 16_000 * mib else 1_700 * mib }
        val result = optimizer(engine(backend), free = free).optimize(model, listOf(cpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(CandidateOutcome.OUT_OF_MEMORY, measurement.refinement(CPU, specOn).outcome)
        assertEquals("insufficient_memory: 1712 MiB required, 1700 MiB free", measurement.refinement(CPU, specOn).error)
        assertEquals(CandidateOutcome.OUT_OF_MEMORY, measurement.refinement(CPU, ynnOn).outcome)
        assertEquals(listOf("gemma"), backend.loadCalls)
        assertEquals(EngineOptions(), measurement.choice?.options)
    }

    @Test
    fun `refinement waits for the device to cool down`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        // Warm right after the candidate pass, cool again from 30 s.
        val heat = { HeatReading(ThermalLevel.NONE, if (backend.loadCalls.size == 1 && testScheduler.currentTime < 30_000) 46.0 else 40.0) }
        val result = optimizer(engine(backend), heat = heat).optimize(model, listOf(cpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(CandidateOutcome.OK, measurement.refinement(CPU, specOn).outcome)
        assertEquals(CandidateOutcome.OK, measurement.refinement(CPU, ynnOn).outcome)
        assertFalse(measurement.refinementSkipped)
        // CPU 1600 ms, polls every 5 s until 31.6 s, then three refinements of 1600 ms each.
        assertEquals(36_400L, testScheduler.currentTime)
    }

    @Test
    fun `too warm during refinement keeps the plain winner`() = runTest {
        val backend = FakeBackend(tokenDelayMsFor = speeds)
        val heat = { HeatReading(if (backend.loadCalls.isEmpty()) ThermalLevel.NONE else ThermalLevel.SEVERE, null) }
        val result = optimizer(engine(backend), heat = heat).optimize(model, listOf(cpu), emptyList()) {}
        val measurement = assertIs<OptimizationResult.Done>(result).measurement
        assertEquals(EngineChoice(CPU, 4, 1.0), measurement.choice)
        // Not measured is not "unavailable": no refinement rows, but the skip is recorded.
        assertEquals(listOf(EngineOptions()), measurement.candidates.map { it.options })
        assertTrue(measurement.refinementSkipped)
        assertEquals(1_600L + 120_000L, testScheduler.currentTime)
    }

    @Test
    fun `adaptive mode replaces the on mode only if it is 5 percent faster`() = runTest {
        suspend fun optionsWith(onMs: Long, adaptiveMs: Long): EngineOptions? {
            val delays = mapOf(specOn to onMs, adaptiveOn to adaptiveMs)
            val backend = FakeBackend(tokenDelayMsFor = speeds, tokenDelayMsWithOptions = { _, o -> delays[o] })
            return assertIs<OptimizationResult.Done>(optimizer(engine(backend)).optimize(model, listOf(gpu), emptyList()) {}).measurement.choice?.options
        }
        assertEquals(adaptiveOn, optionsWith(onMs = 40, adaptiveMs = 36))
        assertEquals(specOn, optionsWith(onMs = 40, adaptiveMs = 39))
        // ON does not pay off, ADAPTIVE does.
        assertEquals(adaptiveOn, optionsWith(onMs = 60, adaptiveMs = 40))
    }

    @Test
    fun `code and long prompt are measured`() = runTest {
        val backend = PerPromptBackend(FakeBackend(tokenDelayMsFor = speeds), mapOf(CODE_BENCHMARK_PROMPT to 25L, LONG_BENCHMARK_PROMPT to 2_000L))
        val result = assertIs<OptimizationResult.Done>(optimizer(engine(backend)).optimize(model, listOf(gpu), emptyList()) {}).measurement.result(GPU)
        assertEquals(20.0, result.decodeTps!!, 0.001)
        assertEquals(40.0, result.codeDecodeTps!!, 0.001)
        assertEquals(1_100 / 2.0, result.longPrefillTps!!, 0.001)
    }

    @Test
    fun `a long prompt beyond the context leaves its rate out`() = runTest {
        val backend = PerPromptBackend(FakeBackend(tokenDelayMsFor = speeds), emptyMap(), tooLong = LONG_BENCHMARK_PROMPT)
        val result = assertIs<OptimizationResult.Done>(optimizer(engine(backend)).optimize(model, listOf(gpu), emptyList()) {}).measurement.result(GPU)
        assertEquals(CandidateOutcome.OK, result.outcome)
        assertNull(result.longPrefillTps)
        assertEquals(20.0, result.decodeTps!!, 0.001)
    }

    @Test
    fun `chunks with several tokens count by the reported tokens`() = runTest {
        // 4 chunks of 50 ms each, but 31 tokens: speculative decoding delivers several tokens at once.
        val fake = FakeBackend(tokenDelayMsFor = speeds, enforcesMaxTokens = true)
        val backend = object : InferenceBackend by fake {
            override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
                fake.generate(request).collect { emit(if (it is GenerationEvent.Done) it.copy(usage = Usage(100, 31)) else it) }
            }
        }
        val result = assertIs<OptimizationResult.Done>(optimizer(engine(backend)).optimize(model, listOf(gpu), emptyList()) {}).measurement.result(GPU)
        assertEquals(30 / 0.15, result.decodeTps!!, 0.001)
    }

    @Test
    fun `the prompts share no beginning and the long one exceeds a 1024 token step`() {
        val prompts = listOf(BENCHMARK_PROMPT, CODE_BENCHMARK_PROMPT, LONG_BENCHMARK_PROMPT)
        assertEquals(3, prompts.map { it.substringBefore(' ') }.toSet().size)
        val words = LONG_BENCHMARK_PROMPT.split(Regex("\\s+")).size
        assertTrue(words in 700..1_000, "$words words")
    }

    @Test
    fun `benchmark prompt has about 256 tokens`() {
        assertTrue(promptWords in 170..230, "$promptWords words")
    }

    /** Slows the first run after each load by 1 s per token and remembers all requests. */
    private class SlowFirstRunBackend(private val fake: FakeBackend) : InferenceBackend by fake {
        private var runsSinceLoad = 0
        val requests = mutableListOf<GenerationRequest>()

        override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel =
            fake.load(model, preferred, cpuThreads, strict, options).also { runsSinceLoad = 0 }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            requests += request
            val slow = runsSinceLoad++ == 0
            fake.generate(request).collect { event ->
                if (slow && event is GenerationEvent.Token) delay(1_000)
                emit(event)
            }
        }
    }

    /** Loads with any engine option succeed, but generating with them fails (like an engine that breaks at runtime). */
    private class RunFailsWithOptionsBackend(private val fake: FakeBackend) : InferenceBackend by fake {
        var optionsLoaded = false
            private set

        override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel =
            fake.load(model, preferred, cpuThreads, strict, options).also { optionsLoaded = options.any }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> =
            if (optionsLoaded) flow { error("drafter broke") } else fake.generate(request)

        override suspend fun unload() {
            fake.unload()
            optionsLoaded = false
        }
    }

    /** Token delays by prompt, 1100 input tokens for each; [tooLong] does not fit the context. */
    private class PerPromptBackend(
        private val fake: FakeBackend,
        private val delays: Map<String, Long>,
        private val tooLong: String? = null,
    ) : InferenceBackend by fake {
        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            val prompt = request.messages.single().text
            if (prompt == tooLong) throw EngineException.ContextLengthExceeded(4096)
            val delayMs = delays[prompt]
            if (delayMs == null) {
                emitAll(fake.generate(request))
            } else {
                repeat(4) { delay(delayMs); emit(GenerationEvent.Token("x")) }
                emit(GenerationEvent.Done(FinishReason.STOP, Usage(1_100, 4)))
            }
        }
    }

    /** Reports a fixed number of input tokens in the Done event. */
    private class PromptTokensBackend(private val fake: FakeBackend, private val promptTokens: Int) : InferenceBackend by fake {
        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            fake.generate(request).collect { event ->
                emit(if (event is GenerationEvent.Done) event.copy(usage = Usage(promptTokens, event.usage?.completionTokens ?: 0)) else event)
            }
        }
    }

    /** Delivers only one token: decode cannot be measured. */
    private class FailingTokensBackend(private val fake: FakeBackend, private val tokens: Int = 1) : InferenceBackend by fake {
        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            repeat(tokens) { emit(GenerationEvent.Token("x")) }
            emit(GenerationEvent.Done(FinishReason.STOP, Usage(10, tokens)))
        }
    }

    private class FailingLoadBackend(fake: FakeBackend, private val error: Exception) : InferenceBackend by fake {
        override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel =
            throw error
    }

    /** Reduces free memory on load by size × the accelerator's factor. Loading without unloading fails. */
    private class MemoryBackend(
        private val fake: FakeBackend,
        startFree: Long,
        private val growth: Map<Accelerator, Double>,
        private val size: Long,
    ) : InferenceBackend by fake {
        var free = startFree
            private set
        private var used = 0L

        override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel {
            check(used == 0L) { "previous candidate not unloaded" }
            return fake.load(model, preferred, cpuThreads, strict, options).also {
                used = (size * growth.getValue(preferred)).roundToLong()
                free -= used
            }
        }

        override suspend fun unload() {
            fake.unload()
            free += used
            used = 0
        }
    }

    /**
     * Memory that is consumed lazily: [loadBytes] on load, [runBytes] during the first generation after a load
     * (negative = memory returns). Unload gives everything back.
     */
    private class LazyMemoryBackend(
        private val fake: FakeBackend,
        startFree: Long,
        private val loadBytes: Map<Accelerator, Long>,
        private val runBytes: Map<Accelerator, Long>,
    ) : InferenceBackend by fake {
        var free = startFree
            private set
        private var used = 0L
        private var accelerator = CPU
        private var ran = false

        override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel =
            fake.load(model, preferred, cpuThreads, strict, options).also {
                accelerator = preferred
                ran = false
                val bytes = loadBytes.getValue(preferred)
                used += bytes
                free -= bytes
            }

        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
            if (!ran) {
                ran = true
                val bytes = runBytes.getValue(accelerator)
                used += bytes
                free -= bytes
            }
            fake.generate(request).collect { emit(it) }
        }

        override suspend fun unload() {
            fake.unload()
            free += used
            used = 0
        }
    }
}
