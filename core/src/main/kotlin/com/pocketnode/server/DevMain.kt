package com.pocketnode.server

import com.pocketnode.server.admin.ApiKeyStore
import com.pocketnode.server.admin.InMemoryKeyPersistence
import com.pocketnode.server.api.ApiDeps
import com.pocketnode.server.api.PocketNodeServer
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.DirectoryModelCatalog
import com.pocketnode.server.engine.EngineConfig
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.litert.LiteRtLmBackend
import java.io.File
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.InMemoryModelCatalog
import com.pocketnode.server.engine.ModelFile
import kotlinx.coroutines.runBlocking

/**
 * Desktop run. Without `POCKETNODE_MODELS_DIR` it uses the FakeBackend; with the variable set it uses LiteRT-LM
 * on the CPU and the `.litertlm` files from that directory. LiteRT-LM 0.20.0 needs JDK 25 for this.
 * Keys live in memory: one is created per run (or taken from `POCKETNODE_API_KEY`) and printed.
 */
fun main() {
    val port = System.getenv("POCKETNODE_PORT")?.toIntOrNull() ?: 8080
    val keys = ApiKeyStore(InMemoryKeyPersistence())
    val apiKey = runBlocking {
        val fixed = System.getenv("POCKETNODE_API_KEY")?.takeIf { it.isNotBlank() }
        if (fixed != null) fixed.also { keys.importLegacy(it, "Dev") } else keys.create("Dev").secret
    }
    val host = System.getenv("POCKETNODE_HOST")?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
    val modelsDir = System.getenv("POCKETNODE_MODELS_DIR")?.takeIf { it.isNotBlank() }?.let(::File)

    val catalog: ModelCatalog
    val backend: InferenceBackend
    val config: EngineConfig
    if (modelsDir != null) {
        catalog = DirectoryModelCatalog(modelsDir)
        backend = LiteRtLmBackend(cacheDir = File(System.getProperty("java.io.tmpdir"), "pocketnode-cache").apply { mkdirs() }.path)
        config = EngineConfig(preferred = Accelerator.CPU, cpuThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
    } else {
        catalog = InMemoryModelCatalog(
            listOf(ModelFile("fake-small", "fake-small.litertlm", 0), ModelFile("fake-large", "fake-large.litertlm", 0)),
        )
        backend = FakeBackend(tokenDelayMs = 40)
        config = EngineConfig()
    }
    val engine = EngineManager(backend, catalog, config)
    val server = PocketNodeServer(ApiDeps(engine, catalog, keys = keys), host = host, port = port)
    server.start()
    println("PocketNode (${backend.name}) started on http://$host:${server.boundPort}")
    if (modelsDir != null) println("Models in ${modelsDir.absolutePath}: ${catalog.list().joinToString { it.id }.ifEmpty { "none" }}")
    println("API key: $apiKey")
    Runtime.getRuntime().addShutdownHook(Thread { server.stop() })
    Thread.currentThread().join()
}
