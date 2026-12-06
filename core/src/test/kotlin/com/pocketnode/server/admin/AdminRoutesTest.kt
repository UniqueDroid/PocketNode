package com.pocketnode.server.admin

import com.pocketnode.server.api.ApiDeps
import com.pocketnode.server.api.ApiFixture
import com.pocketnode.server.api.ApiJson
import com.pocketnode.server.api.LogEntry
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.api.TEST_KEY
import com.pocketnode.server.api.assertError
import com.pocketnode.server.api.capturing
import com.pocketnode.server.api.chat
import com.pocketnode.server.api.dataUrl
import com.pocketnode.server.api.json
import com.pocketnode.server.api.pngBytes
import com.pocketnode.server.api.pocketNodeModule
import com.pocketnode.server.api.sha256
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.GenerationRequest
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.application.install
import io.ktor.server.application.plugin
import io.ktor.server.request.path
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PASSWORD = "correct horse"

/** The API module with the web admin: [FakeAdminBackend], an [AdminState] sharing the fixture's keys and log. */
private class AdminFixture(
    val api: ApiFixture = ApiFixture(),
    passwordSet: Boolean = true,
    val cors: Boolean = false,
    val state: AdminState = AdminState(api.keys, api.requests),
) {
    val backend = FakeAdminBackend(hash = if (passwordSet) PasswordHasher.hash(PASSWORD, 1_000) else null)
    val logs = CopyOnWriteArrayList<LogEntry>()

    fun deps(admin: AdminDeps = AdminDeps(state, backend)) = ApiDeps(
        api.engine,
        api.catalog,
        keys = api.keys,
        requests = api.requests,
        corsEnabled = { cors },
        version = "9.9.9",
        log = { level, message, error -> logs += LogEntry(level, message, error) },
        admin = admin,
    )

    fun run(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { pocketNodeModule(deps()) }
        block()
    }
}

/** Marks a state-changing request as coming from the admin page. */
private fun HttpRequestBuilder.page(cookie: String? = null) {
    header(ADMIN_HEADER, "1")
    if (cookie != null) header(HttpHeaders.Cookie, cookie)
}

private fun HttpRequestBuilder.jsonBody(body: String) {
    contentType(ContentType.Application.Json)
    setBody(body)
}

private suspend fun ApplicationTestBuilder.login(password: String = PASSWORD): HttpResponse =
    client.post("/admin/api/login") {
        page()
        jsonBody("""{"password":"$password"}""")
    }

/** Signs in and returns the `Cookie` header value for the new session. */
private suspend fun ApplicationTestBuilder.signIn(): String {
    val response = login()
    assertEquals(200, response.status.value, response.bodyAsText())
    return response.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
}

private suspend fun HttpResponse.array(): JsonArray = ApiJson.parseToJsonElement(bodyAsText()).jsonArray

class AdminRoutesTest {
    @Test
    fun `state is public and says password not set`() = AdminFixture(passwordSet = false).run {
        val response = client.get("/admin/api/state")
        assertEquals(200, response.status.value)
        val body = response.json()
        assertFalse(body.getValue("signed_in").jsonPrimitive.boolean)
        assertFalse(body.getValue("password_set").jsonPrimitive.boolean)
        assertEquals("9.9.9", body.getValue("version").jsonPrimitive.content)
    }

    @Test
    fun `state says signed in with a valid session`() = AdminFixture().run {
        assertFalse(client.get("/admin/api/state").json().getValue("signed_in").jsonPrimitive.boolean)
        val cookie = signIn()
        val body = client.get("/admin/api/state") { header(HttpHeaders.Cookie, cookie) }.json()
        assertTrue(body.getValue("signed_in").jsonPrimitive.boolean)
        assertTrue(body.getValue("password_set").jsonPrimitive.boolean)
    }

    @Test
    fun `login without a password set is 409 password_not_set`() = AdminFixture(passwordSet = false).run {
        login().assertError(409, "invalid_request_error", "password_not_set")
    }

    @Test
    fun `login sets an HttpOnly SameSite Strict cookie with Path admin`() {
        val fixture = AdminFixture()
        fixture.run {
            val response = login()
            assertEquals(200, response.status.value)
            val cookie = response.headers[HttpHeaders.SetCookie]!!
            val token = cookie.substringBefore(';').substringAfter("pn_admin=")
            assertTrue(Regex("[A-Za-z0-9_-]{43}").matches(token), cookie)
            val attributes = cookie.split(';').drop(1).map { it.trim() }
            assertTrue("HttpOnly" in attributes, cookie)
            assertTrue("SameSite=Strict" in attributes, cookie)
            assertTrue("Path=/admin" in attributes, cookie)
            assertTrue(fixture.state.sessions.valid(token, fixture.backend.hash))
            assertFalse(token in response.bodyAsText())
        }
    }

    @Test
    fun `wrong password is 401 and the sixth try is 429 with Retry-After`() {
        val fixture = AdminFixture()
        fixture.run {
            repeat(5) {
                val response = login("wrong password")
                response.assertError(401, "authentication_error", "invalid_password")
                assertNull(response.headers[HttpHeaders.SetCookie])
            }
            val locked = login("wrong password")
            locked.assertError(429, "rate_limit_error", "sign_in_locked")
            assertEquals("60", locked.headers[HttpHeaders.RetryAfter])
            val warnings = fixture.logs.filter { it.level == ServerLog.Level.WARN && "sign-in" in it.message }
            assertEquals(5, warnings.size, fixture.logs.toString())
            assertTrue(warnings.all { "localhost" in it.message }, warnings.toString())
        }
    }

