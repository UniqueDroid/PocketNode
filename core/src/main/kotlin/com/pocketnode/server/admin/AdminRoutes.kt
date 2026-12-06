package com.pocketnode.server.admin

import com.pocketnode.server.api.ApiDeps
import com.pocketnode.server.api.ApiError
import com.pocketnode.server.api.ApiJson
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.api.handleChatCompletion
import com.pocketnode.server.api.readLimitedBody
import com.pocketnode.server.api.respondJson
import com.pocketnode.server.engine.CONTEXT_SIZES
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.http.content.staticResources
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.net.URI

/** Name of the session cookie. */
const val SESSION_COOKIE = "pn_admin"

/** Header every state-changing admin request must carry with the value `1`. */
const val ADMIN_HEADER = "X-PocketNode-Admin"

private const val INVALID_REQUEST = "invalid_request_error"

/**
 * Security headers on every `/admin` response (page, files, API, errors): no MIME sniffing, no framing, no referrer.
 * API answers are never cached. Set before routing, so redirects, 404s and error answers carry them too.
 */
internal val AdminSecurityHeaders = createApplicationPlugin("PocketNodeAdminHeaders") {
    onCall { call ->
        val path = call.request.path()
        if (path != "/admin" && !path.startsWith("/admin/")) return@onCall
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("X-Frame-Options", "DENY")
        call.response.header("Referrer-Policy", "no-referrer")
        if (path.startsWith("/admin/api/")) call.response.header(HttpHeaders.CacheControl, "no-store")
    }
}

/**
 * The web admin: `/` redirects to `/admin/`, `/admin/…` serves the page from the resources under `web/admin`,
 * `/admin/api/…` is the JSON API. Every API route except `/state` and `/login` needs a session; every
 * state-changing API request must pass [ADMIN_HEADER] and a matching `Origin`.
 */
internal fun Route.adminRoutes(deps: ApiDeps, admin: AdminDeps) {
    val state = admin.state
    val backend = admin.backend
    // One password check at a time: the lock-out decision and the failure count cannot be raced by parallel tries.
    val signInLock = Mutex()

    // The session must belong to the password stored now: one hash read, so a change in between cannot pass.
    fun ApplicationCall.signedIn(): Boolean =
        state.sessions.valid(request.cookies[SESSION_COOKIE, CookieEncoding.RAW], backend.passwordHash())

    get("/") { call.respondRedirect("/admin/") }
    // The page's relative asset URLs only resolve under "/admin/".
    get("/admin") { call.respondRedirect("/admin/") }
    staticResources("/admin", "web/admin") {
        modify { _, call -> call.response.header(HttpHeaders.CacheControl, "no-cache") }
    }

    route("/admin/api") {
        install(
            createRouteScopedPlugin("PocketNodeAdminPage") {
                onCall { call -> requirePageRequest(call) }
            },
        )

        get("/state") {
            call.respondAdmin(AdminStateDto(call.signedIn(), backend.passwordHash() != null, deps.version))
        }

        post("/login") {
            val password = call.receiveAdmin<AdminLoginRequest>().password
            val ip = call.request.local.remoteAddress
            val token = signInLock.withLock {
                val lockedMs = state.throttle.lockedForMs(ip)
                if (lockedMs > 0) {
                    throw ApiError(
                        429, "rate_limit_error", "sign_in_locked", "Too many failed sign-ins; try again later",
                        retryAfterSeconds = ((lockedMs + 999) / 1000).toInt(),
                    )
                }
                val hash = backend.passwordHash()
                    ?: throw ApiError(409, INVALID_REQUEST, "password_not_set", "No admin password is set; set one in the app")
                // PBKDF2 takes a noticeable time; keep it off the server's event loop.
                if (!withContext(Dispatchers.Default) { PasswordHasher.verify(password, hash) }) {
                    state.throttle.failure(ip)
                    deps.log.log(ServerLog.Level.WARN, "Admin sign-in failed from $ip", null)
                    throw ApiError(401, "authentication_error", "invalid_password", "Wrong password")
                }
                state.throttle.success(ip)
                // Bound to the hash just verified: if the password changed meanwhile, the session is never valid.
                state.sessions.create(hash)
            }
            call.response.cookies.append(sessionCookie(token))
            call.respondAdmin(AdminStateDto(signedIn = true, passwordSet = true, version = deps.version))
        }

        createChild(SignedInSelector).apply {
            install(
                createRouteScopedPlugin("PocketNodeAdminSession") {
                    onCall { call ->
                        if (!call.signedIn()) throw ApiError(401, "authentication_error", "not_signed_in", "Sign in first")
                    }
                },
            )
            signedInRoutes(deps, state, backend)
        }
    }
}

