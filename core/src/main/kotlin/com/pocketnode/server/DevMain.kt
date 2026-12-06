package com.pocketnode.server

import com.pocketnode.server.admin.AdminDeps
import com.pocketnode.server.admin.AdminState
import com.pocketnode.server.admin.ApiKeyStore
import com.pocketnode.server.admin.InMemoryKeyPersistence
import com.pocketnode.server.admin.PasswordHasher
import com.pocketnode.server.api.ApiDeps
import com.pocketnode.server.api.PocketNodeServer
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.DEFAULT_CONTEXT_TOKENS
import com.pocketnode.server.engine.DirectoryModelCatalog
import com.pocketnode.server.engine.EngineConfig
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.InMemoryModelCatalog
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.Usage
import com.pocketnode.server.engine.litert.LiteRtLmBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.SecureRandom

private const val FAKE_LOAD_MS = 2_000L

/**
 * Desktop run (`./gradlew :core:run`). Without `POCKETNODE_MODELS_DIR` it uses the FakeBackend; with the variable set
 * it uses LiteRT-LM on the CPU and the `.litertlm` files from that directory. LiteRT-LM 0.20.0 needs JDK 25 for this.
 * Keys live in memory: one is created per run (or taken from `POCKETNODE_API_KEY`) and printed.
 * The web admin runs at `/admin/` with the password from `POCKETNODE_ADMIN_PASSWORD`, else a random one that is printed;
 * its settings live in memory and a port change restarts the server on the new port.
 * With `POCKETNODE_DEV_ECHO=1` the fake engine answers with the last user message (to try Markdown and HTML in the
 * web chat) and reports the earlier messages as reused on follow-ups. The fake `fake-small` reads images and names the
 * ones it got; `fake-large` is text-only.
 */
