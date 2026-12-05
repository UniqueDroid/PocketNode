package com.pocketnode.server.api

import com.pocketnode.server.engine.ImageInput
import com.pocketnode.server.engine.Role
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Valid magic bytes followed by [size] filler bytes in total. */
internal fun pngBytes(size: Int = 64, fill: Byte = 1): ByteArray =
    ByteArray(size) { fill }.also { PNG_MAGIC.copyInto(it) }

internal fun jpegBytes(size: Int = 64): ByteArray = ByteArray(size) { 2 }.also { byteArrayOf(-1, -40, -1, -32).copyInto(it) }

internal fun dataUrl(bytes: ByteArray, mime: String = "image/png"): String =
    "data:$mime;base64," + Base64.getEncoder().encodeToString(bytes)

internal fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private val PNG_MAGIC = byteArrayOf(-119, 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)

@OptIn(ExperimentalCoroutinesApi::class)
class ImageResolverTest {
    private data class Fetch(val url: String, val maxBytes: Long, val timeoutMs: Long, val maxRedirects: Int)

    private val fetches = CopyOnWriteArrayList<Fetch>()

    private fun fetcher(answer: suspend (String) -> ByteArray) = ImageFetcher { url, maxBytes, timeoutMs, maxRedirects ->
        fetches += Fetch(url, maxBytes, timeoutMs, maxRedirects)
        answer(url)
    }

    private fun resolver(internet: Boolean = true, answer: suspend (String) -> ByteArray = { pngBytes() }) =
        ImageResolver(fetcher(answer), internetAccess = { internet })

    private suspend fun assertApiError(code: String, block: suspend () -> Unit): String {
        val error = try {
            block()
            null
        } catch (e: ApiError) {
            e
        }
        val thrown = requireNotNull(error) { "expected ApiError $code" }
        assertEquals(400, thrown.status)
        assertEquals("invalid_request_error", thrown.type)
        assertEquals(code, thrown.code)
        return thrown.message!!
    }

    @Test
    fun `data url png is decoded with mime and sha256`() = runTest {
        val bytes = pngBytes(300)
        val source = parseImageUrl(dataUrl(bytes, mime = "image/jpeg"))
        val image = resolver().resolve(listOf(source)).single()
        assertContentEquals(bytes, image.bytes)
        // The declared mime is not trusted: the bytes say PNG.
        assertEquals("image/png", image.mime)
        assertEquals(sha256(bytes), image.sha256)
        assertEquals(64, image.sha256.length)
        assertTrue(fetches.isEmpty())
    }

    @Test
    fun `data url with line breaks in the base64 is accepted`() = runTest {
        val bytes = pngBytes(200)
        val wrapped = Base64.getMimeEncoder().encodeToString(bytes)
        assertTrue('\n' in wrapped)
        val image = resolver().resolve(listOf(parseImageUrl("data:image/png;base64,$wrapped"))).single()
        assertContentEquals(bytes, image.bytes)
    }

    @Test
    fun `http link is fetched through the fetcher`() = runTest {
        val bytes = jpegBytes(100)
        val image = resolver { bytes }.resolve(listOf(parseImageUrl("https://example.org/cat.jpg"))).single()
        assertEquals("image/jpeg", image.mime)
        assertEquals(sha256(bytes), image.sha256)
        assertEquals(
            listOf(Fetch("https://example.org/cat.jpg", 10L * 1024 * 1024, 15_000, 3)),
            fetches.toList(),
        )
        assertEquals(4, ImageResolver.MAX_IMAGES)
        assertEquals(10L * 1024 * 1024, ImageResolver.MAX_IMAGE_BYTES)
        assertEquals(15_000L, ImageResolver.TIMEOUT_MS)
        assertEquals(3, ImageResolver.MAX_REDIRECTS)
    }

    @Test
    fun `link with internet off is internet_disabled`() = runTest {
        val resolver = resolver(internet = false)
        assertApiError("internet_disabled") {
            resolver.resolve(listOf(parseImageUrl(dataUrl(pngBytes())), parseImageUrl("http://192.168.1.5/a.png")))
        }
        assertTrue(fetches.isEmpty())
        // data: images still work.
        assertEquals(1, resolver.resolve(listOf(parseImageUrl(dataUrl(pngBytes())))).size)
    }

    @Test
    fun `four images are fine and five are too_many_images`() = runTest {
        val four = List(4) { parseImageUrl(dataUrl(pngBytes(fill = it.toByte()))) }
        assertEquals(4, resolver().resolve(four).size)
        val message = assertApiError("too_many_images") {
            resolver().resolve(four + parseImageUrl("http://example.org/5.png"))
        }
        assertTrue("5" in message && "4" in message, message)
        assertTrue(fetches.isEmpty())
    }

