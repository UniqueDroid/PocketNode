package com.pocketnode.server.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [HttpImageFetcher] against a real local HTTP server. */
class HttpImageFetcherTest {
    private val image = pngBytes(5_000)
    private val userAgents = CopyOnWriteArrayList<String?>()
    private lateinit var server: EmbeddedServer<*, *>
    private var port = 0

    @BeforeTest
    fun start() {
        server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/image.png") {
                    userAgents += call.request.header(HttpHeaders.UserAgent)
                    call.respondBytes(image, ContentType.Image.PNG)
                }
                // /r/3 redirects three times before the image.
                get("/r/{n}") {
                    val n = call.parameters["n"]!!.toInt()
                    val target = if (n <= 1) "/image.png" else "/r/${n - 1}"
                    call.response.header(HttpHeaders.Location, target)
                    call.respond(HttpStatusCode.Found)
                }
                get("/to-ftp") {
                    call.response.header(HttpHeaders.Location, "ftp://127.0.0.1/a.png")
                    call.respond(HttpStatusCode.MovedPermanently)
                }
                get("/missing") { call.respondText("not here", status = HttpStatusCode.NotFound) }
                // One byte every 100 ms: never finishes in time.
                get("/slow") {
                    call.respondBytesWriter(ContentType.Image.PNG) {
                        repeat(1_000) {
                            writeFully(byteArrayOf(1))
                            flush()
                            delay(100)
                        }
                    }
                }
                // Streams without Content-Length far past any limit.
                get("/endless") {
                    call.respondBytesWriter(ContentType.Image.PNG) {
                        val chunk = pngBytes(1_024)
                        repeat(10_000) { writeFully(chunk) }
                    }
                }
                get("/declared-big") {
                    call.respondBytes(pngBytes(20_000), ContentType.Image.PNG)
                }
            }
        }.start(wait = false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
    }

    @AfterTest
    fun stop() {
        server.stop(0, 1_000)
    }

    private fun url(path: String) = "http://127.0.0.1:$port$path"

    private fun fetch(path: String, maxBytes: Long = 100_000, timeoutMs: Long = 5_000, maxRedirects: Int = 3): ByteArray =
        runBlocking { HttpImageFetcher().fetch(url(path), maxBytes, timeoutMs, maxRedirects) }

    private fun assertFails(code: String, block: () -> Unit): String {
        val error = runCatching(block).exceptionOrNull()
        assertTrue(error is ApiError, "expected ApiError $code, got $error")
        assertEquals(400, error.status)
        assertEquals(code, error.code)
        return error.message!!
    }

    @Test
    fun `downloads the image and sends User-Agent PocketNode`() {
        assertContentEquals(image, fetch("/image.png"))
        assertEquals(listOf<String?>("PocketNode"), userAgents.toList())
    }

    @Test
    fun `follows three redirects and fails on the fourth`() {
        assertContentEquals(image, fetch("/r/3"))
        val message = assertFails("image_download_failed") { fetch("/r/4") }
        assertTrue("redirect" in message, message)
        // The image itself was fetched only by the successful chain.
        assertEquals(1, userAgents.size)
    }

    @Test
    fun `redirect to another scheme is image_download_failed`() {
        assertFails("image_download_failed") { fetch("/to-ftp") }
    }

    @Test
    fun `non-2xx status is image_download_failed`() {
        val message = assertFails("image_download_failed") { fetch("/missing") }
        assertTrue("404" in message, message)
    }

    @Test
    fun `a slow body is cut off at the overall deadline`() {
        val start = System.nanoTime()
        val message = assertFails("image_download_failed") { fetch("/slow", timeoutMs = 700) }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(elapsedMs < 3_000, "took $elapsedMs ms")
        assertTrue("time" in message, message)
    }

    @Test
    fun `a streaming body without Content-Length past the limit is image_too_large`() {
        val start = System.nanoTime()
        assertFails("image_too_large") { fetch("/endless", maxBytes = 10_000) }
        assertTrue((System.nanoTime() - start) / 1_000_000 < 3_000)
        // Exactly at the limit is fine.
        assertEquals(20_000, fetch("/declared-big", maxBytes = 20_000).size)
    }

    @Test
    fun `a declared Content-Length over the limit is image_too_large`() {
        assertFails("image_too_large") { fetch("/declared-big", maxBytes = 19_999) }
    }

    @Test
    fun `unreachable host is image_download_failed`() {
        val closed = java.net.ServerSocket(0).use { it.localPort }
        val error = runCatching {
            runBlocking { HttpImageFetcher().fetch("http://127.0.0.1:$closed/a.png", 1_000, 2_000, 3) }
        }.exceptionOrNull()
        assertTrue(error is ApiError && error.code == "image_download_failed", "$error")
    }
}
