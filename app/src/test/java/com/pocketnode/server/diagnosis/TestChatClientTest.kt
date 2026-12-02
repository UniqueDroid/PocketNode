package com.pocketnode.server.diagnosis

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.InMemoryModelCatalog
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.service.ServerController
import com.pocketnode.server.service.ServerStatus
import com.pocketnode.server.settings.Settings
import com.pocketnode.server.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TestChatClientTest {
    @TempDir
    lateinit var dir: File

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val catalog = InMemoryModelCatalog(listOf(ModelFile("m1", "/m1", 1)))
    private val controllers = mutableListOf<ServerController>()
    private val store by lazy {
        SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(dir, "s.preferences_pb") }) { "pn-test" }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    /** Starts a real server with [backend] and returns it together with its port. */
    private suspend fun server(backend: FakeBackend = FakeBackend()): Pair<ServerController, Int> {
        val port = freePort()
        store.update { it.copy(port = port) }
        val controller = ServerController(store, catalog, { backend }, { 2 }, ServerLog { _, _, _ -> }, scope, host = "127.0.0.1")
        controllers += controller
        controller.start()
        return controller to port
    }

    private fun client(override: (Settings) -> Settings = { it }) = TestChatClient({ override(store.current()) })

    @AfterTest
    fun tearDown() = runBlocking {
        controllers.forEach { it.stop() }
        scope.coroutineContext[Job]!!.cancelAndJoin()
    }

    @Test
    fun `streams the answer and reports metrics`() = runBlocking<Unit> {
        server()
        val events = client().ask("Hi").toList()
        assertEquals("Hello from PocketNode.", events.filterIsInstance<TestChatEvent.Text>().joinToString("") { it.delta })
        val finished = assertIs<TestChatEvent.Finished>(events.last())
        assertEquals(200, finished.metrics.httpStatus)
        assertEquals("m1", finished.metrics.model)
        assertEquals(4, finished.metrics.completionTokens)
        assertNotNull(finished.metrics.firstTokenMs)
    }

    @Test
    fun `request asks for up to 2048 tokens`() = runBlocking<Unit> {
        val seen = java.util.concurrent.atomic.AtomicReference<String>()
        val port = freePort()
        val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", port), 0)
        http.createContext("/") { ex ->
            seen.set(ex.requestBody.readBytes().decodeToString())
            ex.sendResponseHeaders(500, -1)
            ex.close()
        }
        http.start()
        try {
            store.update { it.copy(port = port) }
            client().ask("Hi").toList()
        } finally {
            http.stop(0)
        }
        assertTrue("\"max_tokens\":2048" in seen.get(), seen.get())
    }

    @Test
    fun `wrong api key yields invalid_api_key`() = runBlocking {
        server()
        val events = client { it.copy(apiKey = "falsch") }.ask("Hi").toList()
        val failed = assertIs<TestChatEvent.Failed>(events.single())
        assertEquals("invalid_api_key", failed.code)
        assertEquals(401, failed.httpStatus)
    }

    @Test
    fun `auth disabled sends no key`() = runBlocking {
        server()
        store.update { it.copy(authDisabled = true) }
        val events = client { it.copy(apiKey = "falsch") }.ask("Hi").toList()
        assertEquals(200, assertIs<TestChatEvent.Finished>(events.last()).metrics.httpStatus)
    }

    @Test
    fun `stopped server yields server_not_running`() = runBlocking {
        store.update { it.copy(port = freePort()) }
        val failed = assertIs<TestChatEvent.Failed>(client().ask("Hi").toList().single())
        assertEquals("server_not_running", failed.code)
        assertNull(failed.httpStatus)
    }

    @Test
    fun `error inside the stream keeps the text`() = runBlocking {
        server(FakeBackend(failAfterTokens = 2))
        val events = client().ask("Hi").toList()
        assertEquals(2, events.filterIsInstance<TestChatEvent.Text>().count { it.delta.isNotEmpty() })
        val failed = assertIs<TestChatEvent.Failed>(events.last())
        assertNotEquals("server_not_running", failed.code)
    }

    @Test
    fun `cancelling stops the generation on the server`() = runBlocking {
        val (controller, _) = server(FakeBackend(tokens = List(50) { "x" }, tokenDelayMs = 100))
        client().ask("Hi").first { it is TestChatEvent.Text && it.delta.isNotEmpty() }
        withTimeout(3_000) {
            // 50 tokens at 100 ms take 5 s; finishing earlier means: cancelled.
            controller.status.first { (it as? ServerStatus.Running)?.engine?.let { e -> !e.running && e.finished >= 1 } == true }
        }
        Unit
    }

    @Test
    fun `tokens per second counts from the first token`() {
        assertEquals(10.0, tokensPerSecond(20, 1_000_000_000, 3_000_000_000))
        assertNull(tokensPerSecond(null, 1_000_000_000, 3_000_000_000))
        assertNull(tokensPerSecond(5, null, 3_000_000_000))
        assertNull(tokensPerSecond(5, 3_000_000_000, 3_000_000_000))
    }

    @Test
    fun `stop works while the model is still loading`() = runBlocking {
        server(FakeBackend(loadDelayMs = 4_000))
        val job = launch(Dispatchers.Default) { client().ask("Hi").toList() }
        delay(500)
        val took = measureTimeMillis { job.cancelAndJoin() }
        assertTrue(took < 1_000, "Cancel took $took ms")
    }

    @Test
    fun `garbage from the server becomes invalid_response`() = runBlocking {
        val socket = ServerSocket(0)
        thread(isDaemon = true) {
            socket.accept().use { c ->
                c.getInputStream().read(ByteArray(4096))
                c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\ndata: {kaputt\n\n".toByteArray())
                c.getOutputStream().flush()
            }
        }
        store.update { it.copy(port = socket.localPort) }
        val failed = assertIs<TestChatEvent.Failed>(client().ask("Hi").toList().last())
        assertEquals("invalid_response", failed.code)
        socket.close()
    }
}
