package com.pocketnode.server.api

import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.runBlocking
import java.security.SecureRandom
import java.util.Base64

/** Starts and stops the HTTP server. An instance can be started again after [stop]. */
class PocketNodeServer(
    private val deps: ApiDeps,
    private val host: String = "0.0.0.0",
    private val port: Int = 8080,
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    val isRunning: Boolean
        @Synchronized get() = server != null

    /** The port actually bound. Differs from [port] when that is 0. */
    @get:Synchronized
    var boundPort: Int = port
        private set

    /** Starts the server. Throws if the port cannot be bound. A second call has no effect. */
    @Synchronized
    fun start() {
        if (server != null) return
        val created = embeddedServer(CIO, host = host, port = port) { pocketNodeModule(deps) }
        try {
            created.start(wait = false)
            boundPort = runBlocking { created.engine.resolvedConnectors().first().port }
        } catch (e: Throwable) {
            runCatching { created.stop(0, 0) }
            throw e
        }
        server = created
    }

    /** Stops the server. No effect when it is not running. */
    @Synchronized
    fun stop() {
        server?.stop(gracePeriodMillis = 1000, timeoutMillis = 3000)
        server = null
    }
}

/** Generates a new API key: `pn-` plus 32 random bytes as URL-safe Base64. */
fun generateApiKey(): String {
    val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
    return "pn-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