    @Test
    fun `correct password during a lock-out is refused`() {
        val fixture = AdminFixture()
        fixture.run {
            repeat(5) { login("wrong password") }
            repeat(3) {
                val response = login()
                response.assertError(429, "rate_limit_error", "sign_in_locked")
                assertNull(response.headers[HttpHeaders.SetCookie])
            }
            // Refused tries are not counted as failures: the lock did not grow beyond its first 60 s.
            val lockMs = fixture.state.throttle.lockedForMs("localhost")
            assertTrue(lockMs in 1..60_000, "lock is $lockMs ms")
        }
    }

    @Test
    fun `a successful sign-in resets the failures of the ip`() {
        val fixture = AdminFixture()
        fixture.run {
            repeat(4) { login("wrong password") }
            signIn()
            repeat(4) { login("wrong password").assertError(401, "authentication_error", "invalid_password") }
            assertEquals(0L, fixture.state.throttle.lockedForMs("localhost"))
        }
    }

    @Test
    fun `api calls without a session are 401`() = testApplication {
        val fixture = AdminFixture()
        val routes = mutableListOf<Pair<HttpMethod, String>>()
        application {
            pocketNodeModule(fixture.deps())
            monitor.subscribe(ApplicationStarted) {
                for (route in plugin(RoutingRoot).getAllRoutes()) {
                    val text = route.toString()
                    val method = Regex("""\(method:(\w+)\)""").find(text)?.groupValues?.get(1) ?: continue
                    // Drop selector markers such as "(admin session)" and fill path parameters.
                    val path = text.substringBefore("/(method:").replace(Regex("""/\([^)]*\)"""), "")
                        .replace(Regex("""\{[^}]*\}"""), "x")
                    routes += HttpMethod.parse(method) to path
                }
            }
        }
        startApplication()
        val api = routes.filter { it.second.startsWith("/admin/api/") }
        val public = setOf("/admin/api/state", "/admin/api/login")
        assertTrue(api.size >= 20, "Routes under /admin/api not found: $routes")
        assertEquals(public, api.map { it.second }.filter { it in public }.toSet())
        for ((method, path) in api.filter { it.second !in public }) {
            for (cookie in listOf(null, "pn_admin=not-a-session")) {
                val response = client.request(path) {
                    this.method = method
                    page(cookie)
                }
                assertEquals(401, response.status.value, "$method $path is reachable without a session")
                response.assertError(401, "authentication_error", "not_signed_in")
            }
        }
        assertTrue(fixture.backend.events.isEmpty(), fixture.backend.events.toString())
    }

    @Test
    fun `logout invalidates the session`() = AdminFixture().run {
        val cookie = signIn()
        assertEquals(200, client.get("/admin/api/status") { header(HttpHeaders.Cookie, cookie) }.status.value)
        val logout = client.post("/admin/api/logout") { page(cookie) }
        assertEquals(204, logout.status.value)
        val cleared = logout.headers[HttpHeaders.SetCookie]!!
        assertTrue(cleared.startsWith("pn_admin=;"), cleared)
        assertTrue("Max-Age=0" in cleared, cleared)
        client.get("/admin/api/status") { header(HttpHeaders.Cookie, cookie) }
            .assertError(401, "authentication_error", "not_signed_in")
    }

    @Test
    fun `removing the password signs every session out`() {
        val fixture = AdminFixture()
        fixture.run {
            val cookie = signIn()
            fixture.backend.hash = null
            client.get("/admin/api/status") { header(HttpHeaders.Cookie, cookie) }
                .assertError(401, "authentication_error", "not_signed_in")
            val state = client.get("/admin/api/state") { header(HttpHeaders.Cookie, cookie) }.json()
            assertFalse(state.getValue("signed_in").jsonPrimitive.boolean)
            assertFalse(state.getValue("password_set").jsonPrimitive.boolean)
        }
    }

    @Test
    fun `a sign-in in flight when the password changes leaves no valid session`() {
        val fixture = AdminFixture()
        val changed = PasswordHasher.hash("battery staple", 1_000)
        // The login has read the old hash; while it verifies, the app stores a new password and ends all sessions.
        fixture.backend.onPasswordHashRead = {
            fixture.backend.onPasswordHashRead = null
            fixture.backend.hash = changed
            fixture.state.sessions.clear()
        }
        fixture.run {
            val response = login()
            val cookie = response.headers[HttpHeaders.SetCookie]?.substringBefore(';')
            if (cookie != null) {
                client.get("/admin/api/status") { header(HttpHeaders.Cookie, cookie) }
                    .assertError(401, "authentication_error", "not_signed_in")
                val state = client.get("/admin/api/state") { header(HttpHeaders.Cookie, cookie) }.json()
                assertFalse(state.getValue("signed_in").jsonPrimitive.boolean)
            }
            // The new password signs in as usual.
            val fresh = login("battery staple")
            assertEquals(200, fresh.status.value, fresh.bodyAsText())
            val freshCookie = fresh.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
            assertEquals(200, client.get("/admin/api/status") { header(HttpHeaders.Cookie, freshCookie) }.status.value)
        }
    }

