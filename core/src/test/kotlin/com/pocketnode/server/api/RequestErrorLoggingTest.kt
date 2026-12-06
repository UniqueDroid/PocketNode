package com.pocketnode.server.api

import com.pocketnode.server.admin.ADMIN_HEADER
import com.pocketnode.server.admin.AdminDeps
import com.pocketnode.server.admin.AdminState
import com.pocketnode.server.admin.FakeAdminBackend
import com.pocketnode.server.admin.PasswordHasher
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.InferenceBackend
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PASSWORD = "correct horse"
private const val STREAM_BODY = """{"model":"m1","stream":true,"messages":[{"role":"user","content":"Hi"}]}"""

/** The backend's generation fails at once with [error]. */
private fun failingWith(error: Throwable): (FakeBackend) -> InferenceBackend = { fake ->
    object : InferenceBackend by fake {
        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow { throw error }
    }
}

/** Sends a chat request over a plain socket, so that closing the socket is a real client disconnect. */
private fun rawChat(port: Int, body: String): Socket = Socket("127.0.0.1", port).also { socket ->
    socket.getOutputStream().write(
        (
            "POST /v1/chat/completions HTTP/1.1\r\nHost: localhost\r\n" +
                "Authorization: Bearer $TEST_KEY\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"
            ).toByteArray(),
    )
    socket.getOutputStream().flush()
}

private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return true
        Thread.sleep(20)
    }
    return condition()
}

/** What a reader sees of the entry: the message, then the cause chain of its error. */
private fun LogEntry.text(): String = message + (error?.let { " " + it.causeChainText() } ?: "")

class RequestErrorLoggingTest {
    @Test
    fun contextTooLongRecordsCodeAndLogsWarn() {
        val fixture = ApiFixture(wrapBackend = failingWith(EngineException.ContextLengthExceeded(4096)))
        fixture.run {
            client.post("/v1/chat/completions") { chat() }
                .assertError(400, "invalid_request_error", "context_length_exceeded")
            val record = fixture.requests.recent().single()
            assertEquals("error", record.outcome)
            assertEquals("context_length_exceeded", record.errorCode)
            val line = fixture.logs.single()
            assertEquals(ServerLog.Level.WARN, line.level)
            assertTrue("context_length_exceeded" in line.message, line.message)
            assertEquals("Request failed at /v1/chat/completions: context_length_exceeded (model m1)", line.message)
        }
    }

    @Test
    fun internalErrorLogsErrorOnce() {
        val fixture = ApiFixture(wrapBackend = failingWith(RuntimeException("boom")))
        fixture.run {
            client.post("/v1/chat/completions") { chat() }.assertError(500, "server_error", "internal_error")
            assertEquals("internal_error", fixture.requests.recent().single().errorCode)
            val line = fixture.logs.single()
            assertEquals(ServerLog.Level.ERROR, line.level)
            assertTrue("internal_error" in line.text(), line.text())
            assertTrue("boom" in line.text(), line.text())
        }
    }

    @Test
    fun streamErrorAfterTokensRecordsCode() {
        val fixture = ApiFixture(FakeBackend(failAfterTokens = 2))
        fixture.run {
            val response = client.post("/v1/chat/completions") { chat(STREAM_BODY) }
            assertEquals(200, response.status.value)
            val text = response.bodyAsText()
            assertTrue("internal_error" in text, text)
            val record = fixture.requests.recent().single()
            assertEquals("error", record.outcome)
            assertEquals("internal_error", record.errorCode)
            val line = fixture.logs.single()
            assertEquals(ServerLog.Level.ERROR, line.level)
            assertTrue("internal_error" in line.message, line.message)
            assertTrue("intentionally" in line.text(), line.text())
        }
    }

    @Test
    fun streamRejectedBeforeFirstTokenLogsOnce() {
        val fixture = ApiFixture(wrapBackend = failingWith(EngineException.ContextLengthExceeded(4096)))
        fixture.run {
            client.post("/v1/chat/completions") { chat(STREAM_BODY) }
                .assertError(400, "invalid_request_error", "context_length_exceeded")
            assertEquals("context_length_exceeded", fixture.requests.recent().single().errorCode)
            assertEquals(ServerLog.Level.WARN, fixture.logs.single().level)
        }
    }

    @Test
    fun bodyRejectedBeforeGenerationLogsOnce() {
        val fixture = ApiFixture()
        fixture.run {
            client.post("/v1/chat/completions") { chat("""{"messages": [""") }
                .assertError(400, "invalid_request_error", "invalid_json")
            assertEquals("invalid_json", fixture.requests.recent().single().errorCode)
            val line = fixture.logs.single()
            assertEquals(ServerLog.Level.WARN, line.level)
            assertEquals("Request failed at /v1/chat/completions: invalid_json (model -)", line.message)
        }
    }

    @Test
    fun okAndCancelledHaveNoCode() {
        // A disconnect needs a real socket; the test engine does not cancel a call when its client goes away.
        val fixture = ApiFixture(FakeBackend(tokens = List(300) { "x" }, tokenDelayMs = 20))
        val server = PocketNodeServer(fixture.deps, host = "127.0.0.1", port = 0)
        try {
            server.start()
            val ok = rawChat(server.boundPort, """{"model":"m1","max_tokens":2,"messages":[{"role":"user","content":"Hi"}]}""")
            assertTrue(ok.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 200"))
            ok.close()
            assertTrue(waitUntil { fixture.requests.recent().size == 1 })
            val gone = rawChat(server.boundPort, CHAT_BODY)
            assertTrue(waitUntil { fixture.backend.activeGenerations == 1 })
            gone.close()
            assertTrue(waitUntil { fixture.requests.recent().size == 2 })
            val (cancelled, done) = fixture.requests.recent()
            assertEquals("ok", done.outcome)
            assertNull(done.errorCode)
            assertEquals("cancelled", cancelled.outcome)
            assertNull(cancelled.errorCode)
            assertTrue(fixture.logs.isEmpty(), fixture.logs.toString())
        } finally {
            server.stop()
        }
    }

    @Test
    fun adminChatRouteLogsOnce() {
        val api = ApiFixture(wrapBackend = failingWith(EngineException.ContextLengthExceeded(4096)))
        val deps = ApiDeps(
            api.engine,
            api.catalog,
            keys = api.keys,
            requests = api.requests,
            log = { level, message, error -> api.logs += LogEntry(level, message, error) },
            admin = AdminDeps(AdminState(api.keys, api.requests), FakeAdminBackend(hash = PasswordHasher.hash(PASSWORD, 1_000))),
        )
        testApplication {
            application { pocketNodeModule(deps) }
            val login = client.post("/admin/api/login") {
                header(ADMIN_HEADER, "1")
                header(HttpHeaders.ContentType, "application/json")
                setBody("""{"password":"$PASSWORD"}""")
            }
            assertEquals(200, login.status.value, login.bodyAsText())
            val cookie = login.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
            client.post("/admin/api/chat/completions") {
                header(ADMIN_HEADER, "1")
                header(HttpHeaders.Cookie, cookie)
                header(HttpHeaders.ContentType, "application/json")
                setBody(CHAT_BODY)
            }.assertError(400, "invalid_request_error", "context_length_exceeded")
            assertEquals("context_length_exceeded", api.requests.recent().single().errorCode)
            val line = api.logs.single()
            assertEquals(ServerLog.Level.WARN, line.level)
            assertEquals("Request failed at /admin/api/chat/completions: context_length_exceeded (model m1)", line.message)
        }
    }
}
