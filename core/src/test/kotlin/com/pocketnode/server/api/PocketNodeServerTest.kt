package com.pocketnode.server.api

import com.pocketnode.server.engine.FakeBackend
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PocketNodeServerTest {
    private val servers = mutableListOf<PocketNodeServer>()
    private val http = HttpClient.newHttpClient()

    private fun server(fixture: ApiFixture = ApiFixture(), port: Int = 0) =
        PocketNodeServer(fixture.deps, host = "127.0.0.1", port = port).also { servers += it }

    private fun health(port: Int): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/health")).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    @AfterTest
    fun stopAll() = servers.forEach { it.stop() }

    @Test
    fun `starts on free port and answers health`() {
        val server = server()
        assertFalse(server.isRunning)
        server.start()
        assertTrue(server.isRunning)
        assertTrue(server.boundPort > 0)
        val response = health(server.boundPort)
        assertEquals(200, response.statusCode())
        assertTrue("\"status\":\"no_model\"" in response.body())
    }

    @Test
    fun `start twice is a no-op`() {
        val server = server()
        server.start()
        val port = server.boundPort
        server.start()
        assertEquals(port, server.boundPort)
        assertEquals(200, health(port).statusCode())
    }

    @Test
    fun `stop releases the port`() {
        val first = server()
        first.start()
        val port = first.boundPort
        first.stop()
        assertFalse(first.isRunning)
        first.stop()
        val second = server(port = port)
        second.start()
        assertEquals(200, health(port).statusCode())
    }

    @Test
    fun `start fails clearly when the port is taken`() {
        val first = server()
        first.start()
        val second = server(port = first.boundPort)
        assertFailsWith<java.net.BindException> { second.start() }
        assertFalse(second.isRunning)
        assertEquals(200, health(first.boundPort).statusCode())
    }

    @Test
    fun `client disconnect stops generation`() {
        val fixture = ApiFixture(FakeBackend(tokens = List(50) { "x" }, tokenDelayMs = 100))
        val server = server(fixture)
        server.start()
        val body = """{"stream":true,"messages":[{"role":"user","content":"Hi"}]}"""
        Socket("127.0.0.1", server.boundPort).use { socket ->
            socket.getOutputStream().write(
                (
                    "POST /v1/chat/completions HTTP/1.1\r\nHost: localhost\r\n" +
                        "Authorization: Bearer $TEST_KEY\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"
                    ).toByteArray(),
            )
            val reader = socket.getInputStream().bufferedReader()
            val seen = StringBuilder()
            while ("\"content\":\"x\"" !in seen) seen.append(reader.readLine() ?: break).append('\n')
            assertTrue(seen.startsWith("HTTP/1.1 200"), seen.toString())
            assertEquals(1, fixture.backend.activeGenerations)
        }
        // The generation would still run for about 5 s. After disconnecting it must end promptly.
        val deadline = System.currentTimeMillis() + 2_000
        while (fixture.backend.activeGenerations > 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(0, fixture.backend.activeGenerations)
        assertFalse(fixture.engine.state.value.running)
    }

    private fun openChat(port: Int, body: String): Socket = Socket("127.0.0.1", port).also { socket ->
        socket.getOutputStream().write(
            (
                "POST /v1/chat/completions HTTP/1.1\r\nHost: localhost\r\n" +
                    "Authorization: Bearer $TEST_KEY\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"
                ).toByteArray(),
        )
        socket.getOutputStream().flush()
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    @Test
    fun `client disconnect while queued frees the slot`() {
        val fixture = ApiFixture(FakeBackend(tokens = List(30) { "x" }, tokenDelayMs = 100))
        val server = server(fixture)
        server.start()
        val body = """{"messages":[{"role":"user","content":"Hi"}]}"""
        val running = openChat(server.boundPort, body)
        assertTrue(waitUntil(2_000) { fixture.engine.state.value.running })
        for (waitingBody in listOf(body, """{"stream":true,"messages":[{"role":"user","content":"Hi"}]}""")) {
            val waiting = openChat(server.boundPort, waitingBody)
            assertTrue(waitUntil(2_000) { fixture.engine.state.value.waiting == 1 })
            waiting.close()
            assertTrue(waitUntil(1_500) { fixture.engine.state.value.waiting == 0 }, "Waiting slot was not freed")
        }
        assertTrue(fixture.engine.state.value.running)
        running.close()
    }

    @Test
    fun `client disconnect stops a non-streaming generation`() {
        val fixture = ApiFixture(FakeBackend(tokens = List(50) { "x" }, tokenDelayMs = 100))
        val server = server(fixture)
        server.start()
        val socket = openChat(server.boundPort, """{"messages":[{"role":"user","content":"Hi"}]}""")
        assertTrue(waitUntil(2_000) { fixture.backend.activeGenerations == 1 })
        socket.close()
        // The generation would still run for about 5 s.
        assertTrue(waitUntil(1_500) { fixture.backend.activeGenerations == 0 }, "Generation kept running after disconnect")
        assertFalse(fixture.engine.state.value.running)
    }

    @Test
    fun `a client disconnect is recorded as cancelled`() {
        val fixture = ApiFixture(FakeBackend(tokens = List(50) { "x" }, tokenDelayMs = 100))
        val server = server(fixture)
        server.start()
        for ((index, body) in listOf(
            """{"messages":[{"role":"user","content":"Hi"}]}""",
            """{"stream":true,"messages":[{"role":"user","content":"Hi"}]}""",
        ).withIndex()) {
            val socket = openChat(server.boundPort, body)
            assertTrue(waitUntil(2_000) { fixture.backend.activeGenerations == 1 })
            socket.close()
            assertTrue(waitUntil(2_000) { fixture.requests.recent().size == index + 1 }, "Request was not recorded: $body")
            val record = fixture.requests.recent().first()
            assertEquals("cancelled", record.outcome, body)
            assertEquals("m1", record.model)
            assertNull(record.completionTokens)
        }
    }

    @Test
    fun `stream to a client that stops reading is abandoned after the write timeout`() {
        val fixture = ApiFixture(
            FakeBackend(tokens = List(4_000) { "x".repeat(8_192) }),
            streamWriteTimeoutMs = 300,
        )
        val server = server(fixture)
        server.start()
        val socket = openChat(server.boundPort, """{"stream":true,"messages":[{"role":"user","content":"Hi"}]}""")
        try {
            assertTrue(waitUntil(2_000) { fixture.backend.activeGenerations == 1 })
            // The client never reads. Without a timeout the engine would stay occupied until the connection ends.
            assertTrue(waitUntil(5_000) { fixture.backend.activeGenerations == 0 }, "Engine stayed blocked")
            assertFalse(fixture.engine.state.value.running)
        } finally {
            socket.close()
        }
    }

    @Test
    fun `generateApiKey has prefix and is unique`() {
        val a = generateApiKey()
        val b = generateApiKey()
        assertTrue(a.startsWith("pn-"))
        assertTrue(a.length >= 40)
        assertTrue(a.matches(Regex("pn-[A-Za-z0-9_-]+")))
        assertNotEquals(a, b)
    }
}