    @Test
    fun `admin responses carry security headers, api responses also no-store`() = AdminFixture().run {
        val noRedirects = createClient { followRedirects = false }
        fun HttpResponse.assertSecurityHeaders(what: String) {
            assertEquals("nosniff", headers["X-Content-Type-Options"], what)
            assertEquals("DENY", headers["X-Frame-Options"], what)
            assertEquals("no-referrer", headers["Referrer-Policy"], what)
        }
        fun HttpResponse.assertNoStore(what: String) =
            assertTrue(headers.getAll(HttpHeaders.CacheControl).orEmpty().any { "no-store" in it }, "$what: ${headers.getAll(HttpHeaders.CacheControl)}")

        for (path in listOf("/admin/", "/admin/js/app.js", "/admin/missing.js")) {
            client.get(path).assertSecurityHeaders(path)
        }
        noRedirects.get("/admin").assertSecurityHeaders("/admin redirect")
        val cookie = signIn()
        val api = listOf(
            client.get("/admin/api/state") to "state",
            login() to "login",
            client.get("/admin/api/status") { header(HttpHeaders.Cookie, cookie) } to "status",
            client.get("/admin/api/status") to "status without session (401)",
            client.post("/admin/api/unload") to "without page header (403)",
            client.get("/admin/api/nothing") { header(HttpHeaders.Cookie, cookie) } to "unknown api path (404)",
        )
        for ((response, what) in api) {
            response.assertSecurityHeaders(what)
            response.assertNoStore(what)
        }
        // The public API keeps its headers as they were.
        val v1 = client.get("/v1/models") { header(HttpHeaders.Authorization, "Bearer $TEST_KEY") }
        assertNull(v1.headers["X-Frame-Options"])
    }

    @Test
    fun `state-changing call without X-PocketNode-Admin header is 403`() {
        val fixture = AdminFixture()
        fixture.run {
            val cookie = signIn()
            for (value in listOf(null, "0", "yes")) {
                client.post("/admin/api/unload") {
                    header(HttpHeaders.Cookie, cookie)
                    if (value != null) header(ADMIN_HEADER, value)
                }.assertError(403, "permission_error", "csrf_check_failed")
            }
            client.post("/admin/api/login") { jsonBody("""{"password":"$PASSWORD"}""") }
                .assertError(403, "permission_error", "csrf_check_failed")
            val key = fixture.api.keys.create("Script")
            client.patch("/admin/api/keys/${key.key.id}") {
                header(HttpHeaders.Cookie, cookie)
                jsonBody("""{"blocked":true}""")
            }.assertError(403, "permission_error", "csrf_check_failed")
            client.patch("/admin/api/settings") {
                header(HttpHeaders.Cookie, cookie)
                jsonBody("""{"port":9090}""")
            }.assertError(403, "permission_error", "csrf_check_failed")
            client.delete("/admin/api/keys/${key.key.id}") { header(HttpHeaders.Cookie, cookie) }
                .assertError(403, "permission_error", "csrf_check_failed")
            val unchanged = fixture.api.keys.list().single { it.id == key.key.id }
            assertFalse(unchanged.blocked)
            assertEquals(8080, fixture.backend.settings.port)
            assertTrue(fixture.backend.events.isEmpty(), fixture.backend.events.toString())
            // Reading needs no header.
            assertEquals(200, client.get("/admin/api/settings") { header(HttpHeaders.Cookie, cookie) }.status.value)
        }
    }

    @Test
    fun `foreign Origin is 403`() {
        val fixture = AdminFixture()
        fixture.run {
            val cookie = signIn()
            for (origin in listOf("http://evil.example:8080", "http://192.168.1.5:9999", "https://192.168.1.5:8080", "null", "not a url")) {
                client.post("/admin/api/unload") {
                    page(cookie)
                    header(HttpHeaders.Host, "192.168.1.5:8080")
                    header(HttpHeaders.Origin, origin)
                }.assertError(403, "permission_error", "csrf_check_failed")
            }
            // An Origin without a Host to compare with is refused too.
            client.post("/admin/api/unload") {
                page(cookie)
                header(HttpHeaders.Origin, "http://192.168.1.5:8080")
            }.assertError(403, "permission_error", "csrf_check_failed")
            assertTrue(fixture.backend.events.isEmpty())
            val same = client.post("/admin/api/unload") {
                page(cookie)
                header(HttpHeaders.Host, "192.168.1.5:8080")
                header(HttpHeaders.Origin, "http://192.168.1.5:8080")
            }
            assertEquals(204, same.status.value)
            assertEquals(listOf("unload"), fixture.backend.events)
        }
    }

    @Test
    fun `sameOrigin compares scheme, host and port with default ports filled in`() {
        assertTrue(sameOrigin("http://192.168.1.5:8080", "http", "192.168.1.5:8080"))
        assertTrue(sameOrigin("http://Phone.local", "http", "phone.local:80"))
        assertTrue(sameOrigin("https://phone.local", "https", "phone.local"))
        assertTrue(sameOrigin("http://[fe80::1]:8080", "http", "[fe80::1]:8080"))
        assertFalse(sameOrigin("http://phone.local:8081", "http", "phone.local:8080"))
        assertFalse(sameOrigin("https://phone.local:8080", "http", "phone.local:8080"))
        assertFalse(sameOrigin("https://phone.local", "https", "phone.local:80"))
        assertFalse(sameOrigin("http://evil.example", "http", "phone.local"))
        assertFalse(sameOrigin("file://phone.local", "file", "phone.local"))
        assertFalse(sameOrigin("null", "http", "phone.local"))
        assertFalse(sameOrigin("http://phone.local", "http", null))
        assertFalse(sameOrigin("http://phone.local", "http", "x@phone.local"))
        assertFalse(sameOrigin("http://phone.local", "http", "phone.local:abc"))
    }

