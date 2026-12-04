package com.pocketnode.server.diagnosis

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.pocketnode.server.admin.AdminState
import com.pocketnode.server.admin.ApiKeyStore
import com.pocketnode.server.admin.CallerKind
import com.pocketnode.server.admin.InMemoryKeyPersistence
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
    private val store by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(dir, "s.preferences_pb") }) }

    /** The app's admin state with no API key at all: the test chat must work without one. */
    private val admin = AdminState(ApiKeyStore(InMemoryKeyPersistence()))

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    /** Starts a real server with [backend] and returns it together with its port. */
    private suspend fun server(backend: FakeBackend = FakeBackend()): Pair<ServerController, Int> {
        val port = freePort()
        store.update { it.copy(port = port) }
        admin.keys.init()
        val controller = ServerController(store, catalog, { backend }, { 2 }, ServerLog { _, _, _ -> }, scope, admin, host = "127.0.0.1")
        controllers += controller
        controller.start()
        return controller to port
    }

    private val fixedClock = java.time.Clock.fixed(java.time.Instant.parse("2026-12-03T10:15:30Z"), java.time.ZoneOffset.ofHours(1))

    private fun client(secret: String = admin.keys.internalSecret, override: (Settings) -> Settings = { it }) =
        TestChatClient({ override(store.current()) }, secret, clock = fixedClock)

    /** Records request bodies and answers each with the next canned SSE payload. */
    private fun scripted(vararg responses: String): Pair<com.sun.net.httpserver.HttpServer, MutableList<String>> {
        val bodies = java.util.Collections.synchronizedList(mutableListOf<String>())
        val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val next = java.util.concurrent.atomic.AtomicInteger()
        http.createContext("/") { ex ->
            bodies += ex.requestBody.readBytes().decodeToString()
            val payload = responses[minOf(next.getAndIncrement(), responses.size - 1)].toByteArray()
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        http.start()
        scriptedServers += http
        store2port = http.address.port
        return http to bodies
    }

    private val scriptedServers = mutableListOf<com.sun.net.httpserver.HttpServer>()
    private var store2port = 0

    private fun sse(vararg chunks: String) = chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private fun toolCallChunk(args: String) =
        """{"model":"m","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_abc","type":"function","function":{"name":"get_current_time","arguments":${kotlinx.serialization.json.JsonPrimitive(args)}}}]}}]}"""

    private fun textChunk(text: String) = """{"model":"m","choices":[{"index":0,"delta":{"content":"$text"}}]}"""

    @AfterTest
    fun tearDown() = runBlocking {
        scriptedServers.forEach { it.stop(0) }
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
    fun `uses the internal secret and works with zero keys`() = runBlocking {
        server()
        assertEquals(0, admin.keys.list().size)
        val events = client().ask("Hi").toList()
        assertEquals(200, assertIs<TestChatEvent.Finished>(events.last()).metrics.httpStatus)
        // The server records the request once its handler has finished, just after the client read the end.
        withTimeout(5_000) { while (admin.requests.recent().isEmpty()) delay(10) }
        assertEquals(CallerKind.APP_TEST, admin.requests.recent().single().caller)
    }

    @Test
    fun `wrong api key yields invalid_api_key`() = runBlocking {
        server()
        val events = client(secret = "falsch").ask("Hi").toList()
        val failed = assertIs<TestChatEvent.Failed>(events.single())
        assertEquals("invalid_api_key", failed.code)
        assertEquals(401, failed.httpStatus)
    }

    @Test
    fun `auth disabled accepts the test chat whatever its key`() = runBlocking {
        // Before the start: the running server picks up settings changes asynchronously, so changing the switch
        // after the start raced with the request (it could still demand the key and answer 401).
        store.update { it.copy(authDisabled = true) }
        server()
        val events = client(secret = "falsch").ask("Hi").toList()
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

    @Test
    fun `tool switch sends the sample tool`() = runBlocking<Unit> {
        val (_, bodies) = scripted(sse(textChunk("ok")))
        store.update { it.copy(port = store2port) }
        client().ask("Hi", useTool = true).toList()
        val request = Json.parseToJsonElement(bodies.first()).jsonObject
        val function = request["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject
        assertEquals("get_current_time", function["name"]!!.jsonPrimitive.content)
        assertEquals("Returns the current date and time of the device", function["description"]!!.jsonPrimitive.content)
        assertEquals("""{"type":"object","properties":{}}""", function["parameters"].toString())
        assertEquals(2048, request["max_tokens"]!!.jsonPrimitive.int)
    }

    @Test
    fun `without the switch no tools are sent`() = runBlocking<Unit> {
        val (_, bodies) = scripted(sse(textChunk("ok")))
        store.update { it.copy(port = store2port) }
        client().ask("Hi").toList()
        assertTrue("tools" !in bodies.first(), bodies.first())
    }

    @Test
    fun `tool call is answered locally and the final answer is shown`() = runBlocking<Unit> {
        // Arguments split over two chunks must be concatenated.
        val first = sse(
            toolCallChunk("{\"a\""),
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":":1}"}}]}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
        )
        val (_, bodies) = scripted(first, sse(textChunk("It is late.")))
        store.update { it.copy(port = store2port) }
        val events = client().ask("What time is it?", useTool = true).toList()
        assertEquals(listOf("get_current_time"), events.filterIsInstance<TestChatEvent.ToolCalled>().map { it.name })
        assertEquals("It is late.", events.filterIsInstance<TestChatEvent.Text>().joinToString("") { it.delta })
        assertIs<TestChatEvent.Finished>(events.last())
        assertEquals(2, bodies.size)
        val messages = Json.parseToJsonElement(bodies[1]).jsonObject["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "tool"), messages.map { it["role"]!!.jsonPrimitive.content })
        assertEquals(JsonNull, messages[1]["content"])
        val call = messages[1]["tool_calls"]!!.jsonArray.single().jsonObject
        assertEquals("call_abc", call["id"]!!.jsonPrimitive.content)
        assertEquals("""{"a":1}""", call["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
        assertEquals("call_abc", messages[2]["tool_call_id"]!!.jsonPrimitive.content)
        val result = Json.parseToJsonElement(messages[2]["content"]!!.jsonPrimitive.content).jsonObject
        assertEquals("2026-12-03T11:15:30+01:00", result["time"]!!.jsonPrimitive.content)
        assertEquals("+01:00", result["timezone"]!!.jsonPrimitive.content)
    }

    @Test
    fun `model without tool call just answers`() = runBlocking<Unit> {
        val (_, bodies) = scripted(sse(textChunk("Plain answer")))
        store.update { it.copy(port = store2port) }
        val events = client().ask("Hi", useTool = true).toList()
        assertEquals(1, bodies.size)
        assertTrue(events.none { it is TestChatEvent.ToolCalled })
        assertEquals("Plain answer", events.filterIsInstance<TestChatEvent.Text>().joinToString("") { it.delta })
    }

    @Test
    fun `unknown tool is answered with an error and the conversation continues once`() = runBlocking<Unit> {
        val unknown = toolCallChunk("{}").replace("get_current_time", "launch_rocket")
        val (_, bodies) = scripted(sse(unknown), sse(textChunk("Sorry.")))
        store.update { it.copy(port = store2port) }
        val events = client().ask("Hi", useTool = true).toList()
        assertEquals(2, bodies.size)
        val tool = Json.parseToJsonElement(bodies[1]).jsonObject["messages"]!!.jsonArray.last().jsonObject
        assertEquals("""{"error":"unknown tool"}""", tool["content"]!!.jsonPrimitive.content)
        assertEquals("Sorry.", events.filterIsInstance<TestChatEvent.Text>().joinToString("") { it.delta })
    }

    @Test
    fun `a second tool call stops after one round trip`() = runBlocking<Unit> {
        val (_, bodies) = scripted(sse(toolCallChunk("{}")), sse(toolCallChunk("{}")))
        store.update { it.copy(port = store2port) }
        val events = client().ask("Hi", useTool = true).toList()
        assertEquals(2, bodies.size)
        assertTrue(TestChatEvent.ToolLoopStopped in events)
        assertIs<TestChatEvent.Finished>(events.last())
    }

    @Test
    fun `stop between the rounds does not send the second request`() = runBlocking<Unit> {
        val (_, bodies) = scripted(sse(toolCallChunk("{}")), sse(textChunk("never asked")))
        store.update { it.copy(port = store2port) }
        lateinit var job: Job
        // The local tool run happens exactly between round 1 and round 2.
        val stopping = object : java.time.Clock() {
            override fun getZone() = fixedClock.zone
            override fun withZone(zone: java.time.ZoneId) = this
            override fun instant(): java.time.Instant {
                job.cancel()
                Thread.sleep(300)
                return fixedClock.instant()
            }
        }
        val events = java.util.Collections.synchronizedList(mutableListOf<TestChatEvent>())
        job = launch(Dispatchers.Default) {
            TestChatClient({ store.current() }, admin.keys.internalSecret, clock = stopping).ask("Hi", useTool = true).collect { events += it }
        }
        job.join()
        Thread.sleep(300)
        assertEquals(1, bodies.size)
        assertTrue(events.none { it is TestChatEvent.Finished })
    }

    @Test
    fun `tokens per second after a tool round trip with a silent first round uses the second round only`() = runBlocking<Unit> {
        fun usage(n: Int) = """{"model":"m","choices":[],"usage":{"completion_tokens":$n}}"""
        val (_, _) = scripted(sse(toolCallChunk("{}"), usage(5)), sse(textChunk("Late."), usage(10)))
        store.update { it.copy(port = store2port) }
        // start, first token of round 2, end
        val times = java.util.concurrent.atomic.AtomicInteger()
        val ticks = longArrayOf(0, 1_000_000_000, 3_000_000_000)
        val timed = TestChatClient({ store.current() }, admin.keys.internalSecret, nanoTime = { ticks[minOf(times.getAndIncrement(), 2)] }, clock = fixedClock)
        val finished = timed.ask("Hi", useTool = true).toList().last() as TestChatEvent.Finished
        assertEquals(10, finished.metrics.completionTokens)
        assertEquals(5.0, finished.metrics.tokensPerSecond!!, 0.001)
        assertEquals(1000L, finished.metrics.firstTokenMs)
    }

    @Test
    fun `round trip against the real server with the fake backend`() = runBlocking<Unit> {
        server()
        val events = client().ask("please use tool get_current_time", useTool = true).toList()
        assertEquals(listOf("get_current_time"), events.filterIsInstance<TestChatEvent.ToolCalled>().map { it.name })
        val text = events.filterIsInstance<TestChatEvent.Text>().joinToString("") { it.delta }
        assertTrue(text.startsWith("Tool result: "), text)
        assertTrue("2026-12-03T11:15:30+01:00" in text, text)
        assertIs<TestChatEvent.Finished>(events.last())
    }
}
