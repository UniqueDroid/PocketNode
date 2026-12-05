package com.pocketnode.server.api

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.install
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CorsTest {
    private val origin = "http://webui.local"

    private class Probe(val method: HttpMethod, val path: String, val setup: HttpRequestBuilder.() -> Unit = {}) {
        override fun toString() = "$method $path"
    }

    private fun preflight(path: String, method: String, headers: String?, from: String = "http://webui.local") =
        Probe(HttpMethod.Options, path) {
            header(HttpHeaders.Origin, from)
            header(HttpHeaders.AccessControlRequestMethod, method)
            if (headers != null) header(HttpHeaders.AccessControlRequestHeaders, headers)
        }

    /** Requests to the public API whose answers must not change compared with Ktor's own application-wide CORS. */
    private val probes = listOf(
        Probe(HttpMethod.Get, "/health"),
        Probe(HttpMethod.Get, "/health") { header(HttpHeaders.Origin, origin) },
        Probe(HttpMethod.Get, "/v1/models") { header(HttpHeaders.Origin, origin) },
        Probe(HttpMethod.Get, "/v1/models") { header(HttpHeaders.Origin, origin); auth() },
        Probe(HttpMethod.Get, "/v1/models") { header(HttpHeaders.Origin, origin); auth("wrong") },
        Probe(HttpMethod.Get, "/v1/unknown") { header(HttpHeaders.Origin, origin) },
        Probe(HttpMethod.Get, "/v1") { header(HttpHeaders.Origin, origin) },
        Probe(HttpMethod.Get, "/v1/chat/completions") { header(HttpHeaders.Origin, origin); auth() },
        Probe(HttpMethod.Post, "/v1/chat/completions") {
            header(HttpHeaders.Origin, origin)
            auth()
            header(HttpHeaders.ContentType, "application/json")
            setBody("{not json")
        },
        Probe(HttpMethod.Post, "/v1/chat/completions") {
            header(HttpHeaders.Origin, origin)
            auth()
            header(HttpHeaders.ContentType, "text/plain")
            setBody("{}")
        },
        Probe(HttpMethod.Delete, "/v1/models") { header(HttpHeaders.Origin, origin); auth() },
        Probe(HttpMethod.Put, "/v1/models") { header(HttpHeaders.Origin, origin) },
        Probe(HttpMethod.Get, "/v1/models") { header(HttpHeaders.Origin, "not a url"); auth() },
        Probe(HttpMethod.Get, "/v1/models") { header(HttpHeaders.Origin, "null"); auth() },
        Probe(HttpMethod.Get, "/v1/models") { header(HttpHeaders.Origin, "http://localhost"); auth() },
        Probe(HttpMethod.Get, "/v1/models") { header(HttpHeaders.Origin, "http://localhost:80"); auth() },
        Probe(HttpMethod.Get, "/v1/models") { header(HttpHeaders.Origin, "https://webui.local:8443"); auth() },
        *listOf(
            "http://[::1]:8080", "http://[::1", "http://webui.local/", "http://webui.local:80a", "http://a?b", "1http://x",
            "ht%tp://x", "http://localhost/", "http://localhost:80/", "https://localhost", "", "http://localhost:8080",
        ).map { from -> Probe(HttpMethod.Get, "/v1/models") { header(HttpHeaders.Origin, from); auth() } }.toTypedArray(),
        Probe(HttpMethod.Get, "/v1/models") {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.Origin, "http://other.local")
            auth()
        },
        Probe(HttpMethod.Options, "/v1/models"),
        Probe(HttpMethod.Options, "/v1/chat/completions") { header(HttpHeaders.Origin, origin) },
        preflight("/v1/chat/completions", "POST", "authorization,content-type"),
        preflight("/v1/chat/completions", "POST", "Authorization, Content-Type"),
        preflight("/v1/chat/completions", "POST", null),
        preflight("/v1/chat/completions", "POST", "accept, accept-language, content-language"),
        preflight("/v1/chat/completions", "POST", "authorization, x-custom"),
        preflight("/v1/chat/completions", "PUT", "authorization"),
        preflight("/v1/chat/completions", "OPTIONS", null),
        preflight("/v1/chat/completions", "get", null),
        preflight("/v1/models", "GET", "authorization"),
        preflight("/v1/unknown", "POST", "authorization"),
        preflight("/health", "GET", null),
        preflight("/v1/models", "GET", "authorization", from = "http://localhost"),
        preflight("/v1/models", "GET", "authorization", from = "not a url"),
    )

    private fun answers(reference: Boolean): List<String> {
        val result = mutableListOf<String>()
        testApplication {
            application {
                if (reference) {
                    // The configuration the module used application-wide before the web admin.
                    install(CORS) {
                        anyHost()
                        allowHeader(HttpHeaders.Authorization)
                        allowHeader(HttpHeaders.ContentType)
                        allowNonSimpleContentTypes = true
                        allowMethod(HttpMethod.Options)
                    }
                }
                pocketNodeModule(ApiFixture(cors = !reference).deps)
            }
            for (probe in probes) {
                val response = client.request(probe.path) {
                    method = probe.method
                    probe.setup(this)
                }
                val headers = response.headers.entries().filter { it.key != HttpHeaders.Date }
                    .map { "${it.key.lowercase()}=${it.value}" }.sorted()
                result += "$probe -> ${response.status.value} $headers ${response.bodyAsText()}"
            }
        }
        return result
    }

    @Test
    fun `public API CORS answers exactly like Ktor's CORS plugin did application-wide`() {
        val expected = answers(reference = true)
        val actual = answers(reference = false)
        for (i in probes.indices) assertEquals(expected[i], actual[i], probes[i].toString())
    }

    @Test
    fun `with CORS on, v1 error responses carry the CORS header`() = ApiFixture(cors = true).run {
        val noKey = client.request("/v1/models") { header(HttpHeaders.Origin, origin) }
        noKey.assertError(401, "authentication_error", "invalid_api_key")
        assertEquals("*", noKey.headers[HttpHeaders.AccessControlAllowOrigin])
        val unknown = client.request("/v1/unknown") { header(HttpHeaders.Origin, origin) }
        unknown.assertError(404, "invalid_request_error", "not_found")
        assertEquals("*", unknown.headers[HttpHeaders.AccessControlAllowOrigin])
        val wrongMethod = client.request("/v1/chat/completions") {
            header(HttpHeaders.Origin, origin)
            auth()
        }
        wrongMethod.assertError(405, "invalid_request_error", "method_not_allowed")
        assertEquals("*", wrongMethod.headers[HttpHeaders.AccessControlAllowOrigin])
    }

    @Test
    fun `OPTIONS without Origin is 405 as before`() = ApiFixture(cors = true).run {
        val response = client.request("/v1/models") { method = HttpMethod.Options }
        response.assertError(405, "invalid_request_error", "method_not_allowed")
        assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
    }

    @Test
    fun `other paths get no CORS headers`() = ApiFixture(cors = true).run {
        for (path in listOf("/", "/unknown", "/v1x", "/healthz", "/admin/api/state")) {
            val response = client.request(path) { header(HttpHeaders.Origin, origin) }
            assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin], path)
        }
    }
}