    @Test
    fun `admin responses have no CORS headers even with CORS on`() = AdminFixture(cors = true).run {
        val origin = "http://webui.local"
        val cookie = signIn()
        val responses = listOf(
            client.get("/admin/api/state") { header(HttpHeaders.Origin, origin) },
            client.get("/admin/api/status") {
                header(HttpHeaders.Cookie, cookie)
                header(HttpHeaders.Origin, origin)
            },
            client.get("/admin/") { header(HttpHeaders.Origin, origin) },
            client.get("/admin") { header(HttpHeaders.Origin, origin) },
            client.get("/admin/missing.js") { header(HttpHeaders.Origin, origin) },
            client.get("/admin/api/nope") { header(HttpHeaders.Origin, origin) },
            client.get("/admin/api/keys") { header(HttpHeaders.Origin, origin) },
            client.post("/admin/api/unload") {
                header(HttpHeaders.Cookie, cookie)
                header(HttpHeaders.Origin, origin)
            },
            client.options("/admin/api/status") { header(HttpHeaders.Origin, origin) },
            client.get("/") { header(HttpHeaders.Origin, origin) },
            client.options("/admin/api/login") {
                header(HttpHeaders.Origin, origin)
                header(HttpHeaders.AccessControlRequestMethod, "POST")
                header(HttpHeaders.AccessControlRequestHeaders, "content-type,x-pocketnode-admin")
            },
        )
        for (response in responses) {
            val cors = response.headers.names().filter { it.startsWith("Access-Control-", ignoreCase = true) }
            assertTrue(cors.isEmpty(), "${response.call.request.url}: $cors")
        }
        // The public API keeps its CORS headers.
        assertEquals("*", client.get("/health") { header(HttpHeaders.Origin, origin) }.headers[HttpHeaders.AccessControlAllowOrigin])
        val preflight = client.options("/v1/chat/completions") {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(HttpHeaders.AccessControlRequestHeaders, "authorization,content-type")
        }
        assertEquals(200, preflight.status.value)
        assertEquals("*", preflight.headers[HttpHeaders.AccessControlAllowOrigin])
    }

    @Test
    fun `created key secret appears once and never in GET keys`() {
        val fixture = AdminFixture()
        fixture.run {
            val cookie = signIn()
            val created = client.post("/admin/api/keys") {
                page(cookie)
                jsonBody("""{"name":"  Open WebUI "}""")
            }
            assertEquals(201, created.status.value)
            val body = created.json()
            val secret = body.getValue("secret").jsonPrimitive.content
            assertTrue(Regex("pn_[0-9a-f]{32}").matches(secret), secret)
            val key = body.getValue("key").jsonObject
            assertEquals("Open WebUI", key.getValue("name").jsonPrimitive.content)
            assertEquals(secret.take(7), key.getValue("prefix").jsonPrimitive.content)
            assertEquals(
                setOf("id", "name", "prefix", "created_at", "requests", "blocked"),
                key.keys,
                "last_used_at is left out while null",
            )
            // The new key works for /v1.
            assertEquals(200, client.get("/v1/models") { header(HttpHeaders.Authorization, "Bearer $secret") }.status.value)
            // One counted use of the test key, so the list shows usage.
            assertEquals(200, client.post("/v1/chat/completions") { chat() }.status.value)

            val listText = client.get("/admin/api/keys") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            assertFalse(secret in listText, listText)
            assertFalse("hash" in listText, listText)
            val hash = fixture.api.keys.list().first { it.name == "Open WebUI" }.hash
            assertFalse(hash in listText, listText)
            val list = ApiJson.parseToJsonElement(listText).jsonArray.map { it.jsonObject }
            assertEquals(listOf("Test key", "Open WebUI"), list.map { it.getValue("name").jsonPrimitive.content })
            val (used, unused) = list
            assertEquals(1L, used.getValue("requests").jsonPrimitive.long)
            assertTrue("last_used_at" in used.keys, used.toString())
            assertEquals(0L, unused.getValue("requests").jsonPrimitive.long)
            assertFalse("last_used_at" in unused.keys, unused.toString())
        }
    }

