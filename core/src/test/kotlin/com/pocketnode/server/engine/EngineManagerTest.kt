package com.pocketnode.server.engine

import com.pocketnode.server.engine.GenerationEvent.Done
import com.pocketnode.server.engine.GenerationEvent.Started
import com.pocketnode.server.engine.GenerationEvent.Token
import com.pocketnode.server.profile.EngineChoice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EngineManagerTest {
    private val catalog = InMemoryModelCatalog(
        listOf(ModelFile("m1", "/models/m1.litertlm", 1), ModelFile("m2", "/models/m2.litertlm", 1)),
    )
    private val request = GenerationRequest(listOf(ChatMessage(Role.USER, "hi")))
    private val fullText = "Hello from PocketNode."
    private val m1Loaded = LoadedModel("m1", Accelerator.GPU, 4096)

    private suspend fun Flow<GenerationEvent>.text(): String =
        toList().filterIsInstance<Token>().joinToString("") { it.text }

    @Test
    fun `loads first catalog model when nothing loaded and model is null`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog)
        assertEquals(fullText, manager.generate(null, request).text())
        assertEquals(listOf("m1"), backend.loadCalls)
        assertEquals(LoadedModel("m1", Accelerator.GPU, 4096), manager.state.value.loaded)
    }

    @Test
    fun `uses loaded model when model is null`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog)
        manager.generate("m2", request).text()
        manager.generate(null, request).text()
        assertEquals(listOf("m2"), backend.loadCalls)
    }

    @Test
    fun `unknown model throws ModelNotFound`() = runTest {
        val manager = EngineManager(FakeBackend(), catalog)
        val error = assertFailsWith<EngineException.ModelNotFound> { manager.generate("does-not-exist", request).toList() }
        assertEquals("does-not-exist", error.modelId)
    }

    @Test
    fun `empty catalog throws NoModelAvailable`() = runTest {
        val manager = EngineManager(FakeBackend(), InMemoryModelCatalog(emptyList()))
        assertFailsWith<EngineException.NoModelAvailable> { manager.generate(null, request).toList() }
    }

    @Test
    fun `switches model when autoSwitch is on`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog)
        manager.generate("m1", request).text()
        manager.generate("m2", request).text()
        assertEquals(listOf("m1", "m2"), backend.loadCalls)
        assertEquals("m2", manager.state.value.loaded?.id)
    }

    @Test
    fun `autoSwitch off throws ModelNotLoaded for other model`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog, EngineConfig(autoSwitch = false))
        manager.generate("m1", request).text()
        assertFailsWith<EngineException.ModelNotLoaded> { manager.generate("m2", request).toList() }
        assertEquals("m1", manager.state.value.loaded?.id)
        assertEquals(listOf("m1"), backend.loadCalls)
    }

    @Test
    fun `runs one generation at a time`() = runTest {
        val backend = FakeBackend(tokenDelayMs = 10)
        val manager = EngineManager(backend, catalog)
        var maxActive = 0
        val texts = (1..3).map {
            async {
                manager.generate(null, request).toList().also { maxActive = maxOf(maxActive, backend.activeGenerations) }
                    .filterIsInstance<Token>().joinToString("") { it.text }
            }
        }
        launch { repeat(20) { maxActive = maxOf(maxActive, backend.activeGenerations); advanceTimeBy(5) } }
        assertEquals(List(3) { fullText }, texts.awaitAll())
        assertEquals(1, maxActive)
    }

    @Test
    fun `serves waiting requests in arrival order`() = runTest {
        val manager = EngineManager(FakeBackend(tokenDelayMs = 10), catalog)
        val log = mutableListOf<Int>()
        val jobs = (0..2).map { index -> launch { manager.generate(null, request).collect { log += index } } }
        jobs.forEach { it.join() }
        assertEquals(List(6) { 0 } + List(6) { 1 } + List(6) { 2 }, log)
    }

    @Test
    fun `sixth concurrent request throws QueueFull`() = runTest {
        val manager = EngineManager(FakeBackend(tokenDelayMs = 100), catalog)
        val jobs = (1..5).map { async { manager.generate(null, request).text() } }
        runCurrent()
        assertEquals(4, manager.state.value.waiting)
        assertTrue(manager.state.value.running)
        val error = assertFailsWith<EngineException.QueueFull> { manager.generate(null, request).toList() }
        assertEquals(5, error.retryAfterSeconds)
        assertEquals(List(5) { fullText }, jobs.awaitAll())
        assertEquals(0, manager.state.value.waiting)
    }

    @Test
    fun `admission check reports a full queue, the gate and a measurement without taking a place`() = runTest {
        var hot: EngineException? = null
        val manager = EngineManager(FakeBackend(tokenDelayMs = 100), catalog, EngineConfig(maxWaiting = 1), gate = { hot })
        assertNull(manager.admissionCheck())
        val running = async { manager.generate(null, request).text() }
        runCurrent()
        // One running, no one waiting: there is still a place.
        assertNull(manager.admissionCheck())
        val waiting = async { manager.generate(null, request).text() }
        runCurrent()
        assertIs<EngineException.QueueFull>(manager.admissionCheck())
        // Checking took no place: the two admitted requests finish, and afterwards there is room again.
        assertEquals(1, manager.state.value.waiting)
        hot = EngineException.TooHot(30)
        assertIs<EngineException.TooHot>(manager.admissionCheck())
        hot = null
        assertEquals(listOf(fullText, fullText), listOf(running, waiting).awaitAll())
        assertNull(manager.admissionCheck())
        val work = async { manager.exclusive { delay(1_000) } }
        runCurrent()
        assertIs<EngineException.Optimizing>(manager.admissionCheck())
        work.await()
        assertNull(manager.admissionCheck())
    }

    @Test
    fun `cancelled waiting request frees its slot`() = runTest {
        val manager = EngineManager(FakeBackend(tokenDelayMs = 100), catalog, EngineConfig(maxWaiting = 1))
        val running = async { manager.generate(null, request).text() }
        runCurrent()
        val waiting = launch { manager.generate(null, request).toList() }
        runCurrent()
        assertEquals(1, manager.state.value.waiting)
        waiting.cancelAndJoin()
        assertEquals(0, manager.state.value.waiting)
        val next = async { manager.generate(null, request).text() }
        assertEquals(fullText, running.await())
        assertEquals(fullText, next.await())
    }

    @Test
    fun `cancelled running request stops backend and serves next`() = runTest {
        val backend = FakeBackend(tokenDelayMs = 100)
        val manager = EngineManager(backend, catalog)
        val running = launch { manager.generate(null, request).toList() }
        runCurrent()
        val next = async { manager.generate(null, request).text() }
        runCurrent()
        assertEquals(1, backend.activeGenerations)
        running.cancelAndJoin()
        assertEquals(fullText, next.await())
        assertEquals(0, backend.activeGenerations)
        assertFalse(manager.state.value.running)
    }

    @Test
    fun `backend failure mid stream frees the queue`() = runTest {
        val backend = FakeBackend(failAfterTokens = 1)
        val manager = EngineManager(backend, catalog)
        val seen = mutableListOf<GenerationEvent>()
        assertFailsWith<IllegalStateException> { manager.generate(null, request).collect { seen += it } }
        assertEquals(listOf(Started(m1Loaded), Token("Hello")), seen)
        assertFalse(manager.state.value.running)
        backend.failAfterTokens = null
        assertEquals(fullText, manager.generate(null, request).text())
    }

    @Test
    fun `failed load leaves no model loaded and retries later`() = runTest {
        val backend = FakeBackend(failLoadFor = setOf("m2"))
        val manager = EngineManager(backend, catalog)
        manager.generate("m1", request).text()
        val error = assertFailsWith<EngineException.ModelLoadFailed> { manager.generate("m2", request).toList() }
        assertEquals("m2", error.modelId)
        assertNull(manager.state.value.loaded)
        assertNull(manager.state.value.loading)
        val lastError = assertNotNull(manager.state.value.lastError)
        assertEquals("model_load_failed", lastError.code)
        assertEquals("m2", lastError.modelId)
        assertNotNull(lastError.causeMessage)
        assertFalse(manager.state.value.running)
        assertEquals(fullText, manager.generate("m1", request).text())
        assertEquals(listOf("m1", "m2", "m1"), backend.loadCalls)
        assertNull(manager.state.value.lastError)
    }

    @Test
    fun `gate rejection throws Unavailable before queueing`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog, gate = { EngineException.Unavailable("Device too hot", 30) })
        val error = assertFailsWith<EngineException.Unavailable> { manager.generate(null, request).toList() }
        assertEquals(30, error.retryAfterSeconds)
        assertEquals(0, manager.state.value.waiting)
        assertEquals(emptyList(), backend.loadCalls)
    }

    @Test
    fun `waiting requests are rejected when the gate closes while they wait`() = runTest {
        var hot: EngineException? = null
        val backend = FakeBackend(tokens = List(5) { "x" }, tokenDelayMs = 100)
        val manager = EngineManager(backend, catalog, gate = { hot })
        val first = async { runCatching { manager.generate("m1", request).toList() } }
        runCurrent()
        val second = async { runCatching { manager.generate("m1", request).toList() } }
        runCurrent()
        assertEquals(1, manager.state.value.waiting)
        hot = EngineException.TooHot(30)
        assertTrue(first.await().isSuccess)
        assertIs<EngineException.TooHot>(second.await().exceptionOrNull())
        assertEquals(1, manager.state.value.finished)
    }

    @Test
    fun `applies maxTokens and stop from request`() = runTest {
        val manager = EngineManager(FakeBackend(), catalog)
        val limited = manager.generate(null, request.copy(maxTokens = 2)).toList()
        assertEquals(listOf(Started(m1Loaded), Token("Hello"), Token(" from"), Done(FinishReason.LENGTH, null)), limited)
        val stopped = manager.generate(null, request.copy(stop = listOf("Pocket"))).text()
        assertEquals("Hello from ", stopped)
    }

    @Test
    fun `state reflects loading running and waiting`() = runTest {
        val manager = EngineManager(FakeBackend(tokenDelayMs = 10), catalog)
        val states = mutableListOf<EngineState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.state.toList(states) }
        assertEquals(EngineState(), manager.state.value)
        manager.generate("m1", request).text()
        assertTrue(states.any { it.loading == "m1" && it.loaded == null })
        assertTrue(states.any { it.running && it.loaded?.id == "m1" && it.loading == null })
        assertEquals(m1Loaded, manager.state.value.loaded)
        assertFalse(manager.state.value.running)
        assertEquals(0, manager.state.value.waiting)
    }

    @Test
    fun `load and unload change state`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog)
        manager.load("m2")
        assertEquals("m2", manager.state.value.loaded?.id)
        manager.unload()
        assertNull(manager.state.value.loaded)
        assertFailsWith<EngineException.ModelNotFound> { manager.load("fehlt") }
    }

    @Test
    fun `first event is Started with the loaded model`() = runTest {
        val events = EngineManager(FakeBackend(), catalog).generate("m2", request).toList()
        assertEquals(Started(LoadedModel("m2", Accelerator.GPU, 4096)), events.first())
        assertEquals(1, events.count { it is Started })
    }

    @Test
    fun `cancelled load unloads the backend`() = runTest {
        val backend = FakeBackend(loadDelayMs = 100)
        val manager = EngineManager(backend, catalog)
        val job = launch { manager.generate("m1", request).toList() }
        runCurrent()
        assertEquals("m1", manager.state.value.loading)
        job.cancelAndJoin()
        assertEquals(1, backend.unloadCalls)
        assertNull(manager.state.value.loaded)
        assertNull(manager.state.value.loading)
        assertEquals(fullText, manager.generate("m1", request).text())
    }

    @Test
    fun `loading state carries the required bytes and clears after load, failure and cancel`() = runTest {
        val expected = com.pocketnode.server.hardware.requiredMemoryBytes(catalog.find("m1")!!, 3.0)
        val backend = FakeBackend(loadDelayMs = 100, failLoadFor = setOf("m2"))
        val manager = EngineManager(backend, catalog, choiceFor = { EngineChoice(Accelerator.GPU, 4, 3.0) })
        assertNull(manager.state.value.loadingRequiredBytes)

        // success
        val ok = launch { manager.load("m1") }
        runCurrent()
        assertEquals("m1", manager.state.value.loading)
        assertEquals(expected, manager.state.value.loadingRequiredBytes)
        ok.join()
        assertNull(manager.state.value.loading)
        assertNull(manager.state.value.loadingRequiredBytes)

        // failure
        val failing = launch { runCatching { manager.load("m2") } }
        runCurrent()
        assertEquals("m2", manager.state.value.loading)
        assertNotNull(manager.state.value.loadingRequiredBytes)
        failing.join()
        assertNull(manager.state.value.loading)
        assertNull(manager.state.value.loadingRequiredBytes)

        // cancel
        val cancelled = launch { manager.load("m1") }
        runCurrent()
        assertNotNull(manager.state.value.loadingRequiredBytes)
        cancelled.cancelAndJoin()
        assertNull(manager.state.value.loading)
        assertNull(manager.state.value.loadingRequiredBytes)
    }

    @Test
    fun `load start RSS is captured once when the load begins and cleared afterwards`() = runTest {
        var rss = 1_000L
        var reads = 0
        val manager = EngineManager(FakeBackend(loadDelayMs = 100), catalog, processMemoryBytes = { reads++; rss })
        val job = launch { manager.load("m1") }
        runCurrent()
        rss = 9_000L
        advanceTimeBy(50)
        assertEquals(1_000L, manager.state.value.loadStartRssBytes)
        assertEquals(1, reads)
        job.join()
        assertNull(manager.state.value.loadStartRssBytes)
    }

    @Test
    fun `loading required bytes stay cleared after exclusive work`() = runTest {
        val manager = EngineManager(FakeBackend(loadDelayMs = 50), catalog)
        manager.exclusive { engine -> engine.load(catalog.find("m1")!!, Accelerator.GPU, 4) }
        assertNull(manager.state.value.loading)
        assertNull(manager.state.value.loadingRequiredBytes)
        assertFalse(manager.state.value.optimizing)
    }

    @Test
    fun `lastTokensPerSecond is set after a generation`() = runTest {
        val manager = EngineManager(
            FakeBackend(tokenDelayMs = 10),
            catalog,
            nanoTime = { testScheduler.currentTime * 1_000_000 },
        )
        assertNull(manager.state.value.lastTokensPerSecond)
        manager.generate(null, request).text()
        // 4 tokens 10 ms apart: 3 tokens in 30 ms after the first.
        assertEquals(100.0, manager.state.value.lastTokensPerSecond!!, 0.001)
    }

    @Test
    fun `lastTokensPerSecond keeps its value after a one token generation`() = runTest {
        val backend = FakeBackend(tokenDelayMs = 10)
        val manager = EngineManager(backend, catalog, nanoTime = { testScheduler.currentTime * 1_000_000 })
        manager.generate(null, request).text()
        manager.generate(null, request.copy(maxTokens = 1)).text()
        assertEquals(100.0, manager.state.value.lastTokensPerSecond!!, 0.001)
    }

    @Test
    fun `tool-only answer passes ToolCalls through and keeps lastTokensPerSecond`() = runTest {
        val backend = FakeBackend(tokenDelayMs = 10)
        val manager = EngineManager(backend, catalog, nanoTime = { testScheduler.currentTime * 1_000_000 })
        manager.generate(null, request).text()
        val toolRequest = GenerationRequest(
            listOf(ChatMessage(Role.USER, "use tool f")),
            tools = listOf(ToolSpec("f", null, null)),
        )
        val events = manager.generate(null, toolRequest).toList()
        assertEquals(1, events.count { it is GenerationEvent.ToolCalls })
        assertEquals("f", events.filterIsInstance<GenerationEvent.ToolCalls>().single().calls.single().name)
        assertEquals(100.0, manager.state.value.lastTokensPerSecond!!, 0.001)
    }

    @Test
    fun `request without model after a failed load uses the last good model`() = runTest {
        // m1 is first in the catalog and broken. Without the remembered model every request without `model` would end up at m1 again.
        val backend = FakeBackend(failLoadFor = setOf("m1"))
        val manager = EngineManager(backend, catalog)
        manager.generate("m2", request).text()
        assertFailsWith<EngineException.ModelLoadFailed> { manager.generate("m1", request).toList() }
        assertEquals(fullText, manager.generate(null, request).text())
        assertEquals(listOf("m2", "m1", "m2"), backend.loadCalls)
    }

    @Test
    fun `backend that enforces max tokens keeps its usage`() = runTest {
        val manager = EngineManager(FakeBackend(enforcesMaxTokens = true), catalog)
        val events = manager.generate(null, request.copy(maxTokens = 2)).toList()
        assertEquals(listOf(Started(m1Loaded), Token("Hello"), Token(" from"), Done(FinishReason.LENGTH, Usage(1, 2))), events)
    }

    @Test
    fun `abortRunning ends the running generation with the error`() = runTest {
        val manager = EngineManager(FakeBackend(tokenDelayMs = 50), catalog)
        val seen = mutableListOf<GenerationEvent>()
        val error = assertFailsWith<EngineException.TooHot> {
            manager.generate(null, request).collect { event ->
                seen += event
                if (event is Token) manager.abortRunning(EngineException.TooHot(30))
            }
        }
        assertEquals(30, error.retryAfterSeconds)
        assertEquals(listOf(Started(m1Loaded), Token("Hello")), seen)
        assertFalse(manager.state.value.running)
    }

    @Test
    fun `abortRunning does not affect the next request`() = runTest {
        val manager = EngineManager(FakeBackend(tokenDelayMs = 50), catalog)
        assertFailsWith<EngineException.TooHot> {
            manager.generate(null, request).collect { if (it is Token) manager.abortRunning(EngineException.TooHot(30)) }
        }
        assertEquals(fullText, manager.generate(null, request).text())
    }

    @Test
    fun `abortRunning without running generation is a no-op`() = runTest {
        val manager = EngineManager(FakeBackend(), catalog)
        manager.abortRunning(EngineException.TooHot(30))
        assertEquals(fullText, manager.generate(null, request).text())
    }

    private val mib = 1024L * 1024
    private val bigCatalog = InMemoryModelCatalog(
        listOf(ModelFile("small", "/small", 1000 * mib), ModelFile("large", "/large", 4000 * mib)),
    )

    @Test
    fun `too large model is rejected and the old model stays loaded`() = runTest {
        val backend = FakeBackend()
        // small needs 1712 MiB, large 5312 MiB. Loading small takes 1200 MiB (factor 1.2, as estimated).
        // Free after it: 3000 MiB, with small unloaded 4712 MiB.
        val eating = MemoryEatingBackend(backend, free = 4200 * mib, drop = 1200 * mib)
        val manager = EngineManager(eating, bigCatalog, availableMemoryBytes = { eating.free })
        manager.generate("small", request).text()
        val error = assertFailsWith<EngineException.InsufficientMemory> { manager.generate("large", request).toList() }
        assertEquals("large", error.modelId)
        assertEquals(5312, error.requiredMb)
        assertEquals(4712, error.availableMb)
        assertEquals("small", manager.state.value.loaded?.id)
        assertEquals(listOf("small"), backend.loadCalls)
        assertEquals(0, backend.unloadCalls)
        assertEquals(fullText, manager.generate("small", request).text())
    }

    @Test
    fun `memory of the loaded model counts as available for a switch`() = runTest {
        // Free after small (which takes 1200 MiB, factor 1.2): 3700 MiB. large needs 5312 MiB; with small (1712 MiB)
        // unloaded that is 5412 MiB.
        val eating = MemoryEatingBackend(free = 4900 * mib, drop = 1200 * mib)
        val manager = EngineManager(eating, bigCatalog, availableMemoryBytes = { eating.free })
        manager.generate("small", request).text()
        manager.generate("large", request).text()
        assertEquals("large", manager.state.value.loaded?.id)
    }

    @Test
    fun `no memory source means no check`() = runTest {
        val manager = EngineManager(FakeBackend(), bigCatalog)
        manager.generate("large", request).text()
        assertEquals("large", manager.state.value.loaded?.id)
    }

    @Test
    fun `choice from the profile decides accelerator and threads`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(
            backend,
            catalog,
            EngineConfig(preferred = Accelerator.GPU, cpuThreads = 4),
            choiceFor = { file -> if (file.id == "m1") EngineChoice(Accelerator.CPU, 6, 1.2) else null },
        )
        manager.generate("m1", request).text()
        assertEquals(Accelerator.CPU, backend.lastPreferred)
        assertEquals(6, backend.lastCpuThreads)
        assertEquals(false, backend.lastStrict)
        assertEquals(Accelerator.CPU, manager.state.value.loaded?.accelerator)
        // Without a profile choice the configuration applies.
        manager.generate("m2", request).text()
        assertEquals(Accelerator.GPU, backend.lastPreferred)
        assertEquals(4, backend.lastCpuThreads)
    }

    @Test
    fun `engine manager loads with the profile's options`() = runTest {
        val backend = FakeBackend()
        val withOptions = EngineChoice(Accelerator.CPU, 6, 1.2, speculativeDecoding = true, ynnpack = true)
        val manager = EngineManager(backend, catalog, choiceFor = { file -> if (file.id == "m1") withOptions else null })
        manager.generate("m1", request).text()
        assertEquals(EngineOptions(speculativeDecoding = true, ynnpack = true), backend.loadOptions.last())
        // Without a profile: all options off.
        manager.generate("m2", request).text()
        assertEquals(EngineOptions(), backend.loadOptions.last())
        // An explicit load uses them too.
        manager.load("m1")
        assertEquals(EngineOptions(speculativeDecoding = true, ynnpack = true), backend.loadOptions.last())
        assertEquals(3, backend.loadOptions.size)
    }

    @Test
    fun `state records the requested accelerator next to the loaded one`() = runTest {
        // The GPU is missing: the backend falls back to the CPU. The overview compares requested and actual.
        val backend = FakeBackend(supported = setOf(Accelerator.CPU))
        val manager = EngineManager(
            backend,
            catalog,
            EngineConfig(preferred = Accelerator.GPU, cpuThreads = 4),
            choiceFor = { file -> if (file.id == "m1") EngineChoice(Accelerator.CPU, 6, 1.2) else null },
        )
        manager.load("m1")
        assertEquals(Accelerator.CPU, manager.state.value.requestedAccelerator)
        assertEquals(Accelerator.CPU, manager.state.value.loaded?.accelerator)
        manager.load("m2")
        assertEquals(Accelerator.GPU, manager.state.value.requestedAccelerator)
        assertEquals(Accelerator.CPU, manager.state.value.loaded?.accelerator)
    }

    @Test
    fun `profile memory factor is used for the memory check`() = runTest {
        // small needs 1712 MiB with factor 1.2, 3512 MiB with factor 3.0. Free: 2000 MiB.
        val withDefault = EngineManager(FakeBackend(), bigCatalog, availableMemoryBytes = { 2000 * mib })
        withDefault.generate("small", request).text()
        assertEquals("small", withDefault.state.value.loaded?.id)

        val backend = FakeBackend()
        val manager = EngineManager(
            backend,
            bigCatalog,
            availableMemoryBytes = { 2000 * mib },
            choiceFor = { EngineChoice(Accelerator.GPU, 4, 3.0) },
        )
        val error = assertFailsWith<EngineException.InsufficientMemory> { manager.generate("small", request).toList() }
        assertEquals(3512, error.requiredMb)
        assertEquals(2000, error.availableMb)
        assertEquals(emptyList(), backend.loadCalls)
    }

    @Test
    fun `memory of the loaded model is reclaimed with its own factor`() = runTest {
        // small with factor 3.0 needs 3512 MiB, and its load really takes 3000 MiB. After that 2000 MiB are still free.
        // large needs 5312 MiB: 2000 + 3512 = 5512 is enough, with factor 1.2 (2000 + 1712 = 3712) it is not.
        val eating = MemoryEatingBackend(free = 5000 * mib, drop = 3000 * mib)
        val manager = EngineManager(
            eating,
            bigCatalog,
            availableMemoryBytes = { eating.free },
            choiceFor = { file -> if (file.id == "small") EngineChoice(Accelerator.GPU, 4, 3.0) else null },
        )
        manager.load("small")
        eating.free = 2000 * mib
        manager.generate("large", request).text()
        assertEquals("large", manager.state.value.loaded?.id)
    }

    @Test
    fun `memory of the loaded model is reclaimed even after it left the catalog`() = runTest {
        // The model folder was removed or changed: the loaded model is no longer in the catalog.
        // small needs 1712 MiB, large 5312 MiB. Free after small is gone from the catalog: 3700 MiB.
        // 3700 + 1712 = 5412 is enough, without the reclaimable memory (3700) it is not.
        val models = mutableListOf(ModelFile("small", "/small", 1000 * mib), ModelFile("large", "/large", 4000 * mib))
        val dynamic = object : ModelCatalog {
            override fun list() = models.toList()
            override fun find(id: String) = models.firstOrNull { it.id == id }
        }
        // Loading small takes 1200 MiB (factor 1.2, as estimated).
        val eating = MemoryEatingBackend(free = 4000 * mib, drop = 1200 * mib)
        val manager = EngineManager(eating, dynamic, availableMemoryBytes = { eating.free })
        manager.load("small")
        models.removeAll { it.id == "small" }
        eating.free = 3700 * mib
        manager.load("large")
        assertEquals("large", manager.state.value.loaded?.id)
    }

    private val gib = 1024L * 1024 * 1024
    private val qwenSize = (6.03 * gib).toLong()
    private val qwenCatalog = InMemoryModelCatalog(listOf(ModelFile("qwen", "/qwen", qwenSize), ModelFile("small", "/small", 1000 * mib)))

    /** A backend whose load takes [drop] bytes of free memory and adds [rssGrowth] bytes to the process, like a real load. */
    private class MemoryEatingBackend(
        val fake: FakeBackend = FakeBackend(),
        var free: Long,
        var rss: Long = 0,
        val drop: Long,
        val rssGrowth: Long = 0,
    ) : InferenceBackend by fake {
        override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions): LoadedModel {
            free -= drop
            rss += rssGrowth
            return fake.load(model, preferred, cpuThreads, strict, options)
        }
    }

    private class Logged(val level: com.pocketnode.server.api.ServerLog.Level, val message: String)

    @Test
    fun `skipMemoryCheck loads despite a shortage`() = runTest {
        // qwen needs 6.03 GiB x 1.2 + 512 MiB = 7.74 GiB; free are 7.3 GiB.
        val logs = mutableListOf<Logged>()
        val backend = FakeBackend()
        val manager = EngineManager(
            backend, qwenCatalog, availableMemoryBytes = { (7.3 * gib).toLong() },
            log = { level, message, _ -> logs += Logged(level, message) },
        )
        assertFailsWith<EngineException.InsufficientMemory> { manager.load("qwen") }
        assertEquals(emptyList(), backend.loadCalls)
        assertTrue(logs.isEmpty())
        manager.load("qwen", skipMemoryCheck = true)
        assertEquals("qwen", manager.state.value.loaded?.id)
        val skipped = logs.filter { "memory check skipped" in it.message }
        assertEquals(1, skipped.size, logs.joinToString { it.message })
        assertEquals(com.pocketnode.server.api.ServerLog.Level.WARN, skipped.single().level)
    }

    @Test
    fun `a successful load records the measured factor`() = runTest {
        val measurements = InMemoryMeasurements()
        val backend = MemoryEatingBackend(free = 20 * gib, drop = (4.8 * gib).toLong())
        val manager = EngineManager(backend, qwenCatalog, availableMemoryBytes = { backend.free }, measurements = measurements)
        manager.load("qwen")
        val expected = com.pocketnode.server.profile.memoryFactor((4.8 * gib).toLong(), qwenSize)
        // FakeBackend loads with a context of 4096 tokens.
        assertEquals(expected, measurements.factorFor(MeasurementKey("qwen", qwenSize, 4096)))
    }

    @Test
    fun `the larger of free-memory drop and process growth counts`() = runTest {
        val measurements = InMemoryMeasurements()
        val backend = MemoryEatingBackend(free = 20 * gib, drop = 2 * gib, rssGrowth = 9 * gib)
        val manager = EngineManager(
            backend, qwenCatalog, availableMemoryBytes = { backend.free }, measurements = measurements,
            processMemoryBytes = { backend.rss },
        )
        manager.load("qwen")
        val expected = com.pocketnode.server.profile.memoryFactor(9 * gib, qwenSize)
        assertEquals(expected, measurements.factorFor(MeasurementKey("qwen", qwenSize, 4096)))
    }

    @Test
    fun `nothing is recorded without any memory reading`() = runTest {
        val measurements = object : MemoryMeasurements {
            val records = mutableListOf<MeasurementKey>()
            override fun factorFor(key: MeasurementKey): Double? = null
            override fun record(key: MeasurementKey, factor: Double) { records += key }
        }
        val manager = EngineManager(FakeBackend(), qwenCatalog, measurements = measurements)
        manager.load("qwen")
        assertEquals(emptyList(), measurements.records)
    }

    @Test
    fun `a switch reclaims what the loaded model measured, not the estimate`() = runTest {
        // small (1000 MiB) is estimated at 1712 MiB but measured at 300 MiB growth: factor 1.0, so 1512 MiB.
        // large needs 5312 MiB; free after the load 3700 MiB: with the estimate 5412 would pass, measured 5212 does not.
        val backend = MemoryEatingBackend(free = 10 * gib, drop = 300 * mib)
        val manager = EngineManager(backend, bigCatalog, availableMemoryBytes = { backend.free })
        manager.load("small")
        backend.free = 3700 * mib
        val error = assertFailsWith<EngineException.InsufficientMemory> { manager.load("large") }
        assertEquals(5212, error.availableMb)
        assertEquals("small", manager.state.value.loaded?.id)
    }

    @Test
    fun `the measured factor is used next time`() = runTest {
        val measurements = InMemoryMeasurements()
        measurements.record(MeasurementKey("qwen", qwenSize, 16384), com.pocketnode.server.profile.memoryFactor((4.8 * gib).toLong(), qwenSize))
        val manager = EngineManager(
            FakeBackend(), qwenCatalog, availableMemoryBytes = { (7.3 * gib).toLong() },
            measurements = measurements, contextTokens = { 16384 },
        )
        manager.load("qwen")
        assertEquals("qwen", manager.state.value.loaded?.id)
    }

    @Test
    fun `the model's own profile measurement wins over a remembered factor`() = runTest {
        val measurements = InMemoryMeasurements()
        measurements.record(MeasurementKey("qwen", qwenSize, 16384), 1.0)
        val manager = EngineManager(
            FakeBackend(), qwenCatalog, availableMemoryBytes = { (7.3 * gib).toLong() },
            measurements = measurements, contextTokens = { 16384 },
            choiceFor = { EngineChoice(Accelerator.GPU, 4, 1.5, measuredForModel = true) },
        )
        val error = assertFailsWith<EngineException.InsufficientMemory> { manager.load("qwen") }
        assertEquals(((qwenSize * 1.5).toLong() + 512 * mib) / mib, error.requiredMb)
    }

    @Test
    fun `a remembered factor wins over a device default or an accelerator setting`() = runTest {
        // The profile's device default (or the GPU/CPU setting) is not a measurement of this model.
        val measurements = InMemoryMeasurements()
        measurements.record(MeasurementKey("qwen", qwenSize, 16384), 1.0)
        val manager = EngineManager(
            FakeBackend(), qwenCatalog, availableMemoryBytes = { (7.3 * gib).toLong() },
            measurements = measurements, contextTokens = { 16384 },
            choiceFor = { EngineChoice(Accelerator.GPU, 4, 1.5) },
        )
        manager.load("qwen")
        assertEquals("qwen", manager.state.value.loaded?.id)
    }

    @Test
    fun `without a remembered factor the device default still applies`() = runTest {
        val manager = EngineManager(
            FakeBackend(), qwenCatalog, availableMemoryBytes = { (7.3 * gib).toLong() },
            measurements = InMemoryMeasurements(), contextTokens = { 16384 },
            choiceFor = { EngineChoice(Accelerator.GPU, 4, 1.5) },
        )
        val error = assertFailsWith<EngineException.InsufficientMemory> { manager.load("qwen") }
        assertEquals(((qwenSize * 1.5).toLong() + 512 * mib) / mib, error.requiredMb)
    }

    @Test
    fun `a different context is a different key`() = runTest {
        val measurements = InMemoryMeasurements()
        measurements.record(MeasurementKey("qwen", qwenSize, 16384), 1.0)
        var context = 65536
        val manager = EngineManager(
            FakeBackend(), qwenCatalog, availableMemoryBytes = { (7.3 * gib).toLong() },
            measurements = measurements, contextTokens = { context },
        )
        assertFailsWith<EngineException.InsufficientMemory> { manager.load("qwen") }
        context = 16384
        manager.load("qwen")
        assertEquals("qwen", manager.state.value.loaded?.id)
    }

    @Test
    fun `a load that ends up with another context is also remembered for the requested one`() = runTest {
        // The model fixes its context (or stepped down): a load requested at 16384 runs at 4096 again next time.
        val measurements = InMemoryMeasurements()
        val backend = MemoryEatingBackend(free = 20 * gib, drop = (4.8 * gib).toLong())
        val manager = EngineManager(
            backend, qwenCatalog, availableMemoryBytes = { backend.free }, measurements = measurements, contextTokens = { 16384 },
        )
        manager.load("qwen")
        val expected = com.pocketnode.server.profile.memoryFactor((4.8 * gib).toLong(), qwenSize)
        assertEquals(expected, measurements.factorFor(MeasurementKey("qwen", qwenSize, 4096)))
        assertEquals(expected, measurements.factorFor(MeasurementKey("qwen", qwenSize, 16384)))
    }

    @Test
    fun `requests never skip the memory check`() = runTest {
        // A model loaded anyway does not make the automatic switch skip the check.
        val manager = EngineManager(FakeBackend(), qwenCatalog, availableMemoryBytes = { 100 * mib })
        manager.load("small", skipMemoryCheck = true)
        assertFailsWith<EngineException.InsufficientMemory> { manager.generate("qwen", request).toList() }
        assertEquals("small", manager.state.value.loaded?.id)
    }

    @Test
    fun `strict load does not fall back`() = runTest {
        val backend = FakeBackend(failAccelerators = setOf(Accelerator.GPU))
        val manager = EngineManager(backend, catalog)
        val file = catalog.find("m1")!!
        manager.exclusive { engine ->
            assertFailsWith<IllegalStateException> { engine.load(file, Accelerator.GPU, 4, strict = true) }
            assertEquals(true, backend.lastStrict)
            assertEquals(Accelerator.CPU, engine.load(file, Accelerator.GPU, 4, strict = false).accelerator)
            assertEquals(false, backend.lastStrict)
        }
        // In normal operation the engine still falls back to the CPU.
        manager.generate("m1", request).text()
        assertEquals(Accelerator.CPU, manager.state.value.loaded?.accelerator)
    }

    @Test
    fun `requests during exclusive work get optimizing`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog)
        val work = async { manager.exclusive { delay(1_000); "fertig" } }
        runCurrent()
        assertTrue(manager.state.value.optimizing)
        val error = assertFailsWith<EngineException.Optimizing> { manager.generate(null, request).toList() }
        assertEquals(30, error.retryAfterSeconds)
        assertEquals(0, manager.state.value.waiting)
        assertEquals("fertig", work.await())
        assertFalse(manager.state.value.optimizing)
        assertEquals(fullText, manager.generate(null, request).text())
    }

    @Test
    fun `exclusive waits for a running generation`() = runTest {
        val backend = FakeBackend(tokenDelayMs = 100)
        val manager = EngineManager(backend, catalog)
        val log = mutableListOf<String>()
        val running = async { manager.generate("m1", request).text().also { log += "generation" } }
        runCurrent()
        assertTrue(manager.state.value.running)
        var started = 0
        val work = async {
            manager.exclusive(onStart = { started++; log += "start" }) { engine ->
                assertEquals(0, backend.activeGenerations)
                assertNull(manager.state.value.loaded)
                log += "block"
                engine.name
            }
        }
        runCurrent()
        assertTrue(manager.state.value.optimizing)
        assertEquals(0, started)
        assertEquals(fullText, running.await())
        assertEquals("Fake", work.await())
        assertEquals(listOf("generation", "start", "block"), log)
        assertEquals(1, started)
    }

    @Test
    fun `requests already waiting are rejected with optimizing`() = runTest {
        val backend = FakeBackend(tokenDelayMs = 100)
        val manager = EngineManager(backend, catalog)
        val running = async { manager.generate("m1", request).text() }
        runCurrent()
        val waiting = async { runCatching { manager.generate("m1", request).toList() } }
        runCurrent()
        assertEquals(1, manager.state.value.waiting)
        val blockRan = CompletableDeferred<Unit>()
        val work = async { manager.exclusive { blockRan.complete(Unit) } }
        assertEquals(fullText, running.await())
        val error = waiting.await().exceptionOrNull()
        assertIs<EngineException.Optimizing>(error)
        work.await()
        assertTrue(blockRan.isCompleted)
        assertEquals(1, manager.state.value.finished)
    }

    @Test
    fun `exclusive leaves nothing loaded and clears the flag after an exception`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog)
        manager.generate("m1", request).text()
        val unloadsBefore = backend.unloadCalls
        assertFailsWith<IllegalStateException> {
            manager.exclusive { engine ->
                engine.load(catalog.find("m2")!!, Accelerator.GPU, 4)
                error("measurement broken")
            }
        }
        assertNull(manager.state.value.loaded)
        assertFalse(manager.state.value.optimizing)
        assertTrue(backend.unloadCalls > unloadsBefore)
        assertEquals(fullText, manager.generate("m1", request).text())
    }

    @Test
    fun `cancelled exclusive work clears the flag and unloads`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog)
        val work = launch { manager.exclusive { awaitForever() } }
        runCurrent()
        assertTrue(manager.state.value.optimizing)
        work.cancelAndJoin()
        assertFalse(manager.state.value.optimizing)
        assertNull(manager.state.value.loaded)
        assertEquals(1, backend.unloadCalls)
        assertEquals(fullText, manager.generate("m1", request).text())
    }

    @Test
    fun `token delay per accelerator follows the loaded model`() = runTest {
        val backend = FakeBackend(tokenDelayMs = 10, tokenDelayMsFor = mapOf(Accelerator.CPU to 50))
        val manager = EngineManager(
            backend,
            catalog,
            nanoTime = { testScheduler.currentTime * 1_000_000 },
            choiceFor = { file -> if (file.id == "m2") EngineChoice(Accelerator.CPU, 4, 1.2) else null },
        )
        manager.generate("m1", request).text()
        assertEquals(100.0, manager.state.value.lastTokensPerSecond!!, 0.001)
        manager.generate("m2", request).text()
        assertEquals(20.0, manager.state.value.lastTokensPerSecond!!, 0.001)
    }

    private suspend fun awaitForever(): Nothing = kotlinx.coroutines.awaitCancellation()

    private val image = ImageInput.of(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 1), "image/png")
    private val imageRequest = GenerationRequest(listOf(ChatMessage(Role.USER, "What is this?", images = listOf(image))))

    @Test
    fun `image request to a text model is refused before any load`() = runTest {
        // m1 can read images, m2 cannot; m1 is loaded and m2 is the target of an automatic switch.
        val backend = FakeBackend(vision = true, textOnlyModels = setOf("m2"))
        val manager = EngineManager(backend, catalog)
        manager.generate("m1", request).text()
        assertEquals(true, manager.state.value.loaded?.vision)

        assertIs<EngineException.ImagesNotSupported>(manager.imageRejection("m2"))
        assertNull(manager.imageRejection("m1"))
        // Without a model id the target is the loaded model.
        assertNull(manager.imageRejection(null))
        val error = assertFailsWith<EngineException.ImagesNotSupported> { manager.generate("m2", imageRequest).toList() }
        assertEquals("m2", error.modelId)
        assertEquals(listOf("m1"), backend.loadCalls)
        assertEquals("m1", manager.state.value.loaded?.id)
        assertEquals(1, backend.generateCalls)

        // Nothing loaded: the target is the first catalog model, read from its file.
        val textOnly = FakeBackend()
        val idle = EngineManager(textOnly, catalog)
        assertIs<EngineException.ImagesNotSupported>(idle.imageRejection(null))
        assertFailsWith<EngineException.ImagesNotSupported> { idle.generate(null, imageRequest).toList() }
        assertEquals(emptyList(), textOnly.loadCalls)
        // Text requests to the text model are unaffected.
        assertEquals(fullText, idle.generate(null, request).text())
        // Unknown targets are left to generate, which reports them as before.
        assertNull(idle.imageRejection("does-not-exist"))
        assertNull(EngineManager(textOnly, InMemoryModelCatalog(emptyList())).imageRejection(null))
    }

    @Test
    fun `image request to the loaded vision model reaches the backend with bytes`() = runTest {
        val fake = FakeBackend(vision = true)
        val seen = mutableListOf<GenerationRequest>()
        val backend = object : InferenceBackend by fake {
            override fun generate(request: GenerationRequest) = fake.generate(request.also { seen += it })
        }
        val manager = EngineManager(backend, catalog)
        val text = manager.generate("m1", imageRequest).text()
        assertEquals("[images: 1 ${image.sha256.take(8)}] $fullText", text)
        val sent = seen.single().messages.single().images.single()
        assertTrue(sent.bytes.contentEquals(image.bytes))
        assertEquals(listOf("m1"), fake.loadCalls)
    }

    @Test
    fun `a vision failure at run time marks the loaded model text-only`() = runTest {
        val fake = FakeBackend(vision = true)
        val backend = object : InferenceBackend by fake {
            override fun generate(request: GenerationRequest) =
                if (request.messages.any { it.images.isNotEmpty() }) kotlinx.coroutines.flow.flow<GenerationEvent> { throw EngineException.ImagesNotSupported("m1") }
                else fake.generate(request)
        }
        val manager = EngineManager(backend, catalog)
        assertFailsWith<EngineException.ImagesNotSupported> { manager.generate("m1", imageRequest).toList() }
        assertEquals(false, manager.state.value.loaded?.vision)
        assertEquals(ModelCapabilities(vision = false), manager.capabilities(catalog.find("m1")!!))
        assertIs<EngineException.ImagesNotSupported>(manager.imageRejection("m1"))
        // Text keeps working on the same load.
        assertEquals(fullText, manager.generate("m1", request).text())
        assertEquals(listOf("m1"), fake.loadCalls)
    }

    @Test
    fun `a text follow-up whose history holds an image is an image request`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog)
        val followUp = GenerationRequest(
            listOf(ChatMessage(Role.USER, "What?", images = listOf(image)), ChatMessage(Role.ASSISTANT, "No idea."), ChatMessage(Role.USER, "Sure?")),
        )
        assertFailsWith<EngineException.ImagesNotSupported> { manager.generate("m1", followUp).toList() }
        assertEquals(emptyList(), backend.loadCalls)
    }

    @Test
    fun `the loaded model's actual vision wins over its file`() = runTest {
        // The file says vision, but the vision backend failed to start: the model was loaded text-only.
        val fake = FakeBackend(vision = true)
        val backend = object : InferenceBackend by fake {
            override suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean, options: EngineOptions) =
                fake.load(model, preferred, cpuThreads, strict, options).copy(vision = false)
        }
        val manager = EngineManager(backend, catalog)
        assertNull(manager.imageRejection("m1"))
        assertEquals(ModelCapabilities(vision = true), manager.capabilities(catalog.find("m1")!!))
        manager.generate("m1", request).text()
        assertIs<EngineException.ImagesNotSupported>(manager.imageRejection("m1"))
        assertEquals(ModelCapabilities(vision = false), manager.capabilities(catalog.find("m1")!!))
        assertEquals(ModelCapabilities(vision = true), manager.capabilities(catalog.find("m2")!!))
        // Generation checks again with the loaded model, so the image never reaches a model that cannot read it.
        assertFailsWith<EngineException.ImagesNotSupported> { manager.generate("m1", imageRequest).toList() }
        assertEquals(1, fake.generateCalls)
    }

    @Test
    fun `a smaller context found at run time shows in the state and is never raised`() = runTest {
        val fake = FakeBackend()
        var limit = 2048
        val backend = object : InferenceBackend by fake {
            override fun generate(request: GenerationRequest) =
                kotlinx.coroutines.flow.flow<GenerationEvent> { throw EngineException.ContextLengthExceeded(limit) }
        }
        val manager = EngineManager(backend, catalog)
        assertFailsWith<EngineException.ContextLengthExceeded> { manager.generate("m1", request).toList() }
        assertEquals(2048, manager.state.value.loaded?.contextTokens)
        limit = 8192
        assertFailsWith<EngineException.ContextLengthExceeded> { manager.generate("m1", request).toList() }
        assertEquals(2048, manager.state.value.loaded?.contextTokens)
    }
}
