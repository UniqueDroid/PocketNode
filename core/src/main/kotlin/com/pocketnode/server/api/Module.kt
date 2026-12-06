package com.pocketnode.server.api

import com.pocketnode.server.admin.AdminDeps
import com.pocketnode.server.admin.AdminSecurityHeaders
import com.pocketnode.server.admin.ApiKeyStore
import com.pocketnode.server.admin.Caller
import com.pocketnode.server.admin.CallerKind
import com.pocketnode.server.admin.RequestLog
import com.pocketnode.server.admin.RequestRecord
import com.pocketnode.server.admin.adminRoutes
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.ModelCapabilities
import com.pocketnode.server.engine.ModelCatalog
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.Usage
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.utils.io.exhausted
import io.ktor.utils.io.readFully
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.io.readByteArray
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.decodeFromStream
import java.io.EOFException
import java.util.UUID

/** Everything the API needs from the outside. The lambdas are re-read on every request. */
class ApiDeps(
    val engine: EngineManager,
    val catalog: ModelCatalog,
    /** The API keys `/v1` accepts; read on every request, so a new or blocked key applies at once. */
    val keys: ApiKeyStore,
    /** True turns auth off for `/v1`. */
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
    /** False: image links are refused with `internet_disabled`; `data:` images still work. Read on every request. */
    val internetAccess: () -> Boolean = { true },
    /** Downloads image links before a request is queued. */
    val imageFetcher: ImageFetcher = HttpImageFetcher(),
    /** Keeps the number of chat bodies over [MAX_BODY_BYTES] that are read and parsed at once small. */
    val chatBodies: LargeBodyLimiter = LargeBodyLimiter(),
)

/** Largest allowed request in bytes, except for chat completions. */
const val MAX_BODY_BYTES: Long = 4L * 1024 * 1024

/** Largest allowed chat completion request: room for four images of 10 MB each as base64 data URLs. */
const val MAX_CHAT_BODY_BYTES: Long = 56L * 1024 * 1024