private fun Route.signedInRoutes(deps: ApiDeps, state: AdminState, backend: AdminBackend) {
    post("/logout") {
        call.request.cookies[SESSION_COOKIE, CookieEncoding.RAW]?.let(state.sessions::remove)
        call.response.cookies.append(sessionCookie("", maxAge = 0))
        call.respond(HttpStatusCode.NoContent)
    }

    get("/status") { call.respondAdmin(backend.status()) }

    // Reading the capabilities touches files; keep it off the event loop like /v1/models.
    get("/models") { call.respondAdmin(withContext(Dispatchers.IO) { backend.models() }) }
    post("/models/{id}/load") {
        val request = call.receiveAdmin(default = AdminLoadRequest())
        backend.load(call.parameters["id"]!!, request.force)
        call.respond(HttpStatusCode.NoContent)
    }
    post("/unload") {
        backend.unload()
        call.respond(HttpStatusCode.NoContent)
    }

    keyRoutes(state.keys)

    get("/requests") { call.respondAdmin(state.requests.recent()) }
    get("/requests/{id}") {
        val record = state.requests.find(call.parameters["id"]!!)
            ?: throw ApiError(404, INVALID_REQUEST, "request_not_found", "No such request (only the newest are kept)")
        call.respondAdmin(record)
    }

    get("/settings") { call.respondAdmin(backend.settings()) }
    patch("/settings") {
        val patch = call.receiveAdmin<AdminSettingsPatch>()
        // Checked here for every backend: a size the engine does not step through would never be used as set.
        patch.contextTokens?.let {
            if (it !in CONTEXT_SIZES) throw ApiError.badRequest("invalid_settings", "Context size $it is not one of ${CONTEXT_SIZES.joinToString()}")
        }
        val change = try {
            backend.updateSettings(patch)
        } catch (e: IllegalArgumentException) {
            throw ApiError.badRequest("invalid_settings", e.message ?: "Invalid settings")
        } catch (e: PortInUseException) {
            throw ApiError(409, INVALID_REQUEST, "port_in_use", "Port ${e.port} is in use; the settings were not changed")
        }
        // The answer goes out before the restart takes this server down.
        call.respondAdmin(change)
        if (change.restarting) backend.restartInBackground()
    }
    post("/restart") {
        call.respondAdmin(SettingsChange(restarting = true, port = backend.settings().port))
        backend.restartInBackground()
    }

    get("/optimize") { call.respondAdmin(backend.optimization()) }
    post("/optimize") {
        val request = call.receiveAdmin(AdminOptimizeRequest())
        if (!backend.startOptimization(request.modelId)) {
            throw ApiError(409, INVALID_REQUEST, "optimization_not_started", "A measurement is running or no model is available")
        }
        call.respondAdmin(backend.optimization(), HttpStatusCode.Accepted)
    }
    post("/optimize/cancel") {
        backend.cancelOptimization()
        call.respond(HttpStatusCode.NoContent)
    }

    get("/log") {
        val after = call.request.queryParameters["after"]?.let {
            it.toLongOrNull() ?: throw ApiError.badRequest("invalid_after", "after must be a whole number")
        } ?: 0L
        call.respondAdmin(backend.log(after))
    }

    post("/chat/completions") {
        call.handleChatCompletion(deps, Caller(CallerKind.WEB_CHAT, null, null))
    }
}

