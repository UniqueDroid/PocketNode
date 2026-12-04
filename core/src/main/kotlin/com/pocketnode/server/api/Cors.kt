package com.pocketnode.server.api

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.RequestConnectionPoint
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.plugins.cors.CORSConfig
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.util.toLowerCasePreservingASCIIRules

/** The CORS configuration of the public API: any origin, the `Authorization` header, JSON bodies, no credentials. */
private val corsConfig = CORSConfig().apply {
    anyHost()
    allowHeader(HttpHeaders.Authorization)
    allowHeader(HttpHeaders.ContentType)
    allowNonSimpleContentTypes = true
    allowMethod(HttpMethod.Options)
}

/** True for `/health` and everything under `/v1`, whether a route matches or not. */
internal fun isPublicApiPath(path: String): Boolean {
    val first = path.removePrefix("/").substringBefore('/')
    return first == "v1" || first == "health"
}

/**
 * CORS for the public API only ([isPublicApiPath]); the web admin never gets CORS headers. Installed
 * application-wide, so it runs before auth and also answers unmatched paths, 401, 404 and 405 like before.
 * It follows Ktor 3.6's CORS plugin step by step for [corsConfig] (any host, no credentials, so no `Vary`, no
 * exposed headers, no content type check); the origin helpers below mirror Ktor's internal ones.
 * `CorsTest` compares the two answer for answer.
 */
internal val PublicApiCors = createApplicationPlugin("PocketNodePublicApiCors") {
    val methods = corsConfig.methods + CORSConfig.CorsDefaultMethods
    val methodsHeader = methods.map { it.value }.sorted().joinToString(", ")
    val allowedHeaders = (corsConfig.headers + CORSConfig.CorsSimpleRequestHeaders)
        .map { it.toLowerCasePreservingASCIIRules() }.toSet()
    val allowHeadersHeader = (corsConfig.headers.filterNot { it in CORSConfig.CorsSimpleRequestHeaders } + HttpHeaders.ContentType)
        .sorted().joinToString(", ")
    val maxAge = corsConfig.maxAgeInSeconds.toString()

    suspend fun ApplicationCall.respondPreflight() {
        val requested = request.headers.getAll(HttpHeaders.AccessControlRequestHeaders).orEmpty()
            .flatMap { it.split(",") }.filter { it.isNotBlank() }.map { it.trim().toLowerCasePreservingASCIIRules() }
        val method = request.header(HttpHeaders.AccessControlRequestMethod)?.let(::HttpMethod)
        if (method == null || method !in methods || !requested.all { it in allowedHeaders }) {
            respond(HttpStatusCode.Forbidden)
            return
        }
        response.header(HttpHeaders.AccessControlAllowOrigin, "*")
        response.header(HttpHeaders.AccessControlAllowMethods, methodsHeader)
        response.header(HttpHeaders.AccessControlAllowHeaders, allowHeadersHeader)
        response.header(HttpHeaders.AccessControlMaxAge, maxAge)
        respond(HttpStatusCode.OK)
    }

    onCall { call ->
        if (call.response.isCommitted || !isPublicApiPath(call.request.path())) return@onCall
        val origin = call.request.headers.getAll(HttpHeaders.Origin)?.singleOrNull() ?: return@onCall
        if (!isValidOrigin(origin)) return@onCall
        val preflight = call.request.httpMethod == HttpMethod.Options &&
            call.request.header(HttpHeaders.AccessControlRequestMethod) != null
        // Same-origin requests need no CORS; a same-origin preflight is still answered. Any other origin is allowed.
        if (!preflight && isSameOrigin(origin, call.request.origin)) return@onCall
        // Like Ktor, every remaining OPTIONS is answered as a preflight (403 without Access-Control-Request-Method).
        if (call.request.httpMethod == HttpMethod.Options) {
            call.respondPreflight()
            return@onCall
        }
        if (call.request.httpMethod !in methods) {
            call.respond(HttpStatusCode.Forbidden)
            return@onCall
        }
        call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
    }
}

/** Ktor's origin syntax check: `null`, or `scheme://host[:digits][/]` without `%` or `?`. */
internal fun isValidOrigin(origin: String): Boolean {
    if (origin.isEmpty()) return false
    if (origin == "null") return true
    if ('%' in origin) return false
    val schemeEnd = origin.indexOf("://")
    if (schemeEnd <= 0) return false
    val scheme = origin.substring(0, schemeEnd)
    if (!origin[0].isLetter() || !scheme.all { it.isLetterOrDigit() || it == '-' || it == '+' || it == '.' }) return false
    val portStart = portDigitStart(origin, schemeEnd + 3)
    if (portStart == -1) return false
    for (i in portStart until origin.length) {
        val trailingSlash = i == origin.length - 1 && origin[i] == '/'
        if (!origin[i].isDigit() && !trailingSlash) return false
    }
    return true
}

/** True when [origin] is the server [point] itself; default ports are filled in on both sides. */
private fun isSameOrigin(origin: String, point: RequestConnectionPoint): Boolean =
    normalizeOrigin("${point.scheme}://${point.serverHost}:${point.serverPort}") == normalizeOrigin(origin)

private fun normalizeOrigin(origin: String): String {
    if (origin == "null" || origin == "*") return origin
    val trimmed = origin.removeSuffix("/")
    val portStart = portDigitStart(trimmed, trimmed.indexOf("://") + 3)
    val hasPort = portStart in 1 until trimmed.length && trimmed.substring(portStart).all { it in '0'..'9' }
    if (hasPort) return trimmed
    return when (trimmed.substringBefore(':')) {
        "http" -> "$trimmed:80"
        "https" -> "$trimmed:443"
        else -> trimmed
    }
}

/** Index where the port digits of [origin] begin (its length when there is no port), or -1 when malformed. */
private fun portDigitStart(origin: String, hostStart: Int): Int {
    if (hostStart < origin.length && origin[hostStart] == '[') {
        val close = origin.indexOf(']', hostStart)
        if (close == -1) return -1
        val colon = origin.indexOf(':', close)
        return if (colon != -1) colon + 1 else origin.length
    }
    for (i in hostStart until origin.length) {
        when (origin[i]) {
            '/' -> return origin.length
            ':' -> return i + 1
            '?' -> return -1
        }
    }
    return origin.length
}