fun Application.pocketNodeModule(deps: ApiDeps) {
    deps.admin?.state?.let { state ->
        require(state.requests === deps.requests && deps.keys === state.keys) {
            "AdminState must hold the same key store and request log as ApiDeps"
        }
    }
    // Read once: a change needs a server restart. Before everything else, so error answers carry CORS headers too.
    if (deps.corsEnabled()) install(PublicApiCors)
    if (deps.admin != null) install(AdminSecurityHeaders)
    // If the client disconnects, the call is cancelled: waiting requests give up their place,
    // a running generation stops.
    install(HttpRequestLifecycle) {
        cancelCallOnClose = true
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            val error = cause.toApiError()
            // A chat request writes its own line for every failure (see handleChatCompletion).
            if (!call.logsOwnFailure && (error.code == "internal_error" || error.code == "model_load_failed")) {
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
        get("/health") { call.respondHealth(deps) }
        route("/v1") {
            // Applies to every route in this block. New routes under /v1 are therefore protected automatically.
            install(
                createRouteScopedPlugin("PocketNodeAuth") {
                    onCall { call -> deps.requireAuth(call) }
                },
            )
            get("/models") {
                // Reading a model file's capabilities the first time touches the file.
                val models = withContext(Dispatchers.IO) {
                    deps.catalog.list().map { ModelItem(id = it.id, capabilities = deps.engine.capabilities(it).toWire()) }
                }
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

/** `["vision"]` for a model that reads images, `null` (field omitted) for a text model. */
internal fun ModelCapabilities.toWire(): List<String>? = if (vision) listOf("vision") else null

internal fun nowSeconds(): Long = System.currentTimeMillis() / 1000

/** Set on a call whose handler logs its own failure; [StatusPages] and the SSE writer then stay silent. */
private val LogsOwnFailureAttribute = AttributeKey<Unit>("PocketNodeLogsOwnFailure")

/** True when this call's handler writes the log line for its failure itself. */
internal val ApplicationCall.logsOwnFailure: Boolean get() = attributes.contains(LogsOwnFailureAttribute)

/** The caller that [requireAuth] admitted; set on every `/v1` call. */
internal val CallerAttribute = AttributeKey<Caller>("PocketNodeCaller")

/** Admits the caller or throws 401. Blocked keys are rejected; a key blocked mid-stream only affects later requests. */
private fun ApiDeps.requireAuth(call: ApplicationCall) {
    call.attributes.put(CallerAttribute, authenticate(call.request.header(HttpHeaders.Authorization)))
}

private fun ApiDeps.authenticate(header: String?): Caller {
    fun rejected(): Nothing = throw ApiError(401, "authentication_error", "invalid_api_key", "Missing or invalid API key")
    if (authDisabled()) return Caller(CallerKind.OPEN, null, null)
    val key = bearerToken(header)?.let(keys::authenticate) ?: rejected()
    return if (key.id == ApiKeyStore.INTERNAL_ID) Caller(CallerKind.APP_TEST, null, null) else Caller(CallerKind.KEY, key.id, key.name)
}

/**
 * Answers `POST /v1/chat/completions` for an already admitted [caller] and records one [RequestRecord]
 * for it, whatever the outcome: `ok`, `error` (bad request, rejection such as a full queue, engine failure)
 * or `cancelled` (the client went away). A failed request also gets its error code and exactly one log line:
 * WARN for a 4xx code, ERROR for a 5xx code.
 */
internal suspend fun ApplicationCall.handleChatCompletion(deps: ApiDeps, caller: Caller) {
    attributes.put(LogsOwnFailureAttribute, Unit)
    val startedAt = deps.requests.clock()
    val startNanos = System.nanoTime()
    val completionId = "chatcmpl-${UUID.randomUUID()}"
    if (caller.kind == CallerKind.KEY) caller.keyId?.let { deps.keys.recordUse(it) }
    val progress = ChatProgress()
    var outcome = RequestRecord.OK
    try {
        respondChatCompletion(deps, completionId, progress)
    } catch (e: CancellationException) {
        outcome = RequestRecord.CANCELLED
        throw e
    } catch (e: Throwable) {
        outcome = RequestRecord.ERROR
        // The generation's own failure, if any, is the real cause; it is usually the same throwable.
        if (progress.failure == null) progress.failure = e
        throw e
    } finally {
        val usage = progress.usage
        val model = progress.model ?: progress.requestedModel
        // The generation's own end wins: a stream writes engine errors into the body instead of throwing.
        val finalOutcome = progress.outcome ?: outcome
        val failure = progress.failure?.takeIf { finalOutcome == RequestRecord.ERROR }
        val error = failure?.toApiError()
        if (failure != null && error != null) {
            val level = if (error.status in 400..499) ServerLog.Level.WARN else ServerLog.Level.ERROR
            deps.log.log(level, "Request failed at ${request.path()}: ${error.code} (model ${model ?: "-"})", failure)
        }
        deps.requests.record(
            RequestRecord(
                id = completionId,
                timeMillis = startedAt,
                caller = caller.kind,
                keyName = caller.name,
                model = model,
                promptTokens = usage?.promptTokens,
                completionTokens = usage?.completionTokens,
                reusedTokens = usage?.reusedTokens ?: 0,
                followUp = progress.followUp,
                durationMs = (System.nanoTime() - startNanos) / 1_000_000,
                outcome = finalOutcome,
                errorCode = error?.code,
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
    /** Why the request failed: the generation's error, or else what the handler caught. Not set for a cancel. */
    @Volatile var failure: Throwable? = null

    fun track(events: Flow<GenerationEvent>): Flow<GenerationEvent> = events
        .onEach { event ->
            when (event) {
                is GenerationEvent.Started -> model = event.model.id
                is GenerationEvent.Done -> usage = event.usage
                else -> Unit
            }
        }
        .onCompletion { cause ->
            if (cause != null && cause !is CancellationException) failure = cause
            outcome = when (cause) {
                null -> RequestRecord.OK
                is CancellationException -> RequestRecord.CANCELLED
                else -> RequestRecord.ERROR
            }
        }
}

private suspend fun ApplicationCall.respondChatCompletion(deps: ApiDeps, completionId: String, progress: ChatProgress) {
    // The body bytes go straight into the parser and are never a local of this coroutine: once parsed, neither the
    // bytes nor the DTO (with up to 56 MiB of base64) stay reachable while the request waits and generates.
    val input = deps.chatBodies.withBody(request.contentLength()) {
        parseChatBody(readLimitedBytes(MAX_CHAT_BODY_BYTES)) { progress.requestedModel = it }
    }
    // Copied out so that nothing after the images are resolved holds `input` (and the image data in it).
    val modelId = input.modelId
    val stream = input.stream
    val includeUsage = input.includeUsage
    if (input.parsed.imageCount > 0) {
        // A model that cannot read images is refused before any download, queue place or model switch.
        withContext(Dispatchers.IO) { deps.engine.imageRejection(modelId) }?.let { throw it }
        // A request the engine would turn away anyway (too hot, measuring, queue full) downloads nothing first.
        deps.engine.admissionCheck()?.let { throw it }
    }
    // Images are decoded and downloaded here, before the engine queue: a slow link never holds the engine.
    val generation = ImageResolver(deps.imageFetcher, deps.internetAccess).resolve(input.parsed)
    progress.followUp = generation.messages.any { it.role == Role.ASSISTANT }
    val events = progress.track(deps.engine.generate(modelId, generation))

    if (stream) {
        respondChatStream(
            events = events,
            completionId = completionId,
            includeUsage = includeUsage,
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

/** What the chat handler needs from the request body. Holds neither the body nor its DTO. */
internal class ChatInput(val modelId: String?, val parsed: ParsedChatRequest, val stream: Boolean, val includeUsage: Boolean)

/**
 * Parses a chat body straight from its bytes (no body String). Not suspending on purpose: the bytes and the DTO
 * live only in this call. [onModel] gets the requested model before validation, so a rejected request records it.
 */
@OptIn(ExperimentalSerializationApi::class)
internal fun parseChatBody(body: ByteArray, onModel: (String?) -> Unit): ChatInput {
    val request = ApiJson.decodeFromStream<ChatCompletionRequest>(body.inputStream())
    val modelId = request.model?.takeIf { it.isNotBlank() }
    onModel(modelId)
    return ChatInput(modelId, request.toParsedRequest(), request.stream, request.streamOptions?.includeUsage == true)
}

/**
 * At most [permits] chat bodies over [threshold] bytes (or of unknown length) are read and parsed at the same
 * time; the others wait, and stop waiting when their client goes away. Smaller bodies never wait.
 */
class LargeBodyLimiter(permits: Int = 2, private val threshold: Long = MAX_BODY_BYTES) {
    private val slots = Semaphore(permits)

    suspend fun <T> withBody(declaredLength: Long?, block: suspend () -> T): T =
        if (declaredLength != null && declaredLength <= threshold) block() else slots.withPermit { block() }
}

/** Reads the body as text and aborts with 413 if it exceeds [maxBytes]. */
internal suspend fun ApplicationCall.readLimitedBody(maxBytes: Long = MAX_BODY_BYTES): String =
    readLimitedBytes(maxBytes).toString(Charsets.UTF_8)

/**
 * Reads the body and aborts with 413 if it exceeds [maxBytes]. With a `Content-Length` the bytes are read straight
 * into one array of that size; without one they are collected up to the limit first.
 */
internal suspend fun ApplicationCall.readLimitedBytes(maxBytes: Long = MAX_BODY_BYTES): ByteArray {
    fun tooLarge(): Nothing = throw ApiError(
        413, "invalid_request_error", "request_too_large", "The request is larger than ${maxBytes / (1024 * 1024)} MiB",
    )
    val declared = request.contentLength()
    if (declared != null && declared > maxBytes) tooLarge()
    val channel = receiveChannel()
    if (declared != null) {
        val bytes = ByteArray(declared.toInt())
        try {
            channel.readFully(bytes)
        } catch (e: EOFException) {
            throw ApiError(400, "invalid_request_error", "invalid_json", "The request body is shorter than its Content-Length")
        }
        if (!channel.exhausted()) tooLarge()
        return bytes
    }
    val bytes = channel.readRemaining(maxBytes + 1).readByteArray()
    if (bytes.size > maxBytes) tooLarge()
    return bytes
}

internal suspend fun ApplicationCall.respondJson(json: String, status: HttpStatusCode = HttpStatusCode.OK) =
    respondText(json, ContentType.Application.Json, status)

internal suspend fun ApplicationCall.respondError(error: ApiError) {
    error.retryAfterSeconds?.let { response.header(HttpHeaders.RetryAfter, it.toString()) }
    if (error.status == 401) response.header(HttpHeaders.WWWAuthenticate, "Bearer")
    respondJson(ApiJson.encodeToString(error.toBody()), HttpStatusCode.fromValue(error.status))
}