    @Test
    fun `keys can be renamed, blocked and deleted, with errors in the api shape`() {
        val fixture = AdminFixture()
        fixture.run {
            val cookie = signIn()
            val created = fixture.api.keys.create("Script")
            val id = created.key.id

            val renamed = client.patch("/admin/api/keys/$id") {
                page(cookie)
                jsonBody("""{"name":"Cron","blocked":true}""")
            }
            assertEquals(200, renamed.status.value)
            val dto = renamed.json()
            assertEquals("Cron", dto.getValue("name").jsonPrimitive.content)
            assertTrue(dto.getValue("blocked").jsonPrimitive.boolean)
            assertFalse("hash" in dto.keys)
            assertEquals(401, client.get("/v1/models") { header(HttpHeaders.Authorization, "Bearer ${created.secret}") }.status.value)

            client.patch("/admin/api/keys/$id") {
                page(cookie)
                jsonBody("""{"name":"test KEY"}""")
            }.assertError(400, "invalid_request_error", "key_name_taken")
            client.post("/admin/api/keys") {
                page(cookie)
                jsonBody("""{"name":"TEST key"}""")
            }.assertError(400, "invalid_request_error", "key_name_taken")
            client.post("/admin/api/keys") {
                page(cookie)
                jsonBody("""{"name":"   "}""")
            }.assertError(400, "invalid_request_error", "invalid_key_name")
            client.post("/admin/api/keys") {
                page(cookie)
                jsonBody("""{"name":"${"x".repeat(41)}"}""")
            }.assertError(400, "invalid_request_error", "invalid_key_name")
            client.patch("/admin/api/keys/nope") {
                page(cookie)
                jsonBody("""{"blocked":false}""")
            }.assertError(404, "invalid_request_error", "key_not_found")
            client.post("/admin/api/keys") {
                page(cookie)
                jsonBody("""{"nam":"x"}""")
            }.assertError(400, "invalid_request_error", "invalid_json")

            assertEquals(204, client.delete("/admin/api/keys/$id") { page(cookie) }.status.value)
            assertTrue(fixture.api.keys.list().none { it.id == id })
            client.delete("/admin/api/keys/$id") { page(cookie) }.assertError(404, "invalid_request_error", "key_not_found")
        }
    }

    @Test
    fun `settings change that needs a restart responds before restarting`() {
        val events = CopyOnWriteArrayList<String>()
        val fixture = AdminFixture()
        val backend = FakeAdminBackend(fixture.backend.hash, events)
        testApplication {
            application {
                install(
                    createApplicationPlugin("ResponseMarker") {
                        on(ResponseSent) { call -> if (call.request.path() == "/admin/api/settings") events += "response sent" }
                    },
                )
                pocketNodeModule(fixture.deps(AdminDeps(fixture.state, backend)))
            }
            val cookie = signIn()
            val response = client.patch("/admin/api/settings") {
                page(cookie)
                jsonBody("""{"port":9090}""")
            }
            assertEquals(200, response.status.value)
            val body = response.json()
            assertTrue(body.getValue("restarting").jsonPrimitive.boolean)
            assertEquals(9090L, body.getValue("port").jsonPrimitive.long)
            assertEquals(listOf("updateSettings", "response sent", "restart"), events)

            events.clear()
            val noRestart = client.patch("/admin/api/settings") {
                page(cookie)
                jsonBody("""{"autostart":true}""")
            }.json()
            assertFalse(noRestart.getValue("restarting").jsonPrimitive.boolean)
            assertEquals(listOf("updateSettings", "response sent"), events)
            assertTrue(backend.settings.autostart)
        }
    }

    @Test
    fun `admin settings expose and patch internet_access`() {
        val events = CopyOnWriteArrayList<String>()
        val fixture = AdminFixture()
        val backend = FakeAdminBackend(fixture.backend.hash, events)
        testApplication {
            application { pocketNodeModule(fixture.deps(AdminDeps(fixture.state, backend))) }
            val cookie = signIn()
            val before = client.get("/admin/api/settings") { header(HttpHeaders.Cookie, cookie) }.json()
            assertTrue(before.getValue("internet_access").jsonPrimitive.boolean)
            val answer = client.patch("/admin/api/settings") {
                page(cookie)
                jsonBody("""{"internet_access":false}""")
            }.json()
            assertFalse(answer.getValue("restarting").jsonPrimitive.boolean)
            assertFalse(backend.settings.internetAccess)
            assertFalse(client.get("/admin/api/settings") { header(HttpHeaders.Cookie, cookie) }.json().getValue("internet_access").jsonPrimitive.boolean)
            assertEquals(listOf("updateSettings"), events, "no restart")
        }
    }

    @Test
    fun `admin settings patch context_tokens and refuse other sizes`() {
        val events = CopyOnWriteArrayList<String>()
        val fixture = AdminFixture()
        val backend = FakeAdminBackend(fixture.backend.hash, events)
        testApplication {
            application { pocketNodeModule(fixture.deps(AdminDeps(fixture.state, backend))) }
            val cookie = signIn()
            val before = client.get("/admin/api/settings") { header(HttpHeaders.Cookie, cookie) }.json()
            assertEquals(16384L, before.getValue("context_tokens").jsonPrimitive.long)
            val answer = client.patch("/admin/api/settings") {
                page(cookie)
                jsonBody("""{"context_tokens":65536}""")
            }.json()
            assertFalse(answer.getValue("restarting").jsonPrimitive.boolean)
            assertEquals(65536, backend.settings.contextTokens)
            client.patch("/admin/api/settings") {
                page(cookie)
                jsonBody("""{"context_tokens":16384}""")
            }
            assertEquals(16384, backend.settings.contextTokens)
            val message = client.patch("/admin/api/settings") {
                page(cookie)
                jsonBody("""{"context_tokens":12000,"autostart":true}""")
            }.assertError(400, "invalid_request_error", "invalid_settings")
            assertTrue("12000" in message, message)
            assertEquals(16384, backend.settings.contextTokens)
            assertFalse(backend.settings.autostart)
            assertEquals(listOf("updateSettings", "updateSettings"), events, "the invalid patch never reaches the backend")
        }
    }

