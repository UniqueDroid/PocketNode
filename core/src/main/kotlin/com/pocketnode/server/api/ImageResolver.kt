package com.pocketnode.server.api

import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.ImageInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** An image as the client sent it, before [ImageResolver] has checked, decoded or downloaded it. */
sealed interface ImageSource {
    /** A `data:` URL, already base64-decoded. [declaredMime] is what the client claimed; the bytes decide. */
    data class Inline(val bytes: ByteArray, val declaredMime: String?) : ImageSource {
        override fun equals(other: Any?): Boolean =
            other is Inline && declaredMime == other.declaredMime && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = 31 * bytes.contentHashCode() + (declaredMime?.hashCode() ?: 0)

        override fun toString(): String = "Inline(${bytes.size} bytes, declaredMime=$declaredMime)"
    }

    /** An `http`/`https` link the server downloads. */
    data class Link(val url: String) : ImageSource
}

/** Downloads an image. Throws [ApiError] (`image_download_failed`, `image_too_large`) or any other exception on failure. */
fun interface ImageFetcher {
    /**
     * Returns at most [maxBytes] bytes or fails; gives up after [timeoutMs] in total and after more than
     * [maxRedirects] redirects.
     */
    suspend fun fetch(url: String, maxBytes: Long, timeoutMs: Long, maxRedirects: Int): ByteArray
}

/**
 * Turns [ImageSource]s into [ImageInput]s before a request is queued: enforces the count and size limits,
 * downloads links (only while [internetAccess] is on) and recognises the format by its magic bytes.
 * Runs outside the engine lock, so a slow download never holds up other clients.
 */
class ImageResolver(
    private val fetcher: ImageFetcher,
    private val internetAccess: () -> Boolean,
    /** Limits how many requests download at the same time; shared by default across all requests. */
    private val downloadSlots: Semaphore = DOWNLOAD_SLOTS,
) {

    /**
     * Resolves all images of [sources] in order. Links are downloaded in parallel once the request has one of the
     * [MAX_CONCURRENT_DOWNLOADS] download slots; waiting for the slot counts toward the request's [TIMEOUT_MS].
     */
    suspend fun resolve(sources: List<ImageSource>): List<ImageInput> {
        if (sources.size > MAX_IMAGES) {
            throw ApiError.badRequest(
                "too_many_images",
                "The request contains ${sources.size} images, at most $MAX_IMAGES are allowed " +
                    "(images in earlier messages count too)",
            )
        }
        if (sources.any { it is ImageSource.Link } && !internetAccess()) {
            throw ApiError.badRequest(
                "internet_disabled",
                "Internet access is turned off on this server, so image links are not downloaded; send the image as a data: URL",
            )
        }
        if (sources.none { it is ImageSource.Link }) return sources.map { resolveOne(it) }
        return withTimeoutOrNull(TIMEOUT_MS) {
            downloadSlots.withPermit { coroutineScope { sources.map { async { resolveOne(it) } }.awaitAll() } }
        } ?: throw imageDownloadFailed("the images did not arrive within ${TIMEOUT_MS / 1000} s")
    }

    /** The request with every message carrying its resolved images; a request without images comes back as it is. */
    suspend fun resolve(request: ParsedChatRequest): GenerationRequest {
        if (request.imageCount == 0) return request.generation
        val images = resolve(request.imageSources.flatten()).iterator()
        val messages = request.generation.messages.zip(request.imageSources) { message, sources ->
            if (sources.isEmpty()) message else message.copy(images = List(sources.size) { images.next() })
        }
        return request.generation.copy(messages = messages)
    }

    private suspend fun resolveOne(source: ImageSource): ImageInput {
        val bytes = when (source) {
            is ImageSource.Inline -> source.bytes
            is ImageSource.Link -> download(source.url)
        }
        if (bytes.size > MAX_IMAGE_BYTES) throw imageTooLarge()
        val mime = sniffImageMime(bytes) ?: throw ApiError.badRequest(
            "unsupported_image",
            "An image is not a JPEG, PNG, WebP or GIF file" + if (source is ImageSource.Link) ": ${source.url.shortened()}" else "",
        )
        return ImageInput.of(bytes, mime)
    }

    /** The fetcher keeps its own deadline; [resolve]'s deadline also covers a fetcher that ignores it. */
    private suspend fun download(url: String): ByteArray = try {
        fetcher.fetch(url, MAX_IMAGE_BYTES, TIMEOUT_MS, MAX_REDIRECTS)
    } catch (e: ApiError) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw imageDownloadFailed("the download of ${url.shortened()} failed")
    }

    companion object {
        const val MAX_IMAGES = 4
        const val MAX_IMAGE_BYTES = 10L * 1024 * 1024
        const val TIMEOUT_MS = 15_000L
        const val MAX_REDIRECTS = 3

        /** Requests that download images at the same time; more wait their turn (bounding memory and bandwidth). */
        const val MAX_CONCURRENT_DOWNLOADS = 2

        private val DOWNLOAD_SLOTS = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    }
}

