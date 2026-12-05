package com.pocketnode.server.api

import com.pocketnode.server.admin.CallerKind
import com.pocketnode.server.engine.EngineConfig
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.InferenceBackend
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.plugin
import io.ktor.server.testing.testApplication
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import io.ktor.utils.io.writeFully
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModuleTest {
    @Test
    fun `bearerToken matches the scheme case-insensitively and keeps the token exact`() {
        assertEquals("abc", bearerToken("Bearer abc"))
        assertEquals("abc", bearerToken("  bearer    abc  "))
        assertEquals("abc", bearerToken("  BEARER abc  "))
        assertEquals("ABC", bearerToken("Bearer ABC"))
        for (header in listOf(null, "", "abc", "Basic abc", "Bearer ", "Bearer")) assertNull(bearerToken(header), header)
    }

    @Test
    fun `health works without token and reports no_model`()= ApiFixture().run {
        val response = client.get("/health")
        assertEquals(200, response.status.value)
        val body = response.json()
        assertEquals("no_model", body.getValue("status").jsonPrimitive.content)
        assertEquals(0, body.getValue("queue").jsonPrimitive.int)
        assertEquals("0.1.0", body.getValue("version").jsonPrimitive.content)
        assertNull(body["model"])
    }

    @Test
    fun `health reports ok model and accelerator after first chat`() = ApiFixture().run {
        client.post("/v1/chat/completions") { chat() }
        val body = client.get("/health").json()
        assertEquals("ok", body.getValue("status").jsonPrimitive.content)
        assertEquals("m1", body.getValue("model").jsonPrimitive.content)
        assertEquals("gpu", body.getValue("accelerator").jsonPrimitive.content)
    }

    @Test
    fun `health reports battery temperature and heat action`() {
        ApiFixture(batteryC = { 46.0 }, heat = { "reject_new" }).run {
            val body = client.get("/health").json()
            assertEquals(46.0, body.getValue("battery_c").jsonPrimitive.double)
            assertEquals("reject_new", body.getValue("heat").jsonPrimitive.content)
            assertEquals("no_model", body.getValue("status").jsonPrimitive.content)
        }
    }

    @Test
    fun `health defaults to admit and omits an unknown battery`() = ApiFixture().run {
        val body = client.get("/health").json()
        assertEquals("admit", body.getValue("heat").jsonPrimitive.content)
        assertNull(body["battery_c"])
    }

    @Test
    fun `models requires token`() = ApiFixture().run {
        val response = client.get("/v1/models")
        response.assertError(401, "authentication_error", "invalid_api_key")
        assertEquals("Bearer", response.headers[HttpHeaders.WWWAuthenticate])
    }

    @Test
    fun `models lists catalog`() = ApiFixture().run {
        val body = client.get("/v1/models") { auth() }.json()
        assertEquals("list", body.getValue("object").jsonPrimitive.content)
        val data = body.getValue("data").jsonArray.map { it.jsonObject }
        assertEquals(listOf("m1", "m2"), data.map { it.getValue("id").jsonPrimitive.content })
        assertEquals(listOf("pocketnode", "pocketnode"), data.map { it.getValue("owned_by").jsonPrimitive.content })
    }

    @Test
    fun `models list shows vision capability`() = ApiFixture(backend = FakeBackend(vision = true, textOnlyModels = setOf("m2"))).run {
        val data = client.get("/v1/models") { auth() }.json().getValue("data").jsonArray.map { it.jsonObject }
        assertEquals(listOf("vision"), data[0].getValue("capabilities").jsonArray.map { it.jsonPrimitive.content })
        // Omitted, not empty, for a model without vision.
        assertFalse("capabilities" in data[1], data[1].toString())
    }

    @Test
    fun `auth accepts lowercase scheme and extra spaces`() = ApiFixture().run {
        val response = client.get("/v1/models") { header(HttpHeaders.Authorization, "bearer   $TEST_KEY") }
        assertEquals(200, response.status.value)
    }

    @Test
    fun `auth rejects wrong scheme empty token and wrong key`() = ApiFixture().run {
        for (value in listOf("Basic $TEST_KEY", "Bearer ", "Bearer falsch", TEST_KEY, "Bearer")) {
            val response = client.get("/v1/models") { header(HttpHeaders.Authorization, value) }
            response.assertError(401, "authentication_error", "invalid_api_key")
        }
    }

    @Test
    fun `chat requires token`() = ApiFixture().run {
        val response = client.post("/v1/chat/completions") { setBody(CHAT_BODY) }
        response.assertError(401, "authentication_error", "invalid_api_key")
    }

    @Test
    fun `chat returns completion`() = ApiFixture().run {
        val response = client.post("/v1/chat/completions") { chat() }
        assertEquals(200, response.status.value)
        assertEquals("application/json", response.headers[HttpHeaders.ContentType]?.substringBefore(';'))
        val body = response.json()
        assertEquals("chat.completion", body.getValue("object").jsonPrimitive.content)
        assertEquals("m1", body.getValue("model").jsonPrimitive.content)
        assertTrue(body.getValue("id").jsonPrimitive.content.startsWith("chatcmpl-"))
        assertTrue(body.getValue("created").jsonPrimitive.content.toLong() > 1_700_000_000)
        val choice = body.getValue("choices").jsonArray.single().jsonObject
        assertEquals("stop", choice.getValue("finish_reason").jsonPrimitive.content)
        val message = choice.getValue("message").jsonObject
        assertEquals("assistant", message.getValue("role").jsonPrimitive.content)
        assertEquals("Hello from PocketNode.", message.getValue("content").jsonPrimitive.content)
        val usage = body.getValue("usage").jsonObject
        assertEquals(1, usage.getValue("prompt_tokens").jsonPrimitive.int)
        assertEquals(4, usage.getValue("completion_tokens").jsonPrimitive.int)
        assertEquals(5, usage.getValue("total_tokens").jsonPrimitive.int)
    }

    @Test
    fun `chat without content type header is accepted`() = ApiFixture().run {
        val response = client.post("/v1/chat/completions") { auth(); setBody(CHAT_BODY) }
        assertEquals(200, response.status.value)
    }

    @Test
    fun `chat with max_tokens 2 returns finish_reason length`() = ApiFixture().run {
        val body = client.post("/v1/chat/completions") {
            chat("""{"messages":[{"role":"user","content":"Hi"}],"max_tokens":2}""")
        }.json()
        val choice = body.getValue("choices").jsonArray.single().jsonObject
        assertEquals("length", choice.getValue("finish_reason").jsonPrimitive.content)
        assertEquals("Hello from", choice.getValue("message").jsonObject.getValue("content").jsonPrimitive.content)
    }

    @Test
    fun `chat with unknown model returns 404 model_not_found`() = ApiFixture().run {
        val response = client.post("/v1/chat/completions") {
            chat("""{"model":"fehlt","messages":[{"role":"user","content":"Hi"}]}""")
        }
        val message = response.assertError(404, "invalid_request_error", "model_not_found")
        assertTrue("fehlt" in message)
    }

    @Test
    fun `invalid json returns 400 invalid_json`() = ApiFixture().run {
        client.post("/v1/chat/completions") { chat("""{"messages": [""") }
            .assertError(400, "invalid_request_error", "invalid_json")
        client.post("/v1/chat/completions") { chat("""{"messages":"not an array"}""") }
            .assertError(400, "invalid_request_error", "invalid_json")
        client.post("/v1/chat/completions") { chat("""[1,2,3]""") }
            .assertError(400, "invalid_request_error", "invalid_json")
    }

    @Test
    fun `missing messages returns 400 messages_required`() = ApiFixture().run {
        client.post("/v1/chat/completions") { chat("""{"model":"m1"}""") }
            .assertError(400, "invalid_request_error", "messages_required")
        client.post("/v1/chat/completions") { chat("""{"model":"m1","messages":[]}""") }
            .assertError(400, "invalid_request_error", "messages_required")
    }

    @Test
    fun `empty body returns 400`() = ApiFixture().run {
        client.post("/v1/chat/completions") { chat("") }
            .assertError(400, "invalid_request_error", "invalid_json")
    }

    @Test
    fun `chat body over 56 MiB returns 413`() = ApiFixture().run {
        val prefix = """{"messages":[{"role":"user","content":""""
        val suffix = """"}]}"""
        val big = prefix + "x".repeat(56 * 1024 * 1024 + 1 - prefix.length - suffix.length) + suffix
        assertEquals(56L * 1024 * 1024 + 1, big.length.toLong())
        val message = client.post("/v1/chat/completions") { chat(big) }
            .assertError(413, "invalid_request_error", "request_too_large")
        assertTrue("56 MiB" in message, message)
    }

    @Test
    fun `a chat request with four data images just under 10 MB each is accepted`() {
        val seen = CopyOnWriteArrayList<GenerationRequest>()
        val images = (1..4).map { pngBytes(ImageResolver.MAX_IMAGE_BYTES.toInt() - 1024, fill = it.toByte()) }
        val body = """{"messages":[{"role":"user","content":[{"type":"text","text":"Compare"},""" +
            images.joinToString(",") { imagePart(dataUrl(it)) } + "]}]}"
        assertTrue(body.length > 45_000_000, "${body.length}")
        ApiFixture(wrapBackend = capturing(seen)).run {
            val response = client.post("/v1/chat/completions") { chat(body) }
            assertEquals(200, response.status.value, response.bodyAsText())
            assertEquals(images.map { sha256(it) }, seen.single().messages.single().images.map { it.sha256 })
        }
    }

    @Test
    fun `queue full returns 429 with Retry-After 5`() {
        val fixture = ApiFixture(FakeBackend(tokenDelayMs = 150), EngineConfig(maxWaiting = 1))
        fixture.run {
            coroutineScope {
                val first = async { client.post("/v1/chat/completions") { chat() } }
                val second = async { client.post("/v1/chat/completions") { chat() } }
                withTimeout(5_000) {
                    while (!(fixture.engine.state.value.running && fixture.engine.state.value.waiting == 1)) delay(10)
                }
                val third = client.post("/v1/chat/completions") { chat() }
                third.assertError(429, "rate_limit_error", "queue_full")
                assertEquals("5", third.headers[HttpHeaders.RetryAfter])
                assertEquals(200, first.await().status.value)
                assertEquals(200, second.await().status.value)
            }
        }
    }

    @Test
    fun `gate rejection returns 503 with Retry-After`() =
        ApiFixture(gate = { EngineException.Unavailable("Device too hot", 30) }).run {
            val response = client.post("/v1/chat/completions") { chat() }
            val message = response.assertError(503, "server_error", "unavailable")
            assertEquals("Device too hot", message)
            assertEquals("30", response.headers[HttpHeaders.RetryAfter])
        }

    @Test
    fun `backend failure returns 500 without leaking details`() =
        ApiFixture(FakeBackend(failAfterTokens = 0)).run {
            val response = client.post("/v1/chat/completions") { chat() }
            val message = response.assertError(500, "server_error", "internal_error")
            assertEquals("Internal error", message)
        }

    @Test
    fun `unknown route returns 404 in error format`() = ApiFixture().run {
        client.get("/does/not/exist").assertError(404, "invalid_request_error", "not_found")
    }

    @Test
    fun `wrong method returns 405 in error format`() = ApiFixture().run {
        client.get("/v1/chat/completions") { auth() }
            .assertError(405, "invalid_request_error", "method_not_allowed")
    }

    @Test
    fun `cors headers only when enabled`() {
        ApiFixture(cors = true).run {
            val response = client.get("/health") { header(HttpHeaders.Origin, "http://webui.local") }
            assertEquals("*", response.headers[HttpHeaders.AccessControlAllowOrigin])
            val preflight = client.options("/v1/chat/completions") {
                header(HttpHeaders.Origin, "http://webui.local")
                header(HttpHeaders.AccessControlRequestMethod, "POST")
                header(HttpHeaders.AccessControlRequestHeaders, "authorization,content-type")
            }
            assertEquals(200, preflight.status.value)
            assertEquals("", preflight.bodyAsText())
        }
        ApiFixture(cors = false).run {
            val response = client.get("/health") { header(HttpHeaders.Origin, "http://webui.local") }
            assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
        }
    }

    @Test
    fun `every v1 route rejects a missing key`() = testApplication {
        val routes = mutableListOf<Pair<HttpMethod, String>>()
        application {
            pocketNodeModule(ApiFixture().deps)
            monitor.subscribe(ApplicationStarted) {
                for (route in plugin(RoutingRoot).getAllRoutes()) {
                    val text = route.toString()
                    val method = Regex("""\(method:(\w+)\)""").find(text)?.groupValues?.get(1) ?: continue
                    routes += HttpMethod.parse(method) to text.substringBefore("/(method:")
                }
            }
        }
        startApplication()
        val v1 = routes.filter { it.second.startsWith("/v1") }
        assertTrue(v1.size >= 2, "Routes under /v1 not found: $routes")
        for ((method, path) in v1) {
            val response = client.request(path) { this.method = method }
            assertEquals(401, response.status.value, "$method $path is reachable without a key")
        }
    }

    @Test
    fun `model load failure hides the cause and logs it`() {
        val fixture = ApiFixture(FakeBackend(failLoadFor = setOf("m1")))
        fixture.run {
            val response = client.post("/v1/chat/completions") { chat() }
            val message = response.assertError(503, "server_error", "model_load_failed")
            assertEquals("Model 'm1' could not be loaded", message)
            val errors = fixture.logs.filter { it.level == ServerLog.Level.ERROR }
            assertEquals(1, errors.size)
            assertTrue("intentionally" in errors.single().error?.cause?.message.orEmpty())
        }
    }

    @Test
    fun `unexpected errors are logged with their cause`() {
        val fixture = ApiFixture(FakeBackend(failAfterTokens = 0))
        fixture.run {
            client.post("/v1/chat/completions") { chat() }.assertError(500, "server_error", "internal_error")
            val errors = fixture.logs.filter { it.level == ServerLog.Level.ERROR }
            assertEquals(1, errors.size)
            assertTrue("intentionally" in errors.single().error?.message.orEmpty())
        }
    }

    @Test
    fun `response model name comes from the Started event`() = ApiFixture().run {
        val body = client.post("/v1/chat/completions") {
            chat("""{"messages":[{"role":"user","content":"Hi"}]}""")
        }.json()
        assertEquals("m1", body.getValue("model").jsonPrimitive.content)
    }

    @Test
    fun `insufficient memory returns 503 with numbers and no path`() {
        val fixture = ApiFixture(availableMemoryBytes = { 1L })
        fixture.run {
            val message = client.post("/v1/chat/completions") { chat() }.assertError(503, "server_error", "insufficient_memory")
            assertTrue("MB" in message && "/models" !in message, message)
        }
    }

    @Test
    fun `health reports the profile`() = ApiFixture(profile = { "measured" }).run {
        val body = client.get("/health").json()
        assertEquals("measured", body.getValue("profile").jsonPrimitive.content)
    }

    @Test
    fun `chat during exclusive work returns 503 optimizing with Retry-After`() {
        val fixture = ApiFixture(profile = { "measured" })
        fixture.run {
            coroutineScope {
                val release = CompletableDeferred<Unit>()
                val work = launch { fixture.engine.exclusive { release.await() } }
                withTimeout(5_000) { while (!fixture.engine.state.value.optimizing) delay(10) }
                val response = client.post("/v1/chat/completions") { chat() }
                response.assertError(503, "server_error", "optimizing")
                assertEquals("30", response.headers[HttpHeaders.RetryAfter])
                val health = client.get("/health").json()
                assertEquals("optimizing", health.getValue("profile").jsonPrimitive.content)
                release.complete(Unit)
                work.join()
                assertEquals(200, client.post("/v1/chat/completions") { chat() }.status.value)
                assertEquals("measured", client.get("/health").json().getValue("profile").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `health status is unavailable while optimizing`() {
        val fixture = ApiFixture()
        fixture.run {
            coroutineScope {
                assertEquals(200, client.post("/v1/chat/completions") { chat() }.status.value)
                assertEquals("ok", client.get("/health").json().getValue("status").jsonPrimitive.content)
                val release = CompletableDeferred<Unit>()
                val work = launch { fixture.engine.exclusive { release.await() } }
                withTimeout(5_000) { while (!fixture.engine.state.value.optimizing) delay(10) }
                assertEquals("unavailable", client.get("/health").json().getValue("status").jsonPrimitive.content)
                release.complete(Unit)
                work.join()
                assertEquals("no_model", client.get("/health").json().getValue("status").jsonPrimitive.content)
            }
        }
    }

    private val weatherTools = """"tools":[{"type":"function","function":{"name":"get_weather"}}]"""

    @Test
    fun `use tool get_weather returns tool_calls`() = ApiFixture().run {
        val body = """{"model":"m1","messages":[{"role":"user","content":"use tool get_weather"}],$weatherTools}"""
        val response = client.post("/v1/chat/completions") { chat(body) }
        assertEquals(200, response.status.value)
        val text = response.bodyAsText()
        assertTrue(""""content":null""" in text, text)
        val choice = response.json().getValue("choices").jsonArray.single().jsonObject
        assertEquals("tool_calls", choice.getValue("finish_reason").jsonPrimitive.content)
        val call = choice.getValue("message").jsonObject.getValue("tool_calls").jsonArray.single().jsonObject
        assertEquals("function", call.getValue("type").jsonPrimitive.content)
        assertTrue(Regex("call_[A-Za-z0-9]{24}").matches(call.getValue("id").jsonPrimitive.content))
        val function = call.getValue("function").jsonObject
        assertEquals("get_weather", function.getValue("name").jsonPrimitive.content)
        assertEquals("{}", function.getValue("arguments").jsonPrimitive.content)
    }

    @Test
    fun `follow-up with a tool message answers with the tool result`() = ApiFixture().run {
        val body = """{"model":"m1","messages":[
            {"role":"user","content":"use tool get_weather"},
            {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{}"}}]},
            {"role":"tool","tool_call_id":"call_1","content":"sunny"}],$weatherTools}"""
        val choice = client.post("/v1/chat/completions") { chat(body) }.json()
            .getValue("choices").jsonArray.single().jsonObject
        assertEquals("stop", choice.getValue("finish_reason").jsonPrimitive.content)
        val message = choice.getValue("message").jsonObject
        assertEquals("Tool result: sunny", message.getValue("content").jsonPrimitive.content)
        assertNull(message["tool_calls"])
    }

    @Test
    fun `follow-up with a tool message streams the tool result`() = ApiFixture().run {
        val body = """{"model":"m1","stream":true,"messages":[
            {"role":"user","content":"use tool get_weather"},
            {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{}"}}]},
            {"role":"tool","tool_call_id":"call_1","content":"sunny"}],$weatherTools}"""
        val text = client.post("/v1/chat/completions") { chat(body) }.bodyAsText()
        assertTrue("Tool result: sunny" in text.replace("\"}", "").replace("\"content\":\"", ""), text)
        assertTrue(""""finish_reason":"stop"""" in text)
    }

    @Test
    fun `response without tools is unchanged`() = ApiFixture().run {
        val text = client.post("/v1/chat/completions") { chat() }.bodyAsText()
            .replace(Regex("\"id\":\"chatcmpl-[^\"]+\""), "\"id\":\"ID\"")
            .replace(Regex("\"created\":\\d+"), "\"created\":0")
        assertEquals(
            """{"id":"ID","object":"chat.completion","created":0,"model":"m1","choices":[{"index":0,""" +
                """"message":{"role":"assistant","content":"Hello from PocketNode."},"finish_reason":"stop"}],""" +
                """"usage":{"prompt_tokens":1,"completion_tokens":4,"total_tokens":5}}""",
            text,
        )
    }

    /** Reports [reused] kept tokens in every usage, like LiteRT-LM continuing a kept conversation. */
    private fun reusing(reused: Int): (FakeBackend) -> InferenceBackend = { fake ->
        object : InferenceBackend by fake {
            override fun generate(request: com.pocketnode.server.engine.GenerationRequest) = fake.generate(request).map { event ->
                if (event is GenerationEvent.Done) event.copy(usage = event.usage?.copy(reusedTokens = reused)) else event
            }
        }
    }

    private val followUpBody = """{"model":"m1","messages":[{"role":"user","content":"Hi"},""" +
        """{"role":"assistant","content":"Hello."},{"role":"user","content":"More"}]}"""

    @Test
    fun `v1 accepts any active key and rejects a blocked one with 401`() {
        val fixture = ApiFixture()
        fixture.run {
            val webui = fixture.keys.create("Open WebUI")
            val script = fixture.keys.create("Script")
            for (secret in listOf(TEST_KEY, webui.secret, script.secret)) {
                assertEquals(200, client.get("/v1/models") { auth(secret) }.status.value, secret)
            }
            fixture.keys.setBlocked(webui.key.id, true)
            val blocked = client.get("/v1/models") { auth(webui.secret) }
            blocked.assertError(401, "authentication_error", "invalid_api_key")
            assertEquals("Bearer", blocked.headers[HttpHeaders.WWWAuthenticate])
            client.post("/v1/chat/completions") { chat(key = webui.secret) }.assertError(401, "authentication_error", "invalid_api_key")
            assertEquals(200, client.get("/v1/models") { auth(script.secret) }.status.value)
            // Rejected requests are not logged and not counted.
            assertTrue(fixture.requests.recent().isEmpty())
            assertEquals(0, fixture.keys.list().single { it.id == webui.key.id }.requests)
        }
    }

    @Test
    fun `an unknown key gets the same 401 as a blocked key`() {
        val fixture = ApiFixture()
        fixture.run {
            val blocked = fixture.keys.create("Blocked")
            fixture.keys.setBlocked(blocked.key.id, true)
            val unknown = "pn_" + "0".repeat(32)
            val requests = listOf<suspend (String) -> io.ktor.client.statement.HttpResponse>(
                { key -> client.get("/v1/models") { auth(key) } },
                { key -> client.post("/v1/chat/completions") { chat(key = key) } },
            )
            for (send in requests) {
                val a = send(blocked.secret)
                val b = send(unknown)
                assertEquals(401, a.status.value)
                assertEquals(a.status, b.status)
                assertEquals(a.bodyAsText(), b.bodyAsText())
                fun headers(r: io.ktor.client.statement.HttpResponse) =
                    r.headers.entries().filter { it.key != HttpHeaders.Date }.associate { it.key to it.value }
                assertEquals(headers(a), headers(b))
                assertEquals("Bearer", a.headers[HttpHeaders.WWWAuthenticate])
            }
        }
    }

    @Test
    fun `v1 with auth disabled accepts no header`() {
        val fixture = ApiFixture(authDisabled = true)
        fixture.run {
            assertEquals(200, client.get("/v1/models").status.value)
            val response = client.post("/v1/chat/completions") { setBody(CHAT_BODY) }
            assertEquals(200, response.status.value)
            val record = fixture.requests.recent().single()
            assertEquals(CallerKind.OPEN, record.caller)
            assertNull(record.keyName)
            assertEquals(0, fixture.keys.list().single().requests)
        }
    }

    @Test
    fun `internal secret is accepted and recorded as APP_TEST`() {
        val fixture = ApiFixture()
        fixture.run {
            val response = client.post("/v1/chat/completions") { chat(key = fixture.keys.internalSecret) }
            assertEquals(200, response.status.value)
            val record = fixture.requests.recent().single()
            assertEquals(CallerKind.APP_TEST, record.caller)
            assertNull(record.keyName)
            assertEquals(response.json().getValue("id").jsonPrimitive.content, record.id)
            assertEquals(0, fixture.keys.list().single().requests)
        }
    }

    @Test
    fun `a finished request is recorded with key name, tokens and reused tokens`() {
        val fixture = ApiFixture(wrapBackend = reusing(3))
        fixture.run {
            val webui = fixture.keys.create("Open WebUI")
            val response = client.post("/v1/chat/completions") { chat(followUpBody, key = webui.secret) }
            assertEquals(200, response.status.value)
            val body = response.json()
            val usage = body.getValue("usage").jsonObject
            val record = assertNotNull(fixture.requests.find(body.getValue("id").jsonPrimitive.content))
            assertEquals(CallerKind.KEY, record.caller)
            assertEquals("Open WebUI", record.keyName)
            assertEquals("m1", record.model)
            assertEquals(usage.getValue("prompt_tokens").jsonPrimitive.int, record.promptTokens)
            assertEquals(4, record.completionTokens)
            assertEquals(3, record.reusedTokens)
            assertTrue(record.followUp)
            assertEquals("ok", record.outcome)
            assertTrue(record.durationMs >= 0)
            assertTrue(record.timeMillis > 1_700_000_000_000)

            val stream = client.post("/v1/chat/completions") {
                chat("""{"stream":true,"messages":[{"role":"user","content":"Hi"}]}""", key = webui.secret)
            }.bodyAsText()
            assertTrue(stream.endsWith("data: [DONE]\n\n"), stream)
            val streamed = fixture.requests.recent().first()
            assertTrue(streamed.id in stream)
            assertEquals("m1", streamed.model)
            assertEquals(4, streamed.completionTokens)
            assertEquals(3, streamed.reusedTokens)
            assertFalse(streamed.followUp)
            assertEquals("ok", streamed.outcome)
            assertEquals(2, fixture.requests.todayCount())
            assertEquals(2, fixture.keys.list().single { it.id == webui.key.id }.requests)
        }
    }

    @Test
    fun `failed and rejected requests are recorded as error`() {
        val backend = FakeBackend(failAfterTokens = 2)
        val fixture = ApiFixture(backend)
        fixture.run {
            client.post("/v1/chat/completions") { chat() }.assertError(500, "server_error", "internal_error")
            val stream = client.post("/v1/chat/completions") {
                chat("""{"model":"m1","stream":true,"messages":[{"role":"user","content":"Hi"}]}""")
            }.bodyAsText()
            assertTrue("internal_error" in stream, stream)
            backend.failAfterTokens = null
            client.post("/v1/chat/completions") { chat("""{"model":"fehlt","messages":[{"role":"user","content":"Hi"}]}""") }
                .assertError(404, "invalid_request_error", "model_not_found")
            client.post("/v1/chat/completions") { chat("""{"messages": [""") }
                .assertError(400, "invalid_request_error", "invalid_json")
            val records = fixture.requests.recent()
            assertEquals(listOf("error", "error", "error", "error"), records.map { it.outcome })
            assertEquals(listOf(null, "fehlt", "m1", "m1"), records.map { it.model })
            assertEquals(4, fixture.keys.list().single().requests)
        }
    }

    @Test
    fun `a request rejected because the device is too hot is recorded as error`() {
        val fixture = ApiFixture(gate = { EngineException.Unavailable("Device too hot", 30) })
        fixture.run {
            client.post("/v1/chat/completions") { chat() }.assertError(503, "server_error", "unavailable")
            val record = fixture.requests.recent().single()
            assertEquals("error", record.outcome)
            assertEquals("m1", record.model)
            assertNull(record.promptTokens)
        }
    }

    @Test
    fun `blocking a key during a stream lets the stream finish and rejects the next request`() {
        val fixture = ApiFixture(FakeBackend(tokenDelayMs = 100))
        fixture.run {
            coroutineScope {
                val webui = fixture.keys.create("Open WebUI")
                val running = async {
                    client.post("/v1/chat/completions") {
                        chat("""{"stream":true,"messages":[{"role":"user","content":"Hi"}]}""", key = webui.secret)
                    }
                }
                withTimeout(5_000) { while (!fixture.engine.state.value.running) delay(10) }
                fixture.keys.setBlocked(webui.key.id, true)
                val response = running.await()
                assertEquals(200, response.status.value)
                val text = response.bodyAsText()
                assertTrue(text.endsWith("data: [DONE]\n\n"), text)
                assertTrue("PocketNode" in text, text)
                assertEquals("ok", fixture.requests.recent().single().outcome)
                client.post("/v1/chat/completions") { chat(key = webui.secret) }
                    .assertError(401, "authentication_error", "invalid_api_key")
                assertEquals(1, fixture.requests.recent().size)
            }
        }
    }

    @Test
    fun `wire usage object still has only prompt, completion and total tokens`() = ApiFixture(wrapBackend = reusing(3)).run {
        val expected = setOf("prompt_tokens", "completion_tokens", "total_tokens")
        val body = client.post("/v1/chat/completions") { chat(followUpBody) }.json()
        assertEquals(expected, body.getValue("usage").jsonObject.keys)
        val stream = client.post("/v1/chat/completions") {
            chat("""{"stream":true,"stream_options":{"include_usage":true},"messages":[{"role":"user","content":"Hi"}]}""")
        }.bodyAsText()
        val usageChunk = stream.trimEnd().split("\n\n").map { it.removePrefix("data: ") }
            .filter { it != "[DONE]" }.map { ApiJson.parseToJsonElement(it).jsonObject }
            .single { it.containsKey("usage") }
        assertEquals(expected, usageChunk.getValue("usage").jsonObject.keys)
        assertFalse("reused" in stream)
    }

    private fun imagePart(url: String) = """{"type":"image_url","image_url":{"url":"$url"}}"""

    @Test
    fun `image request reaches the engine with resolved images first and text as before`() {
        val seen = CopyOnWriteArrayList<GenerationRequest>()
        val linked = jpegBytes(200)
        val inline = pngBytes(100)
        val fixture = ApiFixture(wrapBackend = capturing(seen), imageFetcher = { _, _, _, _ -> linked })
        fixture.run {
            val response = client.post("/v1/chat/completions") {
                chat(
                    """{"model":"m1","messages":[{"role":"user","content":[{"type":"text","text":"What is this?"},""" +
                        imagePart("http://192.168.1.5/cat.jpg") + "," + imagePart(dataUrl(inline)) + "]}]}",
                )
            }
            assertEquals(200, response.status.value)
            val message = seen.single().messages.single()
            assertEquals("What is this?", message.text)
            assertEquals(listOf(sha256(linked) to "image/jpeg", sha256(inline) to "image/png"), message.images.map { it.sha256 to it.mime })
        }
    }

    @Test
    fun `five images over the whole request incl history are too_many_images and are recorded as error`() {
        val fixture = ApiFixture()
        fixture.run {
            val image = imagePart(dataUrl(pngBytes()))
            val response = client.post("/v1/chat/completions") {
                chat(
                    """{"messages":[{"role":"user","content":[$image,$image]},{"role":"assistant","content":"Two."},""" +
                        """{"role":"user","content":[$image,$image,$image]}]}""",
                )
            }
            val message = response.assertError(400, "invalid_request_error", "too_many_images")
            assertTrue("5" in message && "4" in message, message)
            assertEquals(0, fixture.backend.generateCalls)
            assertEquals("error", fixture.requests.recent().single().outcome)
        }
    }

    @Test
    fun `image in a system or assistant message is image_not_allowed_here`() = ApiFixture().run {
        val image = imagePart(dataUrl(pngBytes()))
        client.post("/v1/chat/completions") {
            chat("""{"messages":[{"role":"system","content":[$image]},{"role":"user","content":"Hi"}]}""")
        }.assertError(400, "invalid_request_error", "image_not_allowed_here")
    }

    @Test
    fun `link with internet off is internet_disabled and data images still work`() {
        val fixture = ApiFixture(internetAccess = { false })
        fixture.run {
            client.post("/v1/chat/completions") {
                chat("""{"messages":[{"role":"user","content":[${imagePart("https://example.org/a.png")}]}]}""")
            }.assertError(400, "invalid_request_error", "internet_disabled")
            val ok = client.post("/v1/chat/completions") {
                chat("""{"messages":[{"role":"user","content":[${imagePart(dataUrl(pngBytes()))}]}]}""")
            }
            assertEquals(200, ok.status.value)
        }
    }

    @Test
    fun `unusable image bytes and failed downloads return their codes`() {
        val fixture = ApiFixture(imageFetcher = { _, _, _, _ -> "<html></html>".toByteArray() })
        fixture.run {
            client.post("/v1/chat/completions") {
                chat("""{"messages":[{"role":"user","content":[${imagePart("https://example.org/a.png")}]}]}""")
            }.assertError(400, "invalid_request_error", "unsupported_image")
            client.post("/v1/chat/completions") {
                chat("""{"messages":[{"role":"user","content":[${imagePart("data:image/png;base64,%%%")}]}]}""")
            }.assertError(400, "invalid_request_error", "unsupported_image")
        }
        ApiFixture(imageFetcher = { _, _, _, _ -> throw java.io.IOException("reset") }).run {
            client.post("/v1/chat/completions") {
                chat("""{"messages":[{"role":"user","content":[${imagePart("https://example.org/a.png")}]}]}""")
            }.assertError(400, "invalid_request_error", "image_download_failed")
        }
    }

    @Test
    fun `a slow download does not block another client's text request`() {
        val downloadStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = ApiFixture(
            imageFetcher = { _, _, _, _ ->
                downloadStarted.complete(Unit)
                release.await()
                pngBytes()
            },
        )
        fixture.run {
            coroutineScope {
                val imageRequest = async {
                    client.post("/v1/chat/completions") {
                        chat("""{"messages":[{"role":"user","content":[${imagePart("http://example.org/slow.png")}]}]}""")
                    }
                }
                withTimeout(10_000) { downloadStarted.await() }
                // The download is running and holds nothing of the engine.
                assertEquals(0, fixture.engine.state.value.waiting)
                assertFalse(fixture.engine.state.value.running)
                val text = withTimeout(10_000) { client.post("/v1/chat/completions") { chat() } }
                assertEquals(200, text.status.value)
                assertFalse(imageRequest.isCompleted)
                release.complete(Unit)
                assertEquals(200, withTimeout(10_000) { imageRequest.await() }.status.value)
                assertEquals(2, fixture.backend.generateCalls)
            }
        }
    }

    @Test
    fun `a link image to a too-hot engine returns the hot error without calling the fetcher`() {
        val fetches = AtomicInteger()
        val fixture = ApiFixture(
            gate = { EngineException.TooHot(30) },
            imageFetcher = { _, _, _, _ -> fetches.incrementAndGet(); pngBytes() },
        )
        fixture.run {
            val response = client.post("/v1/chat/completions") {
                chat("""{"messages":[{"role":"user","content":[${imagePart("http://example.org/a.png")}]}]}""")
            }
            response.assertError(503, "server_error", "too_hot")
            assertEquals("30", response.headers[HttpHeaders.RetryAfter])
            assertEquals(0, fetches.get())
            assertEquals("error", fixture.requests.recent().single().outcome)
        }
    }

    @Test
    fun `image request to a text model is refused before any download or load`() {
        val fetches = AtomicInteger()
        val fixture = ApiFixture(backend = FakeBackend(), imageFetcher = { _, _, _, _ -> fetches.incrementAndGet(); pngBytes() })
        fixture.run {
            val message = client.post("/v1/chat/completions") {
                chat("""{"model":"m2","messages":[{"role":"user","content":[${imagePart("http://example.org/a.png")}]}]}""")
            }.assertError(400, "invalid_request_error", "images_not_supported")
            assertEquals("This model cannot read images", message)
            assertEquals(0, fetches.get())
            assertEquals(emptyList(), fixture.backend.loadCalls)
            assertEquals("error", fixture.requests.recent().single().outcome)
            assertEquals("m2", fixture.requests.recent().single().model)
            // Text requests to the same model still work.
            assertEquals(200, client.post("/v1/chat/completions") { chat() }.status.value)
        }
    }

    @Test
    fun `a text follow-up whose history holds an image is refused for a text model`() {
        val fixture = ApiFixture(backend = FakeBackend())
        fixture.run {
            val image = imagePart(dataUrl(pngBytes()))
            client.post("/v1/chat/completions") {
                chat(
                    """{"model":"m1","messages":[{"role":"user","content":[{"type":"text","text":"What?"},$image]},""" +
                        """{"role":"assistant","content":"No idea."},{"role":"user","content":"Look again."}]}""",
                )
            }.assertError(400, "invalid_request_error", "images_not_supported")
            assertEquals(0, fixture.backend.generateCalls)
            assertEquals(emptyList(), fixture.backend.loadCalls)
        }
    }

    @Test
    fun `image request to a vision model is answered with the images`() = ApiFixture().run {
        val image = pngBytes()
        val body = client.post("/v1/chat/completions") {
            chat("""{"model":"m1","messages":[{"role":"user","content":[{"type":"text","text":"Hi"},${imagePart(dataUrl(image))}]}]}""")
        }.json()
        val content = body.getValue("choices").jsonArray.single().jsonObject.getValue("message").jsonObject.getValue("content").jsonPrimitive.content
        assertTrue(content.startsWith("[images: 1 ${sha256(image).take(8)}] "), content)
    }

    @Test
    fun `the default test fetcher fails loudly`() {
        val fixture = ApiFixture()
        fixture.run {
            client.post("/v1/chat/completions") {
                chat("""{"messages":[{"role":"user","content":[${imagePart("http://example.org/a.png")}]}]}""")
            }.assertError(500, "server_error", "internal_error")
            assertTrue(fixture.logs.any { NO_FETCHER in (it.error?.message ?: "") }, fixture.logs.toString())
        }
    }

    @Test
    fun `the parsed chat body keeps no reference to the body bytes`() {
        var body: ByteArray? = (
            """{"model":"m1","stream":true,"stream_options":{"include_usage":true},"messages":[{"role":"user","content":[""" +
                imagePart(dataUrl(pngBytes(100_000))) + "]}]}"
            ).toByteArray()
        val bodyRef = java.lang.ref.WeakReference(body)
        var model: String? = null
        val input = parseChatBody(body!!) { model = it }
        body = null
        assertEquals("m1", model)
        assertEquals("m1", input.modelId)
        assertTrue(input.stream)
        assertTrue(input.includeUsage)
        assertEquals(1, input.parsed.imageCount)
        // Best effort: a few collections, the body must be gone while the parsed input is still in use.
        repeat(20) { if (bodyRef.get() != null) { System.gc(); Thread.sleep(20) } }
        assertNull(bodyRef.get())
        assertEquals(1, input.parsed.imageCount)
    }

    @Test
    fun `a chat body without Content-Length is read and limited too`() = ApiFixture().run {
        fun chunked(text: String) = object : io.ktor.http.content.OutgoingContent.WriteChannelContent() {
            override val contentType = io.ktor.http.ContentType.Application.Json
            override suspend fun writeTo(channel: io.ktor.utils.io.ByteWriteChannel) {
                text.toByteArray().asList().chunked(1024).forEach { channel.writeFully(it.toByteArray()) }
            }
        }
        val ok = client.post("/v1/chat/completions") { auth(); setBody(chunked(CHAT_BODY)) }
        assertEquals(200, ok.status.value, ok.bodyAsText())
        val prefix = """{"messages":[{"role":"user","content":""""
        val big = prefix + "x".repeat(56 * 1024 * 1024 - prefix.length + 1) + """"}]}"""
        client.post("/v1/chat/completions") { auth(); setBody(chunked(big)) }
            .assertError(413, "invalid_request_error", "request_too_large")
    }
}
