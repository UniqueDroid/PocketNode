package com.pocketnode.server.api

import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.ImageInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
class ImageResolver(private val fetcher: ImageFetcher, private val internetAccess: () -> Boolean) {

    /** Resolves all images of [sources] in order; links are downloaded in parallel. */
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
        return coroutineScope { sources.map { async { resolveOne(it) } }.awaitAll() }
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

    private suspend fun download(url: String): ByteArray {
        val bytes = try {
            // The fetcher keeps its own deadline; this one also covers a fetcher that ignores it.
            withTimeoutOrNull(TIMEOUT_MS) { fetcher.fetch(url, MAX_IMAGE_BYTES, TIMEOUT_MS, MAX_REDIRECTS) }
        } catch (e: ApiError) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw imageDownloadFailed("the download of ${url.shortened()} failed")
        }
        return bytes ?: throw imageDownloadFailed("${url.shortened()} did not arrive within ${TIMEOUT_MS / 1000} s")
    }

    companion object {
        const val MAX_IMAGES = 4
        const val MAX_IMAGE_BYTES = 10L * 1024 * 1024
        const val TIMEOUT_MS = 15_000L
        const val MAX_REDIRECTS = 3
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
        // Some clients wrap long base64 lines; anything else that is not base64 is rejected.
        val data = trimmed.substring(comma + 1).filterNot { it == '\r' || it == '\n' || it == ' ' || it == '\t' }
        val bytes = try {
            Base64.getDecoder().decode(data)
        } catch (e: IllegalArgumentException) {
            unsupportedImageUrl("The data URL of an image is not valid base64")
        }
        return ImageSource.Inline(bytes, mime)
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
private const val READ_BUFFER_BYTES = 64 * 1024

/**
 * Downloads with [HttpURLConnection] (JVM and Android, no extra dependency) on [Dispatchers.IO].
 * Redirects are followed by hand, only to `http`/`https`; the body is read only up to the limit, with or without
 * `Content-Length`. Connect and read timeouts, a deadline check between reads and a watchdog that closes the
 * connection at the deadline (or when the caller is cancelled) keep a slow or dripping server from holding the
 * download much past `timeoutMs`.
 */
class HttpImageFetcher(private val userAgent: String = "PocketNode") : ImageFetcher {
    override suspend fun fetch(url: String, maxBytes: Long, timeoutMs: Long, maxRedirects: Int): ByteArray =
        withContext(Dispatchers.IO) {
            val download = Download(System.nanoTime() + timeoutMs * 1_000_000, timeoutMs)
            val watchdog = launch {
                try {
                    delay(timeoutMs)
                    download.timedOut.set(true)
                } finally {
                    // Unblocks a connect or read that is stuck in the socket.
                    download.connection.get()?.disconnect()
                }
            }
            try {
                download.run(url, maxBytes, maxRedirects)
            } catch (e: IOException) {
                ensureActive()
                throw if (download.timedOut.get() || e is SocketTimeoutException) download.timeout()
                else imageDownloadFailed("the connection failed or broke off")
            } finally {
                watchdog.cancel()
            }
        }

    /** One blocking download; [connection] is the open connection, for the watchdog. */
    private inner class Download(private val deadline: Long, private val timeoutMs: Long) {
        val connection = AtomicReference<HttpURLConnection?>()
        val timedOut = AtomicBoolean(false)

        fun timeout() = imageDownloadFailed("it did not finish within ${timeoutMs / 1000.0} s (timeout)")

        private fun checkDeadline() {
            if (timedOut.get() || System.nanoTime() >= deadline) throw timeout()
        }

        fun run(url: String, maxBytes: Long, maxRedirects: Int): ByteArray {
            var target = httpUri(url)
            repeat(maxRedirects + 1) {
                checkDeadline()
                val opened = target.toURL().openConnection() as HttpURLConnection
                connection.set(opened)
                try {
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
                    if (opened.contentLengthLong > maxBytes) throw imageTooLarge()
                    return opened.inputStream.use { it.readLimited(maxBytes) }
                } finally {
                    opened.disconnect()
                }
            }
            throw imageDownloadFailed("more than $maxRedirects redirects")
        }

        /** Reads to the end, or throws `image_too_large` as soon as more than [maxBytes] arrived. */
        private fun InputStream.readLimited(maxBytes: Long): ByteArray {
            val out = ByteArrayOutputStream()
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