    @Test
    fun `five images over the whole request incl history are too_many_images`() = runTest {
        val image = """{"type":"image_url","image_url":{"url":"${dataUrl(pngBytes())}"}}"""
        val parsed = ApiJson.decodeFromString<ChatCompletionRequest>(
            """{"messages":[
                {"role":"user","content":[$image,$image,$image]},
                {"role":"assistant","content":"Three cats."},
                {"role":"user","content":[{"type":"text","text":"And these?"},$image,$image]}]}""",
        ).toParsedRequest()
        val message = assertApiError("too_many_images") { resolver().resolve(parsed) }
        assertTrue("5" in message && "4" in message, message)
    }

    @Test
    fun `resolved images go back onto their messages in order`() = runTest {
        val a = pngBytes(fill = 1)
        val b = jpegBytes()
        val c = pngBytes(fill = 3)
        val parsed = ApiJson.decodeFromString<ChatCompletionRequest>(
            """{"messages":[
                {"role":"system","content":"Be brief."},
                {"role":"user","content":[{"type":"image_url","image_url":{"url":"${dataUrl(a)}"}},
                                          {"type":"image_url","image_url":"http://example.org/b.jpg"}]},
                {"role":"assistant","content":"Two."},
                {"role":"user","content":[{"type":"text","text":"Now?"},{"type":"image_url","image_url":{"url":"${dataUrl(c)}"}}]}]}""",
        ).toParsedRequest()
        val messages = resolver { b }.resolve(parsed).messages
        assertEquals(listOf(Role.SYSTEM, Role.USER, Role.ASSISTANT, Role.USER), messages.map { it.role })
        assertEquals(listOf(emptyList(), listOf(sha256(a), sha256(b)), emptyList(), listOf(sha256(c))), messages.map { m -> m.images.map { it.sha256 } })
        assertEquals("Now?", messages[3].text)
    }

    @Test
    fun `a request without images is passed through unchanged`() = runTest {
        val parsed = ApiJson.decodeFromString<ChatCompletionRequest>(CHAT_BODY).toParsedRequest()
        assertEquals(parsed.generation, ImageResolver({ _, _, _, _ -> error("no fetch") }, { false }).resolve(parsed))
    }

    @Test
    fun `image of 10 MB plus one byte is image_too_large`() = runTest {
        val limit = ImageResolver.MAX_IMAGE_BYTES.toInt()
        // Exactly 10 MB is still fine.
        assertEquals(1, resolver().resolve(listOf(ImageSource.Inline(pngBytes(limit), "image/png"))).size)
        assertApiError("image_too_large") {
            resolver().resolve(listOf(ImageSource.Inline(pngBytes(limit + 1), "image/png")))
        }
        assertApiError("image_too_large") {
            resolver { pngBytes(limit + 1) }.resolve(listOf(ImageSource.Link("http://example.org/big.png")))
        }
    }

    @Test
    fun `a data url decoding to 10 MiB plus one byte is image_too_large before decoding`() = runTest {
        val limit = ImageResolver.MAX_IMAGE_BYTES.toInt()
        val encoded = Base64.getEncoder().encodeToString(ByteArray(limit + 1))
        assertTrue(encoded.endsWith("A="))
        // Not valid base64 at the end: decoding would answer unsupported_image, so this comes from the size estimate.
        val broken = encoded.dropLast(2) + "!="
        assertApiError("image_too_large") { parseImageUrl("data:image/png;base64,$broken") }
        // Exactly 10 MiB still parses, also when the base64 is wrapped (whitespace does not count).
        assertEquals(limit, (parseImageUrl(dataUrl(pngBytes(limit))) as ImageSource.Inline).bytes.size)
        val wrapped = Base64.getMimeEncoder().encodeToString(pngBytes(limit))
        assertEquals(limit, (parseImageUrl("data:image/png;base64,$wrapped") as ImageSource.Inline).bytes.size)
        assertApiError("image_too_large") {
            parseImageUrl("data:image/png;base64," + Base64.getMimeEncoder().encodeToString(ByteArray(limit + 1)))
        }
    }

    @Test
    fun `at most two requests download images at the same time and data images never wait`() = runTest {
        val active = AtomicInteger()
        val most = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val fetcher = ImageFetcher { _, _, _, _ ->
            most.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            try {
                release.await()
            } finally {
                active.decrementAndGet()
            }
            pngBytes()
        }
        val requests = List(3) { i -> async { ImageResolver(fetcher, { true }).resolve(listOf(ImageSource.Link("http://example.org/$i.png"))) } }
        runCurrent()
        assertEquals(2, active.get())
        // A request with only data: images has nothing to download and does not queue behind the links.
        assertEquals(1, ImageResolver(fetcher, { true }).resolve(listOf(parseImageUrl(dataUrl(pngBytes())))).size)
        release.complete(Unit)
        assertEquals(List(3) { 1 }, requests.awaitAll().map { it.size })
        assertEquals(2, most.get())
        assertEquals(ImageResolver.MAX_CONCURRENT_DOWNLOADS, 2)
    }

