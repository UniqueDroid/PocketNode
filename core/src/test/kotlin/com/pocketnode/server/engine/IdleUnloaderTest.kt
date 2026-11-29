package com.pocketnode.server.engine

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class IdleUnloaderTest {
    private val catalog = InMemoryModelCatalog(listOf(ModelFile("m1", "/models/m1.litertlm", 1)))
    private val request = GenerationRequest(listOf(ChatMessage(Role.USER, "hi")))
    private val timeout = 60_000L

    private fun TestScope.setUp(backend: FakeBackend = FakeBackend()): EngineManager {
        val engine = EngineManager(backend, catalog)
        IdleUnloader(engine, timeout, backgroundScope).start()
        return engine
    }

    @Test
    fun `unloads after the timeout without activity`() = runTest {
        val engine = setUp()
        engine.load("m1")
        runCurrent()
        advanceTimeBy(timeout - 1)
        runCurrent()
        assertNotNull(engine.state.value.loaded)
        advanceTimeBy(2)
        runCurrent()
        assertNull(engine.state.value.loaded)
    }

    @Test
    fun `activity resets the timer`() = runTest {
        val engine = setUp()
        engine.load("m1")
        runCurrent()
        advanceTimeBy(timeout - 1_000)
        engine.generate("m1", request).toList()
        runCurrent()
        advanceTimeBy(timeout - 1_000)
        runCurrent()
        assertNotNull(engine.state.value.loaded)
        advanceTimeBy(2_000)
        runCurrent()
        assertNull(engine.state.value.loaded)
    }

    @Test
    fun `does not unload while a request is waiting or running`() = runTest {
        val engine = setUp(FakeBackend(tokens = List(10) { "x" }, tokenDelayMs = timeout))
        engine.load("m1")
        runCurrent()
        val first = async { engine.generate("m1", request).toList() }
        val second = async { engine.generate("m1", request).toList() }
        runCurrent()
        assertEquals(1, engine.state.value.waiting)
        advanceTimeBy(timeout * 3)
        runCurrent()
        assertNotNull(engine.state.value.loaded)
        first.await(); second.await()
        assertNotNull(engine.state.value.loaded)
        advanceTimeBy(timeout + 1)
        runCurrent()
        assertNull(engine.state.value.loaded)
    }

    @Test
    fun `nothing happens without a loaded model`() = runTest {
        val backend = FakeBackend()
        val engine = setUp(backend)
        advanceTimeBy(timeout * 2)
        runCurrent()
        assertNull(engine.state.value.loaded)
        assertEquals(EngineState(), engine.state.value)
    }
}
