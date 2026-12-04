# Stage 9 – Web admin, API keys, built-in chat Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Manage PocketNode from a browser (sign-in, status, models, settings, optimization, log), give every client its own API key, and add a simple chat with text/PDF attachments.

**Architecture:** `:core` gets an `admin` package (key store, password/session/throttle, request log, `/admin/api` routes, static web files from resources) behind an `AdminBackend` interface; one app-wide `AdminState` survives server restarts. `:app` implements `AdminBackend` on `SettingsStore`, `ServerController`, `ProfileCoordinator` and `EventLog`, persists keys and the password hash in DataStore, and gets an admin-password setting and a keys screen. The web app is hand-written HTML/CSS/JS with vendored `marked`, `DOMPurify`, `pdf.js`.

**Tech Stack:** Kotlin, Ktor 3.6.2 (CIO, status pages, static resources, SSE as in `/v1`), kotlinx.serialization, DataStore, Compose, JUnit 5; plain ES-module JavaScript; marked 15.0.12, DOMPurify 3.2.6, pdfjs-dist 4.10.38.

**Spec:** `docs/superpowers/specs/2026-12-04-pocketnode-web-admin-design.md` (mockups: https://claude.ai/artifact/XFVhpEVACYH2y7DHfkwuXK, layout A).

## Global Constraints

- English code, comments, logs, docs, commit messages, test names; UI strings de + en (app resources and the web dictionary); `docs/geraetetest-stufe-9.md` German.
- Every JUnit test returns Unit (JUnit 5 silently skips value-returning tests); compare declared vs executed counts.
- `/v1` wire format unchanged; only the key check changes. Admin routes never get CORS headers.
- No network access from the phone and no remote URL in any web file; vendored libraries pinned to the versions above, licence files kept next to them.
- Key secret: `pn_` + 32 lowercase hex (128 bit, `SecureRandom`); stored: SHA-256 hex, prefix `pn_` + 4 hex, never the secret. Legacy key: prefix = its first 7 characters.
- Key name 1–40 chars, trimmed, unique case-insensitively. Usage persisted at most every 60 s and on server stop.
- Password ≥ 8 chars; PBKDF2-HMAC-SHA256, 16-byte salt, ≥ 120 000 iterations; encoded `pbkdf2-sha256$<iterations>$<saltB64>$<hashB64>`.
- Session: 256-bit random token, cookie `pn_admin; HttpOnly; SameSite=Strict; Path=/admin`, 12 h idle, 7 days absolute, in memory in `AdminState`; password change ends all sessions.
- Throttle: per IP 5 failures → 60 s lock, doubling per further failure, max 30 min; success resets; global > 30 failures in 60 s locks all sign-ins until the window passes; WARN log with IP.
- CSRF: state-changing admin requests need header `X-PocketNode-Admin: 1`; an `Origin` header, if present, must match the `Host`; else 403.
- Settings changes to port, accelerator, auto switch, CORS or idle unload restart a running server (same as the app); the response goes out first.
- Commit trailer: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` + `Claude-Session: https://claude.ai/code/session_01Sb3gazV7HrUUqob7HbY9rp`.
- Full check: `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` (lint baseline 0 errors / 4 warnings).

## Review Focus

1. Text from outside (model answers, key names, file names, log lines, model names) containing HTML such as `<img src=x onerror=alert(1)>`: shown as text or sanitized Markdown, never executed. → Task 6 test `web files never assign innerHTML outside the markdown module`, Task 7 markdown module uses DOMPurify, device-test step.
2. A settings change from the browser that restarts the server: the response arrives, the browser stays signed in, the page finds the server again (new port included). → Task 4 test `settings change that needs a restart responds before restarting`, Task 3 test `sessions survive a new ApiDeps`.
3. Many wrong passwords from one or several IPs: lock-out grows, a correct password during a lock-out is still refused, success resets. → Task 3 tests.
4. Update from stage 8 with Open WebUI configured: the old key keeps working, the plain key is gone afterwards, a second start adds nothing. → Task 8 tests.
5. A key blocked or deleted while a client streams: the running answer finishes, the next request gets 401; usage counts from parallel requests are not lost. → Task 1 and Task 2 tests.

---

### Task 1: API key store (core)

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/admin/ApiKeys.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/admin/ApiKeyStoreTest.kt`

**Interfaces:**
- Produces:
  - `@Serializable data class ApiKey(val id: String, val name: String, val hash: String, val prefix: String, val createdAt: Long, val lastUsedAt: Long? = null, val requests: Long = 0, val blocked: Boolean = false)`
  - `interface ApiKeyPersistence { suspend fun load(): List<ApiKey>; suspend fun save(keys: List<ApiKey>) }` and `class InMemoryKeyPersistence : ApiKeyPersistence` (tests, DevMain)
  - `class ApiKeyStore(persistence: ApiKeyPersistence, clock: () -> Long = System::currentTimeMillis)` with `suspend fun init()`, `fun list(): List<ApiKey>` (sorted by createdAt), `fun activeCount(): Int`, `suspend fun create(name: String): CreatedKey` (`data class CreatedKey(val key: ApiKey, val secret: String)`), `suspend fun rename(id: String, name: String)`, `suspend fun setBlocked(id: String, blocked: Boolean)`, `suspend fun delete(id: String)`, `suspend fun importLegacy(secret: String, name: String): Boolean`, `fun authenticate(secret: String): ApiKey?`, `fun recordUse(id: String)`, `suspend fun flushUsage()`, `fun startUsageFlush(scope: CoroutineScope, intervalMs: Long = 60_000): Job`, `val internalSecret: String`
  - `fun sha256Hex(text: String): String`; errors as `IllegalArgumentException` with English messages (`"Name must be 1 to 40 characters"`, `"A key with this name exists"`, `"No such key"`)

- [ ] **Step 1: Failing tests** in `ApiKeyStoreTest`: `created secret has pn_ prefix and 32 hex chars`; `only the hash and prefix are stored` (persistence content contains no secret); `authenticate accepts the secret and rejects others`; `blocked key is rejected and unblocking accepts it again`; `deleted key is rejected`; `names are trimmed, 1 to 40 chars and unique ignoring case`; `importLegacy stores an old pn- key with its first 7 characters as prefix`; `importLegacy does nothing when keys exist`; `internal secret authenticates but is never listed or saved`; `recordUse counts in memory and flushUsage saves once`; `parallel recordUse from 8 coroutines loses no count` (8×1000 → 8000); `usage flush job saves at most every interval` (virtual time).
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*ApiKeyStoreTest'` — Expected: FAIL (classes missing).
- [ ] **Step 3: Implement** — keys in an immutable list behind a `Mutex` for writes; usage deltas in a `ConcurrentHashMap<String, AtomicLong>` merged on flush; `authenticate` hashes the secret and compares with `MessageDigest.isEqual` against every non-blocked key; `internalSecret` generated per instance, never persisted. `authenticate` for `internalSecret` returns a synthetic `ApiKey(id = "internal", name = "App test chat", …)`.
- [ ] **Step 4: Run** the test class — Expected: PASS, declared = executed.
- [ ] **Step 5: Commit** `feat: API key store with hashed keys and usage counts`

### Task 2: `/v1` auth through the key store, request log, reused tokens (core)

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/admin/RequestLog.kt`
- Modify: `core/src/main/kotlin/com/pocketnode/server/api/Module.kt` (ApiDeps, `requireAuth`, chat route), `api/Auth.kt` (add `bearerToken`), `engine/Types.kt` (`Usage`), `engine/litert/LiteRtLmBackend.kt` (fill reused tokens), `DevMain.kt`, `core/src/test/.../api/ApiTestSupport.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/admin/RequestLogTest.kt`, `api/ModuleTest.kt`

**Interfaces:**
- Consumes: Task 1 `ApiKeyStore.authenticate`, `recordUse`, `internalSecret`.
- Produces:
  - `fun bearerToken(header: String?): String?` (same parsing as `checkBearer`)
  - `enum class CallerKind { KEY, WEB_CHAT, APP_TEST, OPEN }`; `data class Caller(val kind: CallerKind, val keyId: String?, val name: String?)`
  - `data class Usage(val promptTokens: Int, val completionTokens: Int, val reusedTokens: Int = 0)` — DTO mapping unchanged (wire format untouched)
  - `@Serializable data class RequestRecord(val id: String, val timeMillis: Long, val caller: CallerKind, val keyName: String?, val model: String?, val promptTokens: Int?, val completionTokens: Int?, val reusedTokens: Int, val followUp: Boolean, val durationMs: Long, val outcome: String /* "ok" | "error" | "cancelled" */)`
  - `class RequestLog(capacity: Int = 50, clock: () -> Long = System::currentTimeMillis, zone: ZoneId = ZoneId.systemDefault())`: `fun record(r: RequestRecord)`, `fun recent(): List<RequestRecord>` (newest first), `fun find(id: String): RequestRecord?`, `fun todayCount(): Int`, `fun reuseShare(): Double?` (reused follow-ups ÷ follow-ups since start; null with none)
  - `ApiDeps`: remove `apiKey`; add `keys: ApiKeyStore`, `authDisabled: () -> Boolean = { false }`, `requests: RequestLog = RequestLog()`, `admin: AdminDeps? = null` (type from Task 4; add the field in Task 4)
  - `internal suspend fun ApplicationCall.handleChatCompletion(deps: ApiDeps, caller: Caller)` — the existing chat route body, now recording one `RequestRecord` per request (id = the `chatcmpl-…` id, `followUp` = request contains an assistant message), and `deps.keys.recordUse(keyId)` for KEY callers.
- [ ] **Step 1: Failing tests**: `RequestLogTest` — `keeps the newest 50`, `today count resets at local midnight`, `reuse share counts only follow-ups`; `ModuleTest` — `v1 accepts any active key and rejects a blocked one with 401`, `v1 with auth disabled accepts no header`, `internal secret is accepted and recorded as APP_TEST`, `a finished request is recorded with key name, tokens and reused tokens`, `blocking a key during a stream lets the stream finish and rejects the next request`, `wire usage object still has only prompt, completion and total tokens`.
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*RequestLogTest' --tests '*ModuleTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** — `requireAuth` returns a `Caller` (stored in call attributes); `LiteRtLmBackend` puts `started.keptTokens` into `Usage.reusedTokens`; `FakeBackend` leaves 0. Update `ApiTestSupport` with a helper that builds `ApiDeps` with an `ApiKeyStore` holding one test key; keep existing tests' meaning. `DevMain` creates an `ApiKeyStore(InMemoryKeyPersistence())`, creates one key and prints its secret.
- [ ] **Step 4: Run** `./gradlew :core:test` — Expected: PASS (all core tests).
- [ ] **Step 5: Commit** `feat: v1 auth with several keys and a request log`

### Task 3: Admin auth primitives and AdminState (core)

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/admin/AdminAuth.kt`, `admin/AdminState.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/admin/AdminAuthTest.kt`

**Interfaces:**
- Produces:
  - `object PasswordHasher { const val MIN_LENGTH = 8; fun hash(password: String, iterations: Int = 150_000): String; fun verify(password: String, encoded: String): Boolean }` (throws `IllegalArgumentException("Password must have at least 8 characters")` below 8)
  - `class SessionStore(clock: () -> Long = System::currentTimeMillis, idleMs: Long = 12 * 3_600_000L, absoluteMs: Long = 7 * 86_400_000L)`: `fun create(): String`, `fun valid(token: String?): Boolean` (refreshes idle), `fun remove(token: String)`, `fun clear()`
  - `class LoginThrottle(clock: () -> Long = System::currentTimeMillis)`: `fun lockedForMs(ip: String): Long`, `fun failure(ip: String)`, `fun success(ip: String)`
  - `class AdminState(val keys: ApiKeyStore, val requests: RequestLog = RequestLog(), val sessions: SessionStore = SessionStore(), val throttle: LoginThrottle = LoginThrottle())` — one per app process
- [ ] **Step 1: Failing tests**: `hash verifies the same password and rejects another`; `encoded form is pbkdf2-sha256 with at least 120000 iterations and a 16 byte salt`; `two hashes of one password differ`; `short password is rejected`; `session expires after 12 h idle and after 7 days absolute`; `removed and cleared sessions are invalid`; `5 failures lock an ip for 60 s, the 6th doubles it, capped at 30 min`; `success resets the ip`; `more than 30 failures in 60 s from many ips lock everyone until the window passes`; `sessions survive a new ApiDeps` (same `AdminState` passed to two `ApiDeps` instances keeps a token valid).
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*AdminAuthTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** with `javax.crypto.SecretKeyFactory("PBKDF2WithHmacSHA256")`, `SecureRandom`, constant-time compare; injectable clock everywhere.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** `feat: admin password hashing, sessions and sign-in throttle`

### Task 4: Admin API routes and static web serving (core)

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/admin/AdminBackend.kt`, `admin/AdminDto.kt`, `admin/AdminRoutes.kt`, `core/src/main/resources/web/admin/index.html` (placeholder page "PocketNode admin" until Task 6)
- Modify: `api/Module.kt` (install admin routes and static files when `deps.admin != null`; keep CORS on `/v1` and `/health` only), `api/Errors.kt` if a 403/429 helper is needed
- Test: `core/src/test/kotlin/com/pocketnode/server/admin/AdminRoutesTest.kt`, `admin/FakeAdminBackend.kt` (test source)

**Interfaces:**
- Consumes: Tasks 1–3; `handleChatCompletion` from Task 2.
- Produces:
  - `class AdminDeps(val state: AdminState, val backend: AdminBackend)`; `ApiDeps.admin: AdminDeps? = null`
  - `interface AdminBackend { fun passwordHash(): String?; fun status(): AdminStatus; fun models(): List<AdminModel>; suspend fun load(modelId: String); suspend fun unload(); fun settings(): AdminSettings; suspend fun updateSettings(patch: AdminSettingsPatch): SettingsChange; fun restartInBackground(); fun startOptimization(modelId: String?): Boolean; fun cancelOptimization(); fun optimization(): AdminOptimization; fun log(afterSeq: Long): List<AdminLogEntry> }`
  - DTOs (`@Serializable`, snake_case wire names): `AdminStatus(running, port, endpoints: List<String>, model: String?, loading: String?, loadProgress: Float?, accelerator: String?, profile: String?, tokensPerSecond: Double?, modelMemoryMb: Long?, freeMemoryMb: Long?, queue: Int, runningRequests: Int, batteryC: Double?, thermal: String?, heat: String, reuseShare: Double?, requestsToday: Int, activeKeys: Int, authDisabled: Boolean, contextTokens: Int?)`; `AdminModel(id, name, sizeBytes, source: String /* "imported"|"folder" */, loaded: Boolean, profiled: Boolean)`; `AdminSettings(port, authDisabled, accelerator, autoSwitch, corsEnabled, autostart, idleUnloadMinutes, conversationReuse)`; `AdminSettingsPatch` (same fields, all nullable); `SettingsChange(restarting: Boolean, port: Int)`; `AdminOptimization(running: Boolean, modelId: String?, progress: String?, result: JsonElement?)`; `AdminLogEntry(seq: Long, timeMillis: Long, level: String, message: String, detail: String?)`; `AdminKeyDto(id, name, prefix, createdAt, lastUsedAt, requests, blocked)`; `CreatedKeyDto(key: AdminKeyDto, secret: String)`.
  - Routes under `/admin/api`: `GET /state` → `{signed_in, password_set, version}`; `POST /login {password}` (429 + `Retry-After` when locked, 401 on wrong, 409 `password_not_set`); `POST /logout`; `GET /status`; `GET /models`; `POST /models/{id}/load`; `POST /unload`; `GET /keys`; `POST /keys {name}`; `PATCH /keys/{id} {name?, blocked?}`; `DELETE /keys/{id}`; `GET /requests`; `GET /requests/{id}`; `GET /settings`; `PATCH /settings` (responds `SettingsChange`, then calls `restartInBackground()` if `restarting`); `POST /restart`; `POST /optimize {model_id?}`; `POST /optimize/cancel`; `GET /optimize`; `GET /log?after=`; `POST /chat/completions` (session auth, `Caller(WEB_CHAT)`).
  - Static: `GET /` → 302 `/admin/`; `/admin/…` from resources `web/admin` (index fallback for `/admin/`), `Cache-Control: no-cache`.
- [ ] **Step 1: Failing tests** (`testApplication` with `FakeAdminBackend`): `state is public and says password not set`; `login sets an HttpOnly SameSite Strict cookie with Path admin`; `wrong password is 401 and the sixth try is 429 with Retry-After`; `correct password during a lock-out is refused`; `api calls without a session are 401`; `state-changing call without X-PocketNode-Admin header is 403`; `foreign Origin is 403`; `admin responses have no CORS headers even with CORS on`; `created key secret appears once and never in GET keys`; `settings change that needs a restart responds before restarting` (fake records order: response sent, then `restartInBackground`); `web chat streams like v1 and is recorded as WEB_CHAT`; `root redirects to admin and admin serves index html`; `logout invalidates the session`.
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*AdminRoutesTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** — a route-scoped plugin on `/admin/api` (except `/state`, `/login`) checks the `pn_admin` cookie via `state.sessions.valid`, plus the CSRF header/Origin rule for non-GET; client IP from `call.request.origin.remoteHost`; key names/errors returned in the existing error shape.
- [ ] **Step 4: Run** `./gradlew :core:test` — Expected: PASS.
- [ ] **Step 5: Commit** `feat: admin API with sessions and static web files`

### Task 5: App side – persistence, migration, AdminBackend (app)

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/admin/AdminStore.kt` (DataStore key persistence + password hash), `admin/AppAdminBackend.kt`, `settings/SettingsChanges.kt`
- Modify: `settings/Settings.kt` (remove `apiKey`), `settings/SettingsStore.kt` (remove `ensureApiKey`, `regenerateApiKey`, plain key writes), `PocketNodeApp.kt` (one `AdminState` + `AdminStore`, migration at start, usage flush job, flush on stop), `service/ServerController.kt` (pass `keys`, `authDisabled`, `requests`, `admin` into `ApiDeps`; flush usage on stop), `ui/SettingsViewModel.kt` (use `SettingsChanges`), `diagnosis/TestChatClient.kt` (internal secret), `ui/OverviewViewModel.kt` (no plain key)
- Test: `app/src/test/java/com/pocketnode/server/admin/AdminStoreTest.kt`, `admin/AppAdminBackendTest.kt`, existing `SettingsStoreTest`, `SettingsViewModelTest`, `ServerControllerTest`, `TestChatClientTest`

**Interfaces:**
- Consumes: Tasks 1–4.
- Produces:
  - `class AdminStore(dataStore: DataStore<Preferences>) : ApiKeyPersistence` with preference keys `"api_keys"` (JSON list) and `"admin_password_hash"`; `val passwordHash: Flow<String?>`; `suspend fun setPassword(password: String?)` (null removes; ends all sessions via a callback); `suspend fun migrateLegacyKey(store: ApiKeyStore)` — reads old `"api_key"`, `importLegacy(it, "Previous key")`, then removes `"api_key"`; idempotent
  - `class SettingsChanges(store: SettingsStore, isRunning: () -> Boolean, restart: () -> Unit)`: `suspend fun apply(transform: (Settings) -> Settings): Boolean` — returns whether a restart was triggered; restart only when one of port, accelerator, autoSwitch, corsEnabled, idleUnloadMinutes changed and the server runs
  - `class AppAdminBackend(...) : AdminBackend`
- [ ] **Step 1: Failing tests**: `migration moves the old key into the store and removes the plain value`; `old key authenticates after migration`; `second migration adds nothing`; `fresh install creates no key`; `password set, verify, change ends sessions, remove disables admin`; `keys survive a new AdminStore on the same DataStore`; `settings change of port restarts a running server, autostart does not`; `app admin backend maps engine state, models and settings`; `TestChatClient uses the internal secret and works with zero keys`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*Admin*' --tests '*Settings*' --tests '*TestChatClient*'` — Expected: FAIL.
- [ ] **Step 3: Implement**; log entries get a monotonically increasing `seq` (add to `LogEntry` in `EventLog`).
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: all tests pass, lint 0/4.
- [ ] **Step 5: Commit** `feat: app admin backend, key migration and shared settings changes`

### Task 6: Web app shell and admin pages (web)

**Files:**
- Create under `core/src/main/resources/web/admin/`: `index.html`, `css/app.css`, `js/app.js` (router on `#overview` `#chat` `#models` `#keys` `#settings` `#optimize` `#log`, sign-in gate, polling `/state` & `/status` every 2 s while visible), `js/api.js` (fetch wrapper: JSON, `X-PocketNode-Admin: 1`, 401 → sign-in), `js/i18n.js` (de/en dictionary, `navigator.language`), `js/dom.js` (`el(tag, attrs, ...children)` building nodes with `textContent` only), `js/pages/{overview,models,keys,settings,optimize,log,login}.js`
- Modify: `DevMain.kt` (serve admin with a `DevAdminBackend` around the dev engine; password from env `POCKETNODE_ADMIN_PASSWORD`, default printed at start)
- Test: `core/src/test/kotlin/com/pocketnode/server/admin/WebAssetsTest.kt`

**Interfaces:**
- Consumes: Task 4 routes and DTO field names (snake_case).
- Produces: `js/dom.js` `el()` and `js/api.js` `api(path, {method, body})`, `apiStream(path, body, onChunk, signal)` used by Task 7; the side menu entry `#chat` (page added in Task 7).
- [ ] **Step 1: Failing tests** in `WebAssetsTest`: `every src, href and import in admin files exists`; `no remote url in admin files outside vendor` (`http://`/`https://` only allowed in vendor licence headers); `web files never assign innerHTML outside the markdown module`; `index html sets a content security policy with default-src self`; `every i18n key used exists in de and en`.
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*WebAssetsTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** the pages after the mockups (layout A: dark side menu `#0F1F1A`, content on `#F6FAF7`, cards white with `#CBD9D2` border, radius 14/6 px, brand `#0B8A4E`, danger `#B3261E`; system font stack starting with `Inter`; JetBrains Mono stack for addresses/logs; menu stacks on top below 700 px). Keys page: create dialog showing the secret once with Copy; delete asks for confirmation in a page dialog (no `confirm()`). Settings page: restarting → "Server startet neu …" overlay, poll `/admin/api/state`, switch to new port on the same host. Sign-in: when `/state` says no password is set, show only „Lege zuerst in der App ein Admin-Passwort fest.“ / "Set an admin password in the app first."; lock-out message with remaining seconds; note about the unencrypted connection and Tailscale. Log: level filter, copy all, follow at bottom.
- [ ] **Step 4: Run** `./gradlew :core:test` — Expected: PASS. Manual: `./gradlew :core:run` (DevMain), open `http://localhost:8080/admin/`, sign in, visit every page without console errors (note in report).
- [ ] **Step 5: Commit** `feat: web admin pages`

### Task 7: Web chat with attachments (web)

**Files:**
- Create: `core/src/main/resources/web/admin/js/pages/chat.js`, `js/markdown.js` (only place that sets `innerHTML`: `DOMPurify.sanitize(marked.parse(text))`), `js/attachments.js`, `js/chatStore.js`, `vendor/marked/marked.esm.js` + `LICENSE`, `vendor/dompurify/purify.es.mjs` + `LICENSE`, `vendor/pdfjs/pdf.min.mjs` + `pdf.worker.min.mjs` + `LICENSE` (from npm `marked@15.0.12`, `dompurify@3.2.6`, `pdfjs-dist@4.10.38`; record versions and sha256 in `vendor/VERSIONS.md`)
- Test: `WebAssetsTest` (extend), `core/src/test/kotlin/com/pocketnode/server/admin/ChatContractTest.kt`

**Interfaces:**
- Consumes: Task 6 `el`, `api`, `apiStream`; Task 4 `POST /admin/api/chat/completions`, `GET /admin/api/requests/{id}`, `GET /admin/api/models`, `/status` context info.
- Produces: chats in `localStorage` key `pocketnode.chats.v1` = `[{id, title, model, system, messages:[{role, content, attachments:[{name, tokens}], stats?}], updatedAt}]`.
- [ ] **Step 1: Failing tests**: `vendor files match VERSIONS.md checksums`; `chat page imports only local modules`; `ChatContractTest` — `web chat request with a system message and history streams and its record is found by completion id` (proves the id in SSE chunks equals `RequestRecord.id` and `reused_tokens` is exposed in `GET /requests/{id}`).
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*WebAssetsTest' --tests '*ChatContractTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** — chat list (new, rename, delete), title = first user message cut to 40 chars; model select from `/models`; system instruction field; streaming via `apiStream` with Stop (`AbortController`); after `[DONE]` fetch `/requests/{id}` and show "N Token · X Token/s · Gespräch weiterverwendet" when `reused_tokens > 0`; attachments: `.txt .md .csv .json .log` + code extensions as UTF-8, `.pdf` via pdf.js text (worker from `vendor/pdfjs`), shown as chips with estimated tokens (chars ÷ 4); warn before sending when the estimate exceeds the context reported by the server (if unknown: warn above 6 000 tokens); attachment text sent as a fenced block `` ```<name> `` in the user message. `localStorage` wrapped in try/catch; unavailable → banner "Chats werden nicht gespeichert".
- [ ] **Step 4: Run** `./gradlew :core:test` — Expected: PASS. Manual with DevMain: send, stop, attach a .txt and a .pdf, reload page keeps chats.
- [ ] **Step 5: Commit** `feat: web chat with text and PDF attachments`

### Task 8: App UI – admin password, admin address, keys screen (app)

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/ui/KeysScreen.kt`, `ui/KeysViewModel.kt`
- Modify: `ui/SettingsScreen.kt` + `SettingsViewModel.kt` (rows "Admin-Passwort" set/change/remove dialog; "Weboberfläche" address `http://<ip>:<port>/admin/` with copy + QR), `ui/OverviewScreen.kt` + `OverviewViewModel.kt` (replace `ApiKeyDialog` with "N API-Schlüssel aktiv" → keys screen; no keys → card "Noch kein API-Schlüssel – jetzt anlegen"), `ui/MainActivity.kt` (navigation to the keys screen), `res/values/strings.xml`, `res/values-de/strings.xml`
- Test: `app/src/test/java/com/pocketnode/server/ui/KeysViewModelTest.kt`, `SettingsViewModelTest`, `OverviewViewModelTest`

**Interfaces:**
- Consumes: Task 1 `ApiKeyStore`, Task 5 `AdminStore`.
- Produces: `KeysViewModel` with `keys: StateFlow<List<ApiKey>>`, `fun create(name: String)` → `createdSecret: StateFlow<String?>` (shown once with copy + QR, cleared by `dismissSecret()`), `rename`, `setBlocked`, `delete`.
- [ ] **Step 1: Failing tests**: `create shows the secret once and dismiss clears it`; `duplicate name shows the error text`; `block and delete update the list`; `overview shows the no-key card with zero keys and the count otherwise`; `admin password shorter than 8 is refused with a message`; `settings shows the admin address with the current port`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*KeysViewModelTest' --tests '*SettingsViewModelTest' --tests '*OverviewViewModelTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** with existing patterns (Compose Material 3, `QrCode.kt`, string resources de + en).
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green, lint 0/4.
- [ ] **Step 5: Commit** `feat: app keys screen and admin password setting`

### Task 9: Docs and device test

**Files:** `README.md` (web admin, keys, chat, security notes: HTTP only, Tailscale, old key no longer shown), roadmap table in `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (stage 9 → this spec; 10 images; 11 web search and tools; 12 embeddings), `docs/geraetetest-stufe-9.md` (German, style of stage 8).
- [ ] **Step 1:** Device test covers: update from stage 8 (Open WebUI keeps working, old key listed as „Bisheriger Schlüssel“/"Previous key"); set admin password in the app; sign-in from laptop and phone browser; lock-out after 5 wrong passwords; every page; settings change with restart and port change; create/block/delete a key with curl checks (401 after block); web chat with stop, .txt and .pdf attachments, „Gespräch weiterverwendet“ on follow-ups; an answer containing `<img src=x onerror=alert(1)>` shows as text; App-Testchat still works with zero keys; fresh-install card; „Bitte zurückmelden“ list.
- [ ] **Step 2: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 3: Commit** `docs: stage 9 – web admin, keys, chat, device test`