    @Test
    fun `a request waiting for a download slot fails at its own deadline`() = runTest {
        val resolver = resolver { awaitCancellation() }
        val failures = List(3) { i ->
            async {
                runCatching { resolver.resolve(listOf(ImageSource.Link("http://example.org/$i.png"))) }.exceptionOrNull() to currentTime
            }
        }.awaitAll()
        // All three were cut off at 15 s, the one that waited for a slot too: waiting counts toward its deadline.
        assertEquals(List(3) { "image_download_failed" }, failures.map { (it.first as ApiError).code })
        assertEquals(List(3) { ImageResolver.TIMEOUT_MS }, failures.map { it.second })
        assertEquals(2, fetches.size)
    }

    @Test
    fun `html bytes are unsupported_image`() = runTest {
        val html = "<!DOCTYPE html><html><body>Not found</body></html>".toByteArray()
        assertApiError("unsupported_image") { resolver { html }.resolve(listOf(ImageSource.Link("http://example.org/x.png"))) }
        assertApiError("unsupported_image") { resolver().resolve(listOf(parseImageUrl(dataUrl(html)))) }
        assertApiError("unsupported_image") { resolver().resolve(listOf(ImageSource.Inline(ByteArray(0), null))) }
    }

    @Test
    fun `webp and gif magic bytes are accepted`() = runTest {
        val webp = "RIFF\u0000\u0001\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)
        val gif87 = "GIF87a\u0001\u0000".toByteArray(Charsets.ISO_8859_1)
        val gif89 = "GIF89a\u0001\u0000".toByteArray(Charsets.ISO_8859_1)
        assertEquals("image/webp", sniffImageMime(webp))
        assertEquals("image/gif", sniffImageMime(gif87))
        assertEquals("image/gif", sniffImageMime(gif89))
        assertEquals("image/jpeg", sniffImageMime(jpegBytes()))
        assertEquals("image/png", sniffImageMime(pngBytes()))
        assertNull(sniffImageMime("RIFF\u0000\u0001\u0000\u0000WAVEfmt ".toByteArray(Charsets.ISO_8859_1)))
        assertNull(sniffImageMime("GIF".toByteArray()))
        assertNull(sniffImageMime(ByteArray(0)))
        val resolved = resolver().resolve(listOf(ImageSource.Inline(webp, null), ImageSource.Inline(gif89, "image/png")))
        assertEquals(listOf("image/webp", "image/gif"), resolved.map { it.mime })
    }

    @Test
    fun `fetch timeout or 4 redirects is image_download_failed`() = runTest {
        // A fetcher that never answers is cut off at the overall deadline (virtual time here).
        val hanging = assertApiError("image_download_failed") {
            resolver { awaitCancellation() }.resolve(listOf(ImageSource.Link("http://example.org/slow.png")))
        }
        assertTrue("15" in hanging, hanging)
        // A fetcher failure that is not already an API error (a broken connection, too many redirects) becomes one.
        val broken = assertApiError("image_download_failed") {
            resolver { throw IOException("Connection reset") }.resolve(listOf(ImageSource.Link("http://example.org/a.png")))
        }
        assertTrue("http://example.org/a.png" in broken, broken)
        assertApiError("image_download_failed") {
            resolver { throw imageDownloadFailed("more than 3 redirects") }.resolve(listOf(ImageSource.Link("http://example.org/r4")))
        }
    }

    @Test
    fun `image inputs are equal by sha256 and print without their bytes`() {
        val a = ImageInput.of(pngBytes(fill = 7), "image/png")
        val b = ImageInput.of(pngBytes(fill = 7), "image/png")
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertTrue(a != ImageInput.of(pngBytes(fill = 8), "image/png"))
        assertEquals("ImageInput(image/png, 64 bytes, sha256=${sha256(pngBytes(fill = 7))})", a.toString())
    }

    @Test
    fun `image sources with byte arrays compare by content`() {
        assertEquals(ImageSource.Inline(byteArrayOf(1, 2), "image/png"), ImageSource.Inline(byteArrayOf(1, 2), "image/png"))
        assertEquals(ImageSource.Inline(byteArrayOf(1, 2), null).hashCode(), ImageSource.Inline(byteArrayOf(1, 2), null).hashCode())
    }

    @Test
    fun `parseImageUrl rejects what it cannot use`() = runTest {
        assertApiError("unsupported_image") { parseImageUrl("data:image/png,rawtext") }
        assertApiError("unsupported_image") { parseImageUrl("data:image/png;base64,***") }
        assertApiError("unsupported_image") { parseImageUrl("data:image/png;base64") }
        assertApiError("unsupported_image") { parseImageUrl("ftp://example.org/a.png") }
        assertApiError("unsupported_image") { parseImageUrl("file:///etc/passwd") }
        assertApiError("unsupported_image") { parseImageUrl("example.org/a.png") }
        assertApiError("unsupported_image") { parseImageUrl("http://") }
        assertEquals(ImageSource.Link("HTTPS://example.org/a.png"), parseImageUrl("HTTPS://example.org/a.png"))
        assertEquals(ImageSource.Inline(byteArrayOf(1, 2, 3), null), parseImageUrl("data:;base64,AQID"))
        assertEquals(ImageSource.Inline(byteArrayOf(1, 2, 3), "image/png"), parseImageUrl("DATA:image/png;charset=x;BASE64,AQID"))
    }
}
