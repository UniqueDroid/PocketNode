package com.pocketnode.server.api

import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.ToolCall
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import kotlinx.serialization.encodeToString
import java.util.UUID

/** Everything the API needs from the outside. The lambdas are re-read on every request. */
class ApiDeps(
    val engine: EngineManager,
    val catalog: ModelCatalog,
    /** `null` turns auth off. */
    val apiKey: () -> String?,
    /** Read when the server starts. A change needs a server restart. */
    val corsEnabled: () -> Boolean = { false },
    val thermal: () -> String? = { null },
    val version: String = "0.1.0",
    /** How long a single stream event may wait for a client that is not reading. */
    val streamWriteTimeoutMs: Long = 30_000,
    val log: ServerLog = ServerLog.Stderr,
    /** Origin of the engine settings for `/health`. During a measurement `/health` reports `optimizing`. */
    val profile: () -> String? = { null },
    /** Battery temperature in °C for `/health`; `null` when unknown. */
    val batteryC: () -> Double? = { null },
    /** Current heat guard action for `/health`: `admit`, `reject_new` or `abort_running`. */
    val heat: () -> String = { "admit" },
)

/** Largest allowed request in bytes. */
const val MAX_BODY_BYTES: Long = 4L * 1024 * 1024

fun Application.pocketNodeModule(deps: ApiDeps) {
    if (deps.corsEnabled()) {
        install(CORS) {
            anyHost()
            allowHeader(HttpHeaders.Authorization)
            allowHeader(HttpHeaders.ContentType)
            allowNonSimpleContentTypes = true
            allowMethod(HttpMethod.Options)
        }
    }
    // If the client disconnects, the call is cancelled: waiting requests give up their place,
    // a running generation stops.
    install(HttpRequestLifecycle) {
        cancelCallOnClose = true
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            val error = cause.toApiError()
            if (error.code == "internal_error" || error.code == "model_load_failed") {
                deps.log.log(ServerLog.Level.ERROR, "Error at ${call.request.local.uri}: ${error.code}", cause)
            }
            call.respondError(error)
        }
        status(HttpStatusCode.NotFound) { call, _ ->
            call.respondError(ApiError(404, "invalid_request_error", "not_found", "No such endpoint"))
        }
        status(HttpStatusCode.MethodNotAllowed) { call, _ ->
            call.respondError(
                ApiError(405, "invalid_request_error", "method_not_allowed", "Method not allowed for this endpoint"),
            )
        }
    }
    routing {
        get("/health") {
            val state = deps.engine.state.value
            val status = when {
                // During a measurement requests are rejected; loaded models belong to the measurement.
                state.optimizing -> "unavailable"
                state.loading != null -> "loading"
                state.loaded != null -> "ok"
                else -> "no_model"
            }
            call.respondJson(
                ApiJson.encodeToString(
                    HealthResponse(
                        status = status,
                        model = state.loaded?.id ?: state.loading,
                        accelerator = state.loaded?.accelerator?.name?.lowercase(),
                        queue = state.waiting,
                        thermal = deps.thermal(),
                        batteryC = deps.batteryC(),
                        heat = deps.heat(),
                        version = deps.version,
                        profile = if (state.optimizing) "optimizing" else deps.profile(),
                    ),
                ),
            )
        }
        route("/v1") {
            // Applies to every route in this block. New routes under /v1 are therefore protected automatically.
            install(
                createRouteScopedPlugin("PocketNodeAuth") {
                    onCall { call -> deps.requireAuth(call) }
                },
            )
            get("/models") {
                val models = deps.catalog.list().map { ModelItem(id = it.id) }
                call.respondJson(ApiJson.encodeToString(ModelList(data = models)))
            }
            post("/chat/completions") {
                val request = ApiJson.decodeFromString<ChatCompletionRequest>(call.readLimitedBody())
                val generation = request.toGenerationRequest()
                val modelId = request.model?.takeIf { it.isNotBlank() }
                val completionId = "chatcmpl-${UUID.randomUUID()}"
                val events = deps.engine.generate(modelId, generation)

                if (request.stream) {
                    call.respondChatStream(
                        events = events,
                        completionId = completionId,
                        includeUsage = request.streamOptions?.includeUsage == true,
                        writeTimeoutMs = deps.streamWriteTimeoutMs,
                        log = deps.log,
                    )
                    return@post
                }

                val text = StringBuilder()
                var model = modelId ?: "unknown"
                val toolCalls = mutableListOf<ToolCall>()
                var done: GenerationEvent.Done? = null
                events.collect { event ->
                    when (event) {
                        is GenerationEvent.Started -> model = event.model.id
                        is GenerationEvent.Token -> text.append(event.text)
                        is GenerationEvent.ToolCalls -> toolCalls += event.calls
                        is GenerationEvent.Done -> done = event
                    }
                }
                val response = ChatCompletionResponse(
                    id = completionId,
                    created = nowSeconds(),
                    model = model,
                    choices = listOf(
                        Choice(
                            message = AssistantMessage(content = text.toString(), toolCalls = toolCalls.map { it.toDto() }),
                            finishReason = (done?.reason ?: FinishReason.STOP).wireName(),
                        ),
                    ),
                    usage = done?.usage?.toDto(),
                )
                call.respondJson(ApiJson.encodeToString(response))
            }
        }
    }
}

internal fun nowSeconds(): Long = System.currentTimeMillis() / 1000

private fun ApiDeps.requireAuth(call: ApplicationCall) {
    val expected = apiKey() ?: return
    if (!checkBearer(call.request.header(HttpHeaders.Authorization), expected)) {
        throw ApiError(401, "authentication_error", "invalid_api_key", "Missing or invalid API key")
    }
}

/** Reads the body as text and aborts with 413 if it exceeds [MAX_BODY_BYTES]. */
private suspend fun ApplicationCall.readLimitedBody(): String {
    fun tooLarge(): Nothing = throw ApiError(
        413, "invalid_request_error", "request_too_large", "The request is larger than ${MAX_BODY_BYTES / (1024 * 1024)} MiB",
    )
    val declared = request.contentLength()
    if (declared != null && declared > MAX_BODY_BYTES) tooLarge()
    val bytes = receiveChannel().readRemaining(MAX_BODY_BYTES + 1).readByteArray()
    if (bytes.size > MAX_BODY_BYTES) tooLarge()
    return bytes.toString(Charsets.UTF_8)
}

internal suspend fun ApplicationCall.respondJson(json: String, status: HttpStatusCode = HttpStatusCode.OK) =
    respondText(json, ContentType.Application.Json, status)

internal suspend fun ApplicationCall.respondError(error: ApiError) {
    error.retryAfterSeconds?.let { response.header(HttpHeaders.RetryAfter, it.toString()) }
    if (error.status == 401) response.header(HttpHeaders.WWWAuthenticate, "Bearer")
    respondJson(ApiJson.encodeToString(error.toBody()), HttpStatusCode.fromValue(error.status))
}
