package com.pocketnode.server.api

import com.pocketnode.server.admin.ApiKey
import com.pocketnode.server.admin.ApiKeyStore
import com.pocketnode.server.admin.InMemoryKeyPersistence
import com.pocketnode.server.admin.RequestLog
import com.pocketnode.server.admin.sha256Hex
import com.pocketnode.server.engine.AdmissionGate
import com.pocketnode.server.engine.EngineConfig
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.FakeBackend
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.InferenceBackend
import com.pocketnode.server.engine.InMemoryModelCatalog
import com.pocketnode.server.engine.ModelFile
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals

data class LogEntry(val level: ServerLog.Level, val message: String, val error: Throwable?)

const val TEST_KEY = "test-key"
const val TEST_KEY_ID = "test"
const val TEST_KEY_NAME = "Test key"
const val NO_FETCHER = "No image fetcher in this test"
const val CHAT_BODY = """{"model":"m1","messages":[{"role":"user","content":"Hi"}]}"""

/**
 * Test setup: FakeBackend, catalog m1/m2 and the API module in a Ktor test application. Auth goes through an
 * [ApiKeyStore] holding one key whose secret is [TEST_KEY].
 */
class ApiFixture(
    /** Sees images by default, so image requests get through; pass `FakeBackend()` for a text-only engine. */
    val backend: FakeBackend = FakeBackend(vision = true),
    config: EngineConfig = EngineConfig(),
    gate: AdmissionGate = AdmissionGate.Open,
    authDisabled: Boolean = false,
    /** Lets a test change what the engine sees, e.g. to report reused tokens. */
    wrapBackend: (FakeBackend) -> InferenceBackend = { it },
    cors: Boolean = false,
    streamWriteTimeoutMs: Long = 30_000,
    availableMemoryBytes: () -> Long? = { null },
    profile: () -> String? = { null },
    batteryC: () -> Double? = { null },
    heat: () -> String = { "admit" },
    /**
     * Image links. Without one set, a download fails loudly: an [AssertionError] is no download failure,
     * so the request ends as a logged 500 instead of a quiet 400 `image_download_failed`.
     */
    imageFetcher: ImageFetcher = ImageFetcher { url, _, _, _ -> throw AssertionError("$NO_FETCHER ($url)") },
    internetAccess: () -> Boolean = { true },
) {
    val catalog = InMemoryModelCatalog(
        listOf(ModelFile("m1", "/models/m1.litertlm", 1), ModelFile("m2", "/models/m2.litertlm", 1)),
    )
    val engine = EngineManager(wrapBackend(backend), catalog, config, gate, availableMemoryBytes = availableMemoryBytes)
    /** Everything the server has logged. */
    val logs = CopyOnWriteArrayList<LogEntry>()
    val keys = ApiKeyStore(
        InMemoryKeyPersistence(listOf(ApiKey(TEST_KEY_ID, TEST_KEY_NAME, sha256Hex(TEST_KEY), TEST_KEY.take(7), 0))),
    ).also { runBlocking { it.init() } }
    val requests = RequestLog()
    val deps = ApiDeps(
        engine,
        catalog,
        keys = keys,
        authDisabled = { authDisabled },
        requests = requests,
        corsEnabled = { cors },
        streamWriteTimeoutMs = streamWriteTimeoutMs,
        profile = profile,
        batteryC = batteryC,
        heat = heat,
        internetAccess = internetAccess,
        imageFetcher = imageFetcher,
        log = { level, message, error -> logs += LogEntry(level, message, error) },
    )

    fun run(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { pocketNodeModule(deps) }
        block()
    }
}

/** Wraps the backend so that every request the engine hands it lands in [into]. */
fun capturing(into: MutableList<GenerationRequest>): (FakeBackend) -> InferenceBackend = { fake ->
    object : InferenceBackend by fake {
        override fun generate(request: GenerationRequest) = fake.generate(request.also { into += it })
    }
}

fun HttpRequestBuilder.auth(key: String = TEST_KEY) = header(HttpHeaders.Authorization, "Bearer $key")

fun HttpRequestBuilder.chat(body: String = CHAT_BODY, key: String = TEST_KEY) {
    auth(key)
    header(HttpHeaders.ContentType, "application/json")
    setBody(body)
}

suspend fun HttpResponse.json(): JsonObject = ApiJson.parseToJsonElement(bodyAsText()).jsonObject

/** Checks the status and the three error fields, returns the error message. */
suspend fun HttpResponse.assertError(status: Int, type: String, code: String): String {
    assertEquals(status, this.status.value)
    val error = json().getValue("error").jsonObject
    assertEquals(type, error.getValue("type").jsonPrimitive.content)
    assertEquals(code, error.getValue("code").jsonPrimitive.content)
    return error.getValue("message").jsonPrimitive.content
}
