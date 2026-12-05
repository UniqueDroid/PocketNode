package com.pocketnode.server.admin

import com.pocketnode.server.api.ApiDeps
import com.pocketnode.server.api.ApiFixture
import com.pocketnode.server.api.ApiJson
import com.pocketnode.server.api.json
import com.pocketnode.server.api.pocketNodeModule
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.InferenceBackend
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the web chat (`js/pages/chat.js`) relies on: it streams through the admin chat route, takes the completion
 * id from the SSE chunks and, after `[DONE]`, reads tokens, duration and reused tokens from `GET /requests/{id}`.
 */
class ChatContractTest {
    private val password = "correct horse"

    @Test
    fun `web chat request with a system message and history streams and its record is found by completion id`() {
        // The engine reports 5 reused tokens, as LiteRT-LM does when it continues a kept conversation.
        val api = ApiFixture(
            wrapBackend = { fake ->
                object : InferenceBackend by fake {
                    override fun generate(request: GenerationRequest) = fake.generate(request).map { event ->
                        if (event is GenerationEvent.Done) event.copy(usage = event.usage?.copy(reusedTokens = 5)) else event
                    }
                }
            },
        )
        val admin = AdminDeps(AdminState(api.keys, api.requests), FakeAdminBackend(hash = PasswordHasher.hash(password, 1_000)))
        val deps = ApiDeps(api.engine, api.catalog, keys = api.keys, requests = api.requests, admin = admin)

        testApplication {
            application { pocketNodeModule(deps) }
            val login = client.post("/admin/api/login") {
                header(ADMIN_HEADER, "1")
                contentType(ContentType.Application.Json)
                setBody("""{"password":"$password"}""")
            }
            assertEquals(200, login.status.value, login.bodyAsText())
            val cookie = login.headers[HttpHeaders.SetCookie]!!.substringBefore(';')

            // The shape chat.js sends: system instruction, the stored history, the new user message with a file block.
            val body = """{"model":"m1","stream":true,"messages":[""" +
                """{"role":"system","content":"Answer briefly."},""" +
                """{"role":"user","content":"First question"},""" +
                """{"role":"assistant","content":"Hello from PocketNode."},""" +
                """{"role":"user","content":"Second question\n\n```notes.txt\nline one\n```"}]}"""
            val response = client.post("/admin/api/chat/completions") {
                header(ADMIN_HEADER, "1")
                header(HttpHeaders.Cookie, cookie)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            assertEquals(200, response.status.value)
            val sse = response.bodyAsText()
            assertTrue(sse.endsWith("data: [DONE]\n\n"), sse)
            val chunks = sse.trimEnd().split("\n\n").map { it.removePrefix("data: ") }.filter { it != "[DONE]" }
                .map { ApiJson.parseToJsonElement(it).jsonObject }
            val ids = chunks.map { it.getValue("id").jsonPrimitive.content }.toSet()
            assertEquals(1, ids.size, "every chunk carries the same completion id: $ids")
            val text = chunks.mapNotNull {
                it["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.content
            }.joinToString("")
            assertEquals("Hello from PocketNode.", text)

            val record = client.get("/admin/api/requests/${ids.single()}") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(200, record.status.value, record.bodyAsText())
            val json = record.json()
            assertEquals(ids.single(), json.getValue("id").jsonPrimitive.content)
            assertEquals("web_chat", json.getValue("caller").jsonPrimitive.content)
            assertEquals("ok", json.getValue("outcome").jsonPrimitive.content)
            assertEquals(5, json.getValue("reused_tokens").jsonPrimitive.int)
            assertEquals(4, json.getValue("completion_tokens").jsonPrimitive.int)
            // FakeBackend counts the words of every message: the system message and the whole history arrived.
            assertEquals(13, json.getValue("prompt_tokens").jsonPrimitive.int)
            assertTrue(json.getValue("follow_up").jsonPrimitive.boolean)
            assertTrue(json.getValue("duration_ms").jsonPrimitive.long >= 0)
        }
    }
}