/** Keys as the admin sees them: never with hash, the secret only in the answer that creates the key. */
private fun Route.keyRoutes(keys: ApiKeyStore) {
    fun notFound() = ApiError(404, INVALID_REQUEST, "key_not_found", "No such key")
    fun requireKey(id: String) = keys.list().firstOrNull { it.id == id } ?: throw notFound()

    /**
     * Runs a store change; its [IllegalArgumentException]s become 404 (key gone) or 400 (name taken or bad name), an
     * unreadable key list 500 `keys_unreadable`.
     */
    suspend fun <T> change(id: String?, block: suspend () -> T): T = try {
        block()
    } catch (e: KeysUnreadableException) {
        throw ApiError(500, "server_error", "keys_unreadable", e.message ?: "The stored API keys could not be read")
    } catch (e: IllegalArgumentException) {
        if (e is NoSuchKeyException || (id != null && keys.list().none { it.id == id })) throw notFound()
        if (e is KeyNameTakenException) throw ApiError.badRequest("key_name_taken", e.message ?: "A key with this name exists")
        throw ApiError.badRequest("invalid_key_name", e.message ?: "Invalid key name")
    }

    get("/keys") { call.respondAdmin(keys.list().map { it.toAdminDto() }) }
    post("/keys") {
        val name = call.receiveAdmin<AdminCreateKeyRequest>().name
        val created = change(null) { keys.create(name) }
        call.respondAdmin(CreatedKeyDto(created.key.toAdminDto(), created.secret), HttpStatusCode.Created)
    }
    patch("/keys/{id}") {
        val id = call.parameters["id"]!!
        val patch = call.receiveAdmin<AdminKeyPatch>()
        requireKey(id)
        change(id) {
            patch.name?.let { keys.rename(id, it) }
            patch.blocked?.let { keys.setBlocked(id, it) }
        }
        call.respondAdmin(requireKey(id).toAdminDto())
    }
    delete("/keys/{id}") {
        val id = call.parameters["id"]!!
        requireKey(id)
        change(id) { keys.delete(id) }
        call.respond(HttpStatusCode.NoContent)
    }
}

/** Groups the routes that need a session without adding a path segment. */
private object SignedInSelector : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int) = RouteSelectorEvaluation.Transparent
    override fun toString() = "(admin session)"
}

private val safeMethods = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)

/** CSRF check: a state-changing request must carry [ADMIN_HEADER] `1` and, if it has an `Origin`, come from this host. */
private fun requirePageRequest(call: ApplicationCall) {
    if (call.request.httpMethod in safeMethods) return
    val origin = call.request.header(HttpHeaders.Origin)
    val ok = call.request.header(ADMIN_HEADER) == "1" &&
        (origin == null || sameOrigin(origin, call.request.local.scheme, call.request.header(HttpHeaders.Host)))
    if (!ok) throw ApiError(403, "permission_error", "csrf_check_failed", "Request refused: not sent by the admin page")
}

/**
 * True when the `Origin` [origin] is this server: the request's [scheme] and the host and port of its `Host`
 * header [host], default ports filled in.
 */
internal fun sameOrigin(origin: String, scheme: String, host: String?): Boolean {
    if (host == null) return false
    val from = runCatching { URI(origin) }.getOrNull() ?: return false
    if (!scheme.equals(from.scheme, ignoreCase = true) || (scheme != "http" && scheme != "https")) return false
    val to = runCatching { URI("$scheme://$host") }.getOrNull() ?: return false
    if (from.host == null || to.host == null || to.rawUserInfo != null) return false
    val defaultPort = if (scheme == "https") 443 else 80
    fun URI.effectivePort() = if (port != -1) port else defaultPort
    return from.host.equals(to.host, ignoreCase = true) && from.effectivePort() == to.effectivePort()
}

private fun sessionCookie(value: String, maxAge: Int? = null) = Cookie(
    name = SESSION_COOKIE,
    value = value,
    encoding = CookieEncoding.RAW,
    maxAge = maxAge,
    path = "/admin",
    httpOnly = true,
    extensions = mapOf("SameSite" to "Strict"),
)

private suspend inline fun <reified T> ApplicationCall.respondAdmin(value: T, status: HttpStatusCode = HttpStatusCode.OK) =
    respondJson(ApiJson.encodeToString(value), status)

/** Reads a JSON body; an empty body gives [default] when there is one. */
private suspend inline fun <reified T> ApplicationCall.receiveAdmin(default: T? = null): T {
    val text = readLimitedBody()
    if (default != null && text.isBlank()) return default
    return ApiJson.decodeFromString(text)
}
