package com.pocketnode.server.api

import com.pocketnode.server.admin.AdminDeps
import com.pocketnode.server.admin.ApiKeyStore
import com.pocketnode.server.admin.Caller
import com.pocketnode.server.admin.CallerKind
import com.pocketnode.server.admin.RequestLog
import com.pocketnode.server.admin.RequestRecord
import com.pocketnode.server.admin.adminRoutes
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.Usage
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
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.io.readByteArray
import kotlinx.serialization.encodeToString
import java.util.UUID

/** Everything the API needs from the outside. The lambdas are re-read on every request. */
class ApiDeps(
    val engine: EngineManager,
    val catalog: ModelCatalog,
    /** Legacy single key, used only without [keys]; `null` turns auth off. Goes away once the app uses [keys]. */
    val apiKey: () -> String? = { null },
    /** The API keys `/v1` accepts. `null` falls back to [apiKey]. */
    val keys: ApiKeyStore? = null,
    /** True turns auth off for `/v1` (with [keys]). */
    val authDisabled: () -> Boolean = { false },
    /** The newest chat requests, for the web admin. */
    val requests: RequestLog = RequestLog(),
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
    /**
     * The web admin (`/`, `/admin/…`, `/admin/api/…`); null leaves it out. Its [AdminDeps.state] must hold the
     * same [keys] and [requests] as this object.
     */
    val admin: AdminDeps? = null,
)

/** Largest allowed request in bytes. */
const val MAX_BODY_BYTES: Long = 4L * 1024 * 1024

fun Application.pocketNodeModule(deps: ApiDeps) {
    deps.admin?.state?.let { state ->
        require(state.requests === deps.requests && (deps.keys == null || deps.keys === state.keys)) {
            "AdminState must hold the same key store and request log as ApiDeps"
        }
    }
    // Read once: a change needs a server restart.
    val cors = deps.corsEnabled()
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
        // CORS only for the public API; the web admin never gets CORS headers.
        route("/health") {
            if (cors) installCors()
            get { call.respondHealth(deps) }
        }
        route("/v1") {
            if (cors) installCors()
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
                call.handleChatCompletion(deps, call.attributes[CallerAttribute])
            }
        }
        deps.admin?.let { adminRoutes(deps, it) }
    }
}