private const val MAX_URL_IN_MESSAGE = 200

private fun String.shortened(): String = if (length <= MAX_URL_IN_MESSAGE) this else take(MAX_URL_IN_MESSAGE) + "…"

fun imageDownloadFailed(reason: String): ApiError =
    ApiError.badRequest("image_download_failed", "The image could not be downloaded: $reason")

private fun imageTooLarge(): ApiError =
    ApiError.badRequest("image_too_large", "An image is larger than ${ImageResolver.MAX_IMAGE_BYTES / (1024 * 1024)} MB")

private fun unsupportedImageUrl(message: String): Nothing = throw ApiError.badRequest("unsupported_image", message)

/**
 * Reads an `image_url` value: `data:<mime>;base64,<data>` becomes [ImageSource.Inline], an `http`/`https` URL
 * becomes [ImageSource.Link]. Anything else is a 400 `unsupported_image`.
 */
fun parseImageUrl(url: String): ImageSource {
    val trimmed = url.trim()
    if (trimmed.startsWith("data:", ignoreCase = true)) {
        val comma = trimmed.indexOf(',')
        if (comma < 0) unsupportedImageUrl("The data URL of an image has no data")
        val header = trimmed.substring("data:".length, comma).split(';')
        if (!header.last().trim().equals("base64", ignoreCase = true)) {
            unsupportedImageUrl("Only base64 data URLs are supported for images")
        }
        val mime = header.first().trim().lowercase().takeIf { header.size > 1 && it.isNotEmpty() }
        return ImageSource.Inline(decodeBase64Image(trimmed, comma + 1), mime)
    }
    val uri = try {
        URI(trimmed)
    } catch (e: URISyntaxException) {
        null
    }
    val scheme = uri?.scheme?.lowercase()
    if ((scheme != "http" && scheme != "https") || uri.host.isNullOrEmpty()) {
        unsupportedImageUrl("An image URL must be an http(s) link or a base64 data URL")
    }
    return ImageSource.Link(trimmed)
}

private fun Char.isBase64Space(): Boolean = this == ' ' || this == '\t' || this == '\r' || this == '\n'

/**
 * Decodes `text[start..]` as base64. The decoded size is worked out from the length first, so an image over
 * [ImageResolver.MAX_IMAGE_BYTES] is refused before anything is allocated for it. Whitespace (wrapped lines) is
 * skipped while the characters are copied once into the decoder's input.
 */
private fun decodeBase64Image(text: String, start: Int): ByteArray {
    var length = 0L
    for (i in start until text.length) if (!text[i].isBase64Space()) length++
    var padding = 0
    var end = text.length - 1
    while (end >= start && padding < 2 && (text[end] == '=' || text[end].isBase64Space())) {
        if (text[end] == '=') padding++
        end--
    }
    if (length * 3 / 4 - padding > ImageResolver.MAX_IMAGE_BYTES) throw imageTooLarge()
    val encoded = ByteArray(length.toInt())
    var next = 0
    for (i in start until text.length) {
        val c = text[i]
        if (c.isBase64Space()) continue
        // Anything outside ASCII is not base64; the decoder rejects the rest of the wrong characters.
        if (c.code > 0x7F) unsupportedImageUrl("The data URL of an image is not valid base64")
        encoded[next++] = c.code.toByte()
    }
    return try {
        Base64.getDecoder().decode(encoded)
    } catch (e: IllegalArgumentException) {
        unsupportedImageUrl("The data URL of an image is not valid base64")
    }
}

/** The image format by its magic bytes: `image/jpeg`, `image/png`, `image/webp`, `image/gif`, or null. */
fun sniffImageMime(bytes: ByteArray): String? {
    fun startsWith(vararg prefix: Int, at: Int = 0): Boolean =
        bytes.size >= at + prefix.size && prefix.indices.all { bytes[at + it] == prefix[it].toByte() }
    fun ascii(text: String, at: Int = 0): Boolean = startsWith(*text.map { it.code }.toIntArray(), at = at)
    return when {
        startsWith(0xFF, 0xD8, 0xFF) -> "image/jpeg"
        startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "image/png"
        ascii("RIFF") && ascii("WEBP", at = 8) -> "image/webp"
        ascii("GIF87a") || ascii("GIF89a") -> "image/gif"
        else -> null
    }
}

private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

/** Runs the blocking downloads; not tied to any caller, so a caller can stop waiting without waiting for a thread. */
private val BLOCKING_DOWNLOADS = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private const val READ_BUFFER_BYTES = 64 * 1024

/**
 * Downloads with [HttpURLConnection] (JVM and Android, no extra dependency) on [Dispatchers.IO].
 * Redirects are followed by hand, only to `http`/`https`; the body is read only up to the limit, with or without
 * `Content-Length`. The blocking work runs as a job of its own, not as a child of the caller: at the deadline (or
 * when the caller is cancelled) [fetch] returns at once, and the connection is closed in the background. A stalled
 * DNS lookup, connect or read therefore never holds the request past `timeoutMs`.
 */