    @Test
    fun `admin models report vision`() = AdminFixture().run {
        val cookie = signIn()
        val model = client.get("/admin/api/models") { header(HttpHeaders.Cookie, cookie) }.array().single().jsonObject
        assertTrue(model.getValue("vision").jsonPrimitive.boolean)
    }

    @Test
    fun `a port change to a busy port is 409 port_in_use and changes nothing`() {
        val events = CopyOnWriteArrayList<String>()
        val fixture = AdminFixture()
        val backend = FakeAdminBackend(fixture.backend.hash, events).apply { busyPorts = setOf(9091) }
        testApplication {
            application { pocketNodeModule(fixture.deps(AdminDeps(fixture.state, backend))) }
            val cookie = signIn()
            val message = client.patch("/admin/api/settings") {
                page(cookie)
                jsonBody("""{"port":9091,"autostart":true}""")
            }.assertError(409, "invalid_request_error", "port_in_use")
            assertTrue("9091" in message, message)
            assertEquals(8080, backend.settings.port)
            assertFalse(backend.settings.autostart)
            assertEquals(listOf("updateSettings"), events, "no restart")
        }
    }

    @Test
    fun `a key change while the stored keys are unreadable is keys_unreadable`() {
        val api = ApiFixture()
        val unreadable = ApiKeyStore(
            object : ApiKeyPersistence {
                override suspend fun load(): List<ApiKey> = throw IllegalArgumentException("corrupt")
                override suspend fun save(keys: List<ApiKey>) = error("must not be called")
            },
        ).also { runCatching { kotlinx.coroutines.runBlocking { it.init() } } }
        val state = AdminState(unreadable, api.requests)
        val backend = FakeAdminBackend(PasswordHasher.hash(PASSWORD, 1_000))
        testApplication {
            application {
                pocketNodeModule(ApiDeps(api.engine, api.catalog, keys = unreadable, requests = api.requests, admin = AdminDeps(state, backend)))
            }
            val cookie = signIn()
            client.post("/admin/api/keys") {
                page(cookie)
                jsonBody("""{"name":"Laptop"}""")
            }.assertError(500, "server_error", "keys_unreadable")
        }
    }

    @Test
    fun `restart answers first, then restarts`() {
        val events = CopyOnWriteArrayList<String>()
        val fixture = AdminFixture()
        val backend = FakeAdminBackend(fixture.backend.hash, events)
        testApplication {
            application {
                install(
                    createApplicationPlugin("ResponseMarker") {
                        on(ResponseSent) { call -> if (call.request.path() == "/admin/api/restart") events += "response sent" }
                    },
                )
                pocketNodeModule(fixture.deps(AdminDeps(fixture.state, backend)))
            }
            val cookie = signIn()
            val body = client.post("/admin/api/restart") { page(cookie) }.json()
            assertTrue(body.getValue("restarting").jsonPrimitive.boolean)
            assertEquals(8080L, body.getValue("port").jsonPrimitive.long)
            assertEquals(listOf("response sent", "restart"), events)
        }
    }

    @Test
    fun `sessions survive a server restart with the same admin state`() {
        val fixture = AdminFixture()
        var cookie = ""
        testApplication {
            application { pocketNodeModule(fixture.deps()) }
            cookie = signIn()
        }
        // A new server with new ApiDeps and AdminDeps, as after a restart; only the AdminState is shared.
        testApplication {
            application { pocketNodeModule(fixture.deps(AdminDeps(fixture.state, FakeAdminBackend(fixture.backend.hash)))) }
            assertEquals(200, client.get("/admin/api/status") { header(HttpHeaders.Cookie, cookie) }.status.value)
        }
        // A different AdminState (an app restart) knows nothing of the session.
        val fresh = AdminFixture()
        fresh.run {
            client.get("/admin/api/status") { header(HttpHeaders.Cookie, cookie) }
                .assertError(401, "authentication_error", "not_signed_in")
        }
    }

    @Test
    fun `web chat streams like v1 and is recorded as WEB_CHAT`() {
        val fixture = AdminFixture()
        fixture.run {
            val cookie = signIn()
            val body = """{"model":"m1","stream":true,"messages":[{"role":"user","content":"Hi"}]}"""
            val web = client.post("/admin/api/chat/completions") {
                page(cookie)
                jsonBody(body)
            }
            val v1 = client.post("/v1/chat/completions") { chat(body, TEST_KEY) }
            assertEquals(200, web.status.value)
            assertEquals(v1.headers[HttpHeaders.ContentType], web.headers[HttpHeaders.ContentType])
            val webText = web.bodyAsText()
            assertTrue(webText.endsWith("data: [DONE]\n\n"), webText)
            assertEquals(deltas(v1.bodyAsText()), deltas(webText))
            val (v1Record, webRecord) = fixture.api.requests.recent()
            assertEquals(CallerKind.WEB_CHAT, webRecord.caller)
            assertNull(webRecord.keyName)
            assertEquals("ok", webRecord.outcome)
            assertEquals(CallerKind.KEY, v1Record.caller)
            // Web chat does not count as use of any key.
            assertEquals(1L, fixture.api.keys.list().single().requests)
        }
    }

