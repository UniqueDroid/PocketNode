package com.pocketnode.server.engine

import com.pocketnode.server.engine.GenerationEvent.Done
import com.pocketnode.server.engine.GenerationEvent.Started
import com.pocketnode.server.engine.GenerationEvent.Token
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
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
    private val fullText = "Hallo von PocketNode."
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
        val error = assertFailsWith<EngineException.ModelNotFound> { manager.generate("gibt-es-nicht", request).toList() }
        assertEquals("gibt-es-nicht", error.modelId)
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
        assertEquals(listOf(Started(m1Loaded), Token("Hallo")), seen)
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
        assertNotNull(manager.state.value.lastError)
        assertFalse(manager.state.value.running)
        assertEquals(fullText, manager.generate("m1", request).text())
        assertEquals(listOf("m1", "m2", "m1"), backend.loadCalls)
        assertNull(manager.state.value.lastError)
    }

    @Test
    fun `gate rejection throws Unavailable before queueing`() = runTest {
        val backend = FakeBackend()
        val manager = EngineManager(backend, catalog, gate = { EngineException.Unavailable("Gerät zu heiß", 30) })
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
        assertEquals(listOf(Started(m1Loaded), Token("Hallo"), Token(" von"), Done(FinishReason.LENGTH, null)), limited)
        val stopped = manager.generate(null, request.copy(stop = listOf("Pocket"))).text()
        assertEquals("Hallo von ", stopped)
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
    fun `lastTokensPerSecond is set after a generation`() = runTest {
        val manager = EngineManager(
            FakeBackend(tokenDelayMs = 10),
            catalog,
            nanoTime = { testScheduler.currentTime * 1_000_000 },
        )
        assertNull(manager.state.value.lastTokensPerSecond)
        manager.generate(null, request).text()
        // 4 Tokens im Abstand von 10 ms: 3 Tokens in 30 ms nach dem ersten.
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
    fun `request without model after a failed load uses the last good model`() = runTest {
        // m1 steht im Katalog vorne und ist kaputt. Ohne Merker landete jede Anfrage ohne model wieder bei m1.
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
        assertEquals(listOf(Started(m1Loaded), Token("Hallo"), Token(" von"), Done(FinishReason.LENGTH, Usage(1, 2))), events)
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
        assertEquals(listOf(Started(m1Loaded), Token("Hallo")), seen)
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
        listOf(ModelFile("klein", "/klein", 1000 * mib), ModelFile("gross", "/gross", 4000 * mib)),
    )

    @Test
    fun `too large model is rejected and the old model stays loaded`() = runTest {
        val backend = FakeBackend()
        // klein braucht 1712 MiB, gross 5312 MiB. Frei: 3000 MiB, mit klein entladen 4712 MiB.
        val manager = EngineManager(backend, bigCatalog, availableMemoryBytes = { 3000 * mib })
        manager.generate("klein", request).text()
        val error = assertFailsWith<EngineException.InsufficientMemory> { manager.generate("gross", request).toList() }
        assertEquals("gross", error.modelId)
        assertEquals(5312, error.requiredMb)
        assertEquals(4712, error.availableMb)
        assertEquals("klein", manager.state.value.loaded?.id)
        assertEquals(listOf("klein"), backend.loadCalls)
        assertEquals(0, backend.unloadCalls)
        assertEquals(fullText, manager.generate("klein", request).text())
    }

    @Test
    fun `memory of the loaded model counts as available for a switch`() = runTest {
        val backend = FakeBackend()
        // Frei: 3700 MiB. gross braucht 5312 MiB; mit entladenem klein (1712 MiB) sind es 5412 MiB.
        val manager = EngineManager(backend, bigCatalog, availableMemoryBytes = { 3700 * mib })
        manager.generate("klein", request).text()
        manager.generate("gross", request).text()
        assertEquals("gross", manager.state.value.loaded?.id)
    }

    @Test
    fun `no memory source means no check`() = runTest {
        val manager = EngineManager(FakeBackend(), bigCatalog)
        manager.generate("gross", request).text()
        assertEquals("gross", manager.state.value.loaded?.id)
    }
}