class HttpImageFetcher(private val userAgent: String = "PocketNode") : ImageFetcher {
    override suspend fun fetch(url: String, maxBytes: Long, timeoutMs: Long, maxRedirects: Int): ByteArray {
        val download = Download(System.nanoTime() + timeoutMs * 1_000_000, timeoutMs)
        val result = BLOCKING_DOWNLOADS.async { download.run(url, maxBytes, maxRedirects) }
        try {
            return withTimeoutOrNull(timeoutMs) { result.await() } ?: throw download.timeout()
        } finally {
            if (!result.isCompleted) download.abort()
        }
    }

    /** One blocking download. [abort] ends it from outside: no new connection, the open one is closed. */
    private inner class Download(private val deadline: Long, private val timeoutMs: Long) {
        private val connection = AtomicReference<HttpURLConnection?>()
        private val aborted = AtomicBoolean(false)

        fun timeout() = imageDownloadFailed("it did not finish within ${timeoutMs / 1000.0} s (timeout)")

        /**
         * Closing may block until a stuck read gives up, so it happens off the caller's path. Whatever it throws is
         * dropped: an exception escaping a launched job would reach the uncaught-exception handler (fatal on Android).
         */
        fun abort() {
            aborted.set(true)
            BLOCKING_DOWNLOADS.launch { runCatching { connection.get()?.disconnect() } }
        }

        private fun checkDeadline() {
            if (aborted.get() || System.nanoTime() >= deadline) throw timeout()
        }

        fun run(url: String, maxBytes: Long, maxRedirects: Int): ByteArray = try {
            download(url, maxBytes, maxRedirects)
        } catch (e: IOException) {
            throw if (aborted.get() || e is SocketTimeoutException) timeout() else imageDownloadFailed("the connection failed or broke off")
        }

        private fun download(url: String, maxBytes: Long, maxRedirects: Int): ByteArray {
            var target = httpUri(url)
            repeat(maxRedirects + 1) {
                checkDeadline()
                val opened = target.toURL().openConnection() as HttpURLConnection
                connection.set(opened)
                try {
                    // An abort between the check above and set() would have missed this connection.
                    checkDeadline()
                    val remaining = ((deadline - System.nanoTime()) / 1_000_000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
                    opened.instanceFollowRedirects = false
                    opened.useCaches = false
                    opened.connectTimeout = remaining
                    opened.readTimeout = remaining
                    opened.setRequestProperty("User-Agent", userAgent)
                    opened.setRequestProperty("Accept", "image/*")
                    val status = opened.responseCode
                    if (status in REDIRECT_CODES) {
                        val location = opened.getHeaderField("Location") ?: throw imageDownloadFailed("a redirect without a target")
                        target = try {
                            httpUri(target.resolve(location).toString())
                        } catch (e: IllegalArgumentException) {
                            throw imageDownloadFailed("a redirect to an invalid address")
                        }
                        return@repeat
                    }
                    if (status !in 200..299) throw imageDownloadFailed("the server answered HTTP $status")
                    val declared = opened.contentLengthLong
                    if (declared > maxBytes) throw imageTooLarge()
                    return opened.inputStream.use { it.readLimited(maxBytes, declared) }
                } finally {
                    opened.disconnect()
                }
            }
            throw imageDownloadFailed("more than $maxRedirects redirects")
        }

        /**
         * Reads to the end, or throws `image_too_large` as soon as more than [maxBytes] arrived. With a known
         * [declaredLength] (at most [maxBytes] here) the bytes go straight into an array of that size.
         */
        private fun InputStream.readLimited(maxBytes: Long, declaredLength: Long): ByteArray =
            if (declaredLength > 0) readDeclared(declaredLength.toInt()) else readStreamed(maxBytes)

        private fun InputStream.readDeclared(length: Int): ByteArray {
            val bytes = ByteArray(length)
            var total = 0
            while (total < length) {
                checkDeadline()
                val n = read(bytes, total, minOf(READ_BUFFER_BYTES, length - total))
                if (n < 0) throw imageDownloadFailed("the server ended the image early (got $total of $length bytes)")
                total += n
            }
            if (read() >= 0) throw imageDownloadFailed("the server sent more than it announced")
            return bytes
        }

        private fun InputStream.readStreamed(maxBytes: Long): ByteArray {
            val out = ByteArrayOutputStream(READ_BUFFER_BYTES)
            val buffer = ByteArray(READ_BUFFER_BYTES)
            var total = 0L
            while (true) {
                checkDeadline()
                val n = read(buffer)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw imageTooLarge()
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }
    }

    /** Only `http` and `https` with a host; a redirect to anything else fails the download. */
    private fun httpUri(url: String): URI {
        val parsed = try {
            URI(url)
        } catch (e: URISyntaxException) {
            null
        }
        val scheme = parsed?.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || parsed.host.isNullOrEmpty()) {
            throw imageDownloadFailed("only http and https links can be downloaded")
        }
        return parsed
    }
}