    @Test
    fun `web chat accepts image parts beyond 4 MiB and hands the images to the engine`() {
        val seen = CopyOnWriteArrayList<GenerationRequest>()
        // As base64 about 6.7 MB: more than the 4 MiB other routes accept.
        val image = pngBytes(5_000_000)
        val fixture = AdminFixture(api = ApiFixture(wrapBackend = capturing(seen)))
        fixture.run {
            val cookie = signIn()
            val web = client.post("/admin/api/chat/completions") {
                page(cookie)
                jsonBody(
                    """{"model":"m1","messages":[{"role":"user","content":[{"type":"text","text":"What?"},""" +
                        """{"type":"image_url","image_url":{"url":"${dataUrl(image)}"}}]}]}""",
                )
            }
            assertEquals(200, web.status.value)
            assertEquals(listOf(sha256(image)), seen.single().messages.single().images.map { it.sha256 })
        }
    }

    @Test
    fun `a non-chat admin route still rejects a body over 4 MiB`() = AdminFixture().run {
        val big = """{"password":"${"x".repeat(4 * 1024 * 1024)}"}"""
        val message = client.post("/admin/api/login") {
            page()
            jsonBody(big)
        }.assertError(413, "invalid_request_error", "request_too_large")
        assertTrue("4 MiB" in message, message)
    }