fun main() {
    val port = System.getenv("POCKETNODE_PORT")?.toIntOrNull() ?: 8080
    val log = DevEventLog()
    val keys = ApiKeyStore(InMemoryKeyPersistence(), log = log)
    val apiKey = runBlocking {
        val fixed = System.getenv("POCKETNODE_API_KEY")?.takeIf { it.isNotBlank() }
        if (fixed != null) fixed.also { keys.importLegacy(it, "Dev") } else keys.create("Dev").secret
    }
    val password = System.getenv("POCKETNODE_ADMIN_PASSWORD")?.takeIf { it.isNotBlank() } ?: randomPassword()
    val host = System.getenv("POCKETNODE_HOST")?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
    val modelsDir = System.getenv("POCKETNODE_MODELS_DIR")?.takeIf { it.isNotBlank() }?.let(::File)

    // The web admin holds the context setting; the backend reads it per load, after the admin exists.
    var admin: DevAdminBackend? = null
    val catalog: ModelCatalog
    val backend: InferenceBackend
    val config: EngineConfig
    if (modelsDir != null) {
        catalog = DirectoryModelCatalog(modelsDir)
        backend = LiteRtLmBackend(
            cacheDir = File(System.getProperty("java.io.tmpdir"), "pocketnode-cache").apply { mkdirs() }.path,
            contextTokens = { admin?.settings()?.contextTokens ?: DEFAULT_CONTEXT_TOKENS },
        )
        config = EngineConfig(preferred = Accelerator.CPU, cpuThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
    } else {
        catalog = InMemoryModelCatalog(
            listOf(
                ModelFile("fake-small", "fake-small.litertlm", 850L * 1024 * 1024),
                ModelFile("fake-large", "fake-large.litertlm", 2_600L * 1024 * 1024),
            ),
        )
        // fake-small reads images (its answers start with "[images: …]"), fake-large is text-only: both web chat paths.
        val fake = FakeBackend(tokenDelayMs = 40, loadDelayMs = FAKE_LOAD_MS, vision = true, textOnlyModels = setOf("fake-large"))
        backend = if (System.getenv("POCKETNODE_DEV_ECHO") == "1") EchoBackend(fake) else fake
        config = EngineConfig()
    }
    val engine = EngineManager(backend, catalog, config)
    val adminState = AdminState(keys)
    val server = DevServer(host, log)
    val devAdmin = DevAdminBackend(
        engine, catalog, adminState, log, PasswordHasher.hash(password), host, port,
        port = { server.port },
        restart = { server.restartInBackground() },
        fakeLoadMs = FAKE_LOAD_MS.takeIf { modelsDir == null },
    )
    admin = devAdmin
    server.deps = {
        ApiDeps(
            engine, catalog, keys = keys,
            authDisabled = { devAdmin.settings().authDisabled },
            requests = adminState.requests,
            corsEnabled = { devAdmin.settings().corsEnabled },
            log = log,
            admin = AdminDeps(adminState, devAdmin),
        )
    }
    server.portToUse = { devAdmin.settings().port }
    server.start(port)
    log.info("Server started on port ${server.port}")
    println("PocketNode (${backend.name}) started on http://$host:${server.port}")
    if (modelsDir != null) println("Models in ${modelsDir.absolutePath}: ${catalog.list().joinToString { it.id }.ifEmpty { "none" }}")
    println("API key: $apiKey")
    println("Web admin: http://$host:${server.port}/admin/ (password: $password)")
    Runtime.getRuntime().addShutdownHook(Thread { server.stop() })
    Thread.currentThread().join()
}

/** Dev only: answers with the last user message in small pieces; on a follow-up the earlier messages count as reused. */
private class EchoBackend(private val fake: FakeBackend) : InferenceBackend by fake {
    override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
        val last = request.messages.lastOrNull { it.role == Role.USER }?.text.orEmpty()
        val images = request.messages.flatMap { it.images }
        if (images.isNotEmpty()) emit(GenerationEvent.Token("[images: ${images.size} ${images.joinToString(" ") { it.sha256.take(8) }}] "))
        val pieces = Regex("""\S+\s*|\s+""").findAll(last).map { it.value }.toList()
        for (piece in pieces) {
            delay(40)
            emit(GenerationEvent.Token(piece))
        }
        fun words(text: String) = text.split(Regex("""\s+""")).count(String::isNotBlank)
        val prompt = request.messages.sumOf { words(it.text) }
        val reused = if (request.messages.any { it.role == Role.ASSISTANT }) prompt - words(last) else 0
        emit(GenerationEvent.Done(FinishReason.STOP, Usage(prompt, pieces.size, reused)))
    }
}

/** 16 characters from an alphabet without look-alikes. */
private fun randomPassword(): String {
    val alphabet = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    val random = SecureRandom()
    return (1..16).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
}

/** The running server; a restart builds a new one on [portToUse] with fresh [deps] (sessions live in AdminState). */
private class DevServer(private val host: String, private val log: ServerLog) {
    lateinit var deps: () -> ApiDeps
    lateinit var portToUse: () -> Int
    private var server: PocketNodeServer? = null

    val port: Int
        @Synchronized get() = server?.boundPort ?: 0

    @Synchronized
    fun start(port: Int) {
        server = PocketNodeServer(deps(), host = host, port = port).also { it.start() }
    }

    @Synchronized
    fun stop() {
        server?.stop()
        server = null
    }

    /** Like the app: asynchronous, so the answer that asked for it goes out during the stop's grace period. */
    fun restartInBackground() {
        Thread {
            synchronized(this) {
                val old = port
                stop()
                val wanted = portToUse()
                try {
                    start(wanted)
                    log.log(ServerLog.Level.INFO, "Server restarted on port $wanted", null)
                } catch (e: Exception) {
                    log.log(ServerLog.Level.ERROR, "Restart on port $wanted failed; back on port $old", e)
                    start(old)
                }
            }
        }.apply { name = "dev-restart" }.start()
    }
}