private suspend fun ApplicationCall.respondHealth(deps: ApiDeps) {
    val state = deps.engine.state.value
    val status = when {
        // During a measurement requests are rejected; loaded models belong to the measurement.
        state.optimizing -> "unavailable"
        state.loading != null -> "loading"
        state.loaded != null -> "ok"
        else -> "no_model"
    }
    respondJson(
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

private fun Route.installCors() {
    install(CORS) {
        anyHost()
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowNonSimpleContentTypes = true
        allowMethod(HttpMethod.Options)
    }
}

internal fun nowSeconds(): Long = System.currentTimeMillis() / 1000

/** The caller that [requireAuth] admitted; set on every `/v1` call. */
internal val CallerAttribute = AttributeKey<Caller>("PocketNodeCaller")

/**
 * Admits the caller or throws 401. Blocked keys are rejected; a key blocked mid-stream only affects later requests.
 * `OPTIONS` passes: its only route is the CORS preflight answer, which browsers send without credentials.
 */
private fun ApiDeps.requireAuth(call: ApplicationCall) {
    if (call.request.httpMethod == HttpMethod.Options) return
    call.attributes.put(CallerAttribute, authenticate(call.request.header(HttpHeaders.Authorization)))
}

private fun ApiDeps.authenticate(header: String?): Caller {
    fun rejected(): Nothing = throw ApiError(401, "authentication_error", "invalid_api_key", "Missing or invalid API key")
    val store = keys
    if (store == null) {
        val expected = apiKey() ?: return Caller(CallerKind.OPEN, null, null)
        return if (checkBearer(header, expected)) Caller(CallerKind.KEY, null, null) else rejected()
    }
    if (authDisabled()) return Caller(CallerKind.OPEN, null, null)
    val key = bearerToken(header)?.let(store::authenticate) ?: rejected()
    return if (key.id == ApiKeyStore.INTERNAL_ID) Caller(CallerKind.APP_TEST, null, null) else Caller(CallerKind.KEY, key.id, key.name)
}

/**
 * Answers `POST /v1/chat/completions` for an already admitted [caller] and records one [RequestRecord]
 * for it, whatever the outcome: `ok`, `error` (bad request, rejection such as a full queue, engine failure)
 * or `cancelled` (the client went away).
 */
internal suspend fun ApplicationCall.handleChatCompletion(deps: ApiDeps, caller: Caller) {
    val startedAt = deps.requests.clock()
    val startNanos = System.nanoTime()
    val completionId = "chatcmpl-${UUID.randomUUID()}"
    if (caller.kind == CallerKind.KEY) caller.keyId?.let { deps.keys?.recordUse(it) }
    val progress = ChatProgress()
    var outcome = RequestRecord.OK
    try {
        respondChatCompletion(deps, completionId, progress)
    } catch (e: CancellationException) {
        outcome = RequestRecord.CANCELLED
        throw e
    } catch (e: Throwable) {
        outcome = RequestRecord.ERROR
        throw e
    } finally {
        val usage = progress.usage
        deps.requests.record(
            RequestRecord(
                id = completionId,
                timeMillis = startedAt,
                caller = caller.kind,
                keyName = caller.name,
                model = progress.model ?: progress.requestedModel,
                promptTokens = usage?.promptTokens,
                completionTokens = usage?.completionTokens,
                reusedTokens = usage?.reusedTokens ?: 0,
                followUp = progress.followUp,
                durationMs = (System.nanoTime() - startNanos) / 1_000_000,
                // The generation's own end wins: a stream writes engine errors into the body instead of throwing.
                outcome = progress.outcome ?: outcome,
            ),
        )
    }
}

/** What one chat request has seen so far; written by the request and its generation, read once at the end. */
private class ChatProgress {
    @Volatile var requestedModel: String? = null
    @Volatile var followUp = false
    @Volatile var model: String? = null
    @Volatile var usage: Usage? = null
    /** How the generation ended; null while it has not run or not ended. */
    @Volatile var outcome: String? = null

    fun track(events: Flow<GenerationEvent>): Flow<GenerationEvent> = events
        .onEach { event ->
            when (event) {
                is GenerationEvent.Started -> model = event.model.id
                is GenerationEvent.Done -> usage = event.usage
                else -> Unit
            }
        }
        .onCompletion { cause ->
            outcome = when (cause) {
                null -> RequestRecord.OK
                is CancellationException -> RequestRecord.CANCELLED
                else -> RequestRecord.ERROR
            }
        }
}

private suspend fun ApplicationCall.respondChatCompletion(deps: ApiDeps, completionId: String, progress: ChatProgress) {
    val request = ApiJson.decodeFromString<ChatCompletionRequest>(readLimitedBody())
    val modelId = request.model?.takeIf { it.isNotBlank() }
    progress.requestedModel = modelId
    val generation = request.toGenerationRequest()
    progress.followUp = generation.messages.any { it.role == Role.ASSISTANT }
    val events = progress.track(deps.engine.generate(modelId, generation))

    if (request.stream) {
        respondChatStream(
            events = events,
            completionId = completionId,
            includeUsage = request.streamOptions?.includeUsage == true,
            writeTimeoutMs = deps.streamWriteTimeoutMs,
            log = deps.log,
        )
        return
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
    respondJson(ApiJson.encodeToString(response))
}

/** Reads the body as text and aborts with 413 if it exceeds [MAX_BODY_BYTES]. */
internal suspend fun ApplicationCall.readLimitedBody(): String {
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