    private fun deltas(sse: String): String = sse.trimEnd().split("\n\n").map { it.removePrefix("data: ") }
        .filter { it != "[DONE]" }
        .mapNotNull {
            ApiJson.parseToJsonElement(it).jsonObject["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.content
        }.joinToString("")

    @Test
    fun `web chat needs the page header`() = AdminFixture().run {
        val cookie = signIn()
        client.post("/admin/api/chat/completions") {
            header(HttpHeaders.Cookie, cookie)
            jsonBody("""{"messages":[{"role":"user","content":"Hi"}]}""")
        }.assertError(403, "permission_error", "csrf_check_failed")
    }

    @Test
    fun `read endpoints answer in snake_case`() = AdminFixture().run {
        val cookie = signIn()
        suspend fun get(path: String) = client.get(path) { header(HttpHeaders.Cookie, cookie) }
        val status = get("/admin/api/status").json()
        for (name in listOf("tokens_per_second", "running_requests", "requests_today", "active_keys", "context_tokens")) {
            assertTrue(name in status.keys, "$name missing in $status")
        }
        assertFalse("load_progress" in status.keys, "null fields are left out")
        assertEquals(4096L, status.getValue("context_tokens").jsonPrimitive.long)
        assertFalse(status.getValue("context_fixed").jsonPrimitive.boolean)
        assertEquals("size_bytes", get("/admin/api/models").array().single().jsonObject.keys.first { "_" in it })
        val settings = get("/admin/api/settings").json()
        assertEquals(
            setOf("port", "auth_disabled", "accelerator", "auto_switch", "cors_enabled", "autostart", "idle_unload_minutes", "conversation_reuse", "internet_access", "context_tokens"),
            settings.keys,
        )
        assertEquals(setOf("running"), get("/admin/api/optimize").json().keys)
        val log = get("/admin/api/log").array()
        assertEquals(listOf(1L, 2L, 3L), log.map { it.jsonObject.getValue("seq").jsonPrimitive.long })
        assertTrue("time_millis" in log.first().jsonObject.keys)
        assertEquals(listOf(3L), get("/admin/api/log?after=2").array().map { it.jsonObject.getValue("seq").jsonPrimitive.long })
        get("/admin/api/log?after=x").assertError(400, "invalid_request_error", "invalid_after")
    }

    @Test
    fun `requests list and single request use the request log`() {
        val fixture = AdminFixture()
        fixture.run {
            val cookie = signIn()
            val id = client.post("/v1/chat/completions") { chat() }.json().getValue("id").jsonPrimitive.content
            val list = client.get("/admin/api/requests") { header(HttpHeaders.Cookie, cookie) }.array()
            val first = list.single().jsonObject
            assertEquals(id, first.getValue("id").jsonPrimitive.content)
            assertEquals("key", first.getValue("caller").jsonPrimitive.content)
            assertTrue("time_millis" in first.keys && "duration_ms" in first.keys, first.toString())
            val single = client.get("/admin/api/requests/$id") { header(HttpHeaders.Cookie, cookie) }.json()
            assertEquals(first, single)
            client.get("/admin/api/requests/nope") { header(HttpHeaders.Cookie, cookie) }
                .assertError(404, "invalid_request_error", "request_not_found")
        }
    }

    @Test
    fun `model, unload and optimization actions reach the backend`() {
        val fixture = AdminFixture()
        fixture.run {
            val cookie = signIn()
            assertEquals(204, client.post("/admin/api/models/m2/load") { page(cookie) }.status.value)
            assertEquals(204, client.post("/admin/api/unload") { page(cookie) }.status.value)
            val started = client.post("/admin/api/optimize") {
                page(cookie)
                jsonBody("""{"model_id":"m1"}""")
            }
            assertEquals(202, started.status.value)
            assertEquals(202, client.post("/admin/api/optimize") { page(cookie) }.status.value)
            assertEquals(204, client.post("/admin/api/optimize/cancel") { page(cookie) }.status.value)
            fixture.backend.optimizationStarts = false
            client.post("/admin/api/optimize") { page(cookie) }
                .assertError(409, "invalid_request_error", "optimization_not_started")
            assertEquals(
                listOf("load:m2", "unload", "optimize:m1", "optimize:selected", "cancelOptimization", "optimize:selected"),
                fixture.backend.events,
            )
        }
    }

    @Test
    fun `load takes force from the body, an empty body is a normal load`() {
        val fixture = AdminFixture()
        fixture.run {
            val cookie = signIn()
            assertEquals(204, client.post("/admin/api/models/x/load") { page(cookie); jsonBody("""{"force":true}""") }.status.value)
            assertEquals(204, client.post("/admin/api/models/x/load") { page(cookie); jsonBody("""{"force":false}""") }.status.value)
            assertEquals(204, client.post("/admin/api/models/x/load") { page(cookie) }.status.value)
            assertEquals(listOf("load:x:force", "load:x", "load:x"), fixture.backend.events)
        }
    }

    @Test
    fun `load anyway skips the memory check, chat requests never do`() {
        // No free memory at all: every model is refused by the check.
        val fixture = AdminFixture(api = ApiFixture(availableMemoryBytes = { 0L }))
        val engine = fixture.api.engine
        val backend = object : AdminBackend by fixture.backend {
            override suspend fun load(modelId: String, force: Boolean) {
                engine.load(modelId, skipMemoryCheck = force)
            }
        }
        testApplication {
            application { pocketNodeModule(fixture.deps(AdminDeps(fixture.state, backend))) }
            val cookie = signIn()
            client.post("/v1/chat/completions") { chat() }.assertError(503, "server_error", "insufficient_memory")
            val refused = client.post("/admin/api/models/m1/load") { page(cookie) }
            refused.assertError(503, "server_error", "insufficient_memory")
            // The page shows both numbers in its own language, so they come as fields, not only inside the message.
            val error = refused.json().getValue("error").jsonObject
            assertEquals("m1", error.getValue("model").jsonPrimitive.content)
            assertEquals(512L, error.getValue("required_mb").jsonPrimitive.long)
            assertEquals(0L, error.getValue("available_mb").jsonPrimitive.long)
            assertEquals(null, engine.state.value.loaded)
            assertEquals(204, client.post("/admin/api/models/m1/load") { page(cookie); jsonBody("""{"force":true}""") }.status.value)
            assertEquals("m1", engine.state.value.loaded?.id)
            assertEquals(listOf("m1"), fixture.api.backend.loadCalls)
        }
    }

    @Test
    fun `engine errors from the backend keep the api error shape`() {
        val fixture = AdminFixture()
        val backend = object : AdminBackend by fixture.backend {
            override suspend fun load(modelId: String, force: Boolean) = throw com.pocketnode.server.engine.EngineException.ModelNotFound(modelId)
        }
        testApplication {
            application { pocketNodeModule(fixture.deps(AdminDeps(fixture.state, backend))) }
            val cookie = signIn()
            client.post("/admin/api/models/zz/load") { page(cookie) }.assertError(404, "invalid_request_error", "model_not_found")
        }
    }

    @Test
    fun `root redirects to admin and admin serves index html`() = AdminFixture().run {
        val noRedirects = createClient { followRedirects = false }
        val root = noRedirects.get("/")
        assertEquals(302, root.status.value)
        assertEquals("/admin/", root.headers[HttpHeaders.Location])
        // Without the slash, relative asset URLs of the page would resolve against "/".
        val bare = noRedirects.get("/admin")
        assertEquals(302, bare.status.value)
        assertEquals("/admin/", bare.headers[HttpHeaders.Location])
        for (path in listOf("/admin/", "/admin/index.html")) {
            val page = client.get(path)
            assertEquals(200, page.status.value, path)
            assertTrue(page.headers[HttpHeaders.ContentType]!!.startsWith("text/html"), path)
            assertEquals("no-cache", page.headers[HttpHeaders.CacheControl], path)
            val html = page.bodyAsText()
            assertTrue("PocketNode admin" in html, html)
            assertFalse(Regex("""(src|href)\s*=\s*["']?(https?:)?//""").containsMatchIn(html), "no remote URL")
        }
        client.get("/admin/missing.js").assertError(404, "invalid_request_error", "not_found")
    }

    @Test
    fun `without admin deps there is no web admin`() = ApiFixture().run {
        client.get("/admin/").assertError(404, "invalid_request_error", "not_found")
        client.get("/admin/api/state").assertError(404, "invalid_request_error", "not_found")
        client.get("/").assertError(404, "invalid_request_error", "not_found")
    }

    @Test
    fun `admin state must share the keys and request log of the api`() {
        val fixture = AdminFixture()
        val other = AdminState(ApiKeyStore(InMemoryKeyPersistence()))
        val failure = runCatching {
            testApplication {
                application { pocketNodeModule(fixture.deps(AdminDeps(other, fixture.backend))) }
                startApplication()
            }
        }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue("AdminState" in failure.message.orEmpty(), failure.toString())
    }

    @Test
    fun `stream through the admin needs a session even with v1 auth off`() {
        val fixture = AdminFixture(api = ApiFixture(FakeBackend(), authDisabled = true))
        fixture.run {
            client.post("/admin/api/chat/completions") {
                page()
                jsonBody("""{"messages":[{"role":"user","content":"Hi"}]}""")
            }.assertError(401, "authentication_error", "not_signed_in")
            assertTrue(fixture.api.requests.recent().isEmpty())
        }
    }
}
