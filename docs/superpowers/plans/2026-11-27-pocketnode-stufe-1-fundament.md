# PocketNode Stage 1 (Foundation) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An OpenAI-compatible HTTP server with auth, queue, streaming and error format, fully verified against a test backend and running on the desktop, plus a buildable Android skeleton with CI.

**Architecture:** Two Gradle modules. `:core` is pure Kotlin/JVM and contains the engine contracts, `EngineManager`, the API and tests. `:app` is the Android skeleton and depends on `:core`. In this stage `:app` contains only the manifest and an empty start screen; the real engine follows in Stage 2.

**Tech Stack:** Kotlin 2.x, Gradle (Kotlin DSL, version catalog), Ktor Server (CIO), kotlinx.serialization, kotlinx.coroutines, JUnit 5 with `kotlin-test`, `ktor-server-test-host`, GitHub Actions.

**Spec:** `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (sections 5, 6, 12, 13)

**Scope:** This plan covers Stage 1 of the spec. Stages 2 to 5 each get their own plan because they depend on results on the device.

## Global Constraints

- Package root in both modules: `com.pocketnode.server`
- `applicationId` and `namespace`: `com.pocketnode.server`
- `minSdk = 31`, ABI `arm64-v8a` only
- All versions live in `gradle/libs.versions.toml`. No `latest.release`, no dynamic versions. The implementer picks the current stable version of each when creating it.
- `:core` must not import any `android.*` classes.
- JSON is always produced through kotlinx.serialization, never as a concatenated string.
- All error responses have the format `{"error":{"message":"…","type":"…","code":"…"}}`.
- Queue: exactly 1 running generation, at most 4 waiting.
- `/health` is reachable without a token, everything under `/v1/` only with a token.
- Commit messages in the style `feat: …`, `test: …`, `chore: …`.

## Review Focus

1. **Malformed input:** invalid JSON, missing or empty `messages` → 400 in the error format, no 500. (Test in Task 5)
2. **Cancel while waiting:** A client disconnects while its request is in the queue → the slot is freed, the next request gets its turn. (Test in Task 3)
3. **Backend error mid-stream:** → the stream ends with an error event, the queue is free afterwards, the next request works. (Tests in Task 3 and Task 6)
4. **Unusual auth headers:** lowercase `bearer`, double spaces, wrong scheme, empty token → 401 or success, never 500. (Test in Task 5)
5. **Failed model switch:** Loading throws → 503, the state shows "no model loaded", a later request tries loading again. (Test in Task 3)

---

## File Structure

```text
settings.gradle.kts, build.gradle.kts, gradle/libs.versions.toml, gradlew*, .gitignore
.github/workflows/ci.yml
README.md
core/build.gradle.kts
core/src/main/kotlin/com/pocketnode/server/
  engine/Types.kt             Accelerator, ModelFile, LoadedModel, ChatMessage, GenerationRequest, GenerationEvent
  engine/InferenceBackend.kt  interface
  engine/EngineException.kt   error kinds
  engine/GenerationLimits.kt  max_tokens and stop as a flow operator
  engine/ModelCatalog.kt      interface + InMemoryModelCatalog
  engine/EngineManager.kt     queue, model switching, state
  engine/FakeBackend.kt       test and desktop backend
  api/Dto.kt                  request and response types
  api/RequestMapper.kt        validation, DTO → GenerationRequest
  api/Errors.kt               ApiError, mapping exception → status
  api/Auth.kt                 bearer check
  api/Module.kt               Ktor module with routes
  api/Sse.kt                  streaming response
  api/PocketNodeServer.kt     start/stop with CIO
  DevMain.kt                  desktop start with FakeBackend
core/src/test/kotlin/com/pocketnode/server/…   one test file per source file
app/build.gradle.kts
app/src/main/AndroidManifest.xml
app/src/main/java/com/pocketnode/server/MainActivity.kt
```

---

### Task 1: Project skeleton and CI

**Files:**
- Create: `settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml`, Gradle wrapper, `.gitignore`
- Create: `core/build.gradle.kts`, `core/src/test/kotlin/com/pocketnode/server/SmokeTest.kt`
- Create: `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `app/src/main/java/com/pocketnode/server/MainActivity.kt`
- Create: `.github/workflows/ci.yml`

**Interfaces:**
- Produces: modules `:core` (plugins `kotlin("jvm")`, `kotlin("plugin.serialization")`, JUnit 5 platform, JVM target 17) and `:app` (`implementation(project(":core"))`).

- [ ] **Step 1: Create wrapper, settings, version catalog and `.gitignore`**

`libs.versions.toml` contains entries for: kotlin, agp, ktor, coroutines, serialization-json, junit, compose-bom, activity-compose, core-ktx. `.gitignore`: `.gradle/`, `build/`, `local.properties`, `.idea/`, `*.iml`.

- [ ] **Step 2: Create `:core` with a smoke test**

```kotlin
class SmokeTest {
    @Test fun `core module runs tests`() = assertEquals(4, 2 + 2)
}
```

- [ ] **Step 3: Run the test**

Run: `./gradlew :core:test`
Expected: `BUILD SUCCESSFUL`, 1 test passed

- [ ] **Step 4: Create `:app`**

`build.gradle.kts`: `compileSdk` and `targetSdk` current stable API, `minSdk = 31`, `abiFilters += "arm64-v8a"`, Compose via the Kotlin Compose compiler plugin, `versionName = "0.1.0"`.

Manifest: permissions `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `WAKE_LOCK`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. Inside `<application>`: `uses-native-library` for `libvndksupport.so`, `libOpenCL.so`, `libOpenCL-pixel.so`, each with `android:required="false"`. `android:allowBackup="false"`. No service entry yet.

`MainActivity`: Compose screen with the text "PocketNode" and the line "Stage 1: server core, no engine yet".

- [ ] **Step 5: Create CI**

`ci.yml`: triggers `push` and `pull_request`. One job on `ubuntu-latest` with JDK 17 and `gradle/actions/setup-gradle`: `./gradlew :core:test :app:assembleDebug`, then upload `app/build/outputs/apk/debug/*.apk` as an artifact and the test reports on failure.

- [ ] **Step 6: Commit**

```bash
git add -A && git commit -m "chore: project skeleton with :core, :app and CI"
```

Note: `:app:assembleDebug` needs the Android SDK and is only checked in CI. Locally `./gradlew :core:test` is enough.

---

### Task 2: Engine contracts, limits and FakeBackend

**Files:**
- Create: `engine/Types.kt`, `engine/InferenceBackend.kt`, `engine/EngineException.kt`, `engine/GenerationLimits.kt`, `engine/FakeBackend.kt`
- Test: `engine/GenerationLimitsTest.kt`, `engine/FakeBackendTest.kt`

**Interfaces:**
- Produces:

```kotlin
enum class Accelerator { CPU, GPU, NPU }
data class ModelFile(val id: String, val path: String, val sizeBytes: Long)
data class LoadedModel(val id: String, val accelerator: Accelerator, val contextTokens: Int)

enum class Role { SYSTEM, USER, ASSISTANT }
data class ChatMessage(val role: Role, val text: String)
data class Sampling(val temperature: Double? = null, val topP: Double? = null, val topK: Int? = null)
data class GenerationRequest(
    val messages: List<ChatMessage>,
    val maxTokens: Int? = null,
    val sampling: Sampling = Sampling(),
    val stop: List<String> = emptyList(),
)
enum class FinishReason { STOP, LENGTH }
data class Usage(val promptTokens: Int, val completionTokens: Int)
sealed interface GenerationEvent {
    data class Token(val text: String) : GenerationEvent
    data class Done(val reason: FinishReason, val usage: Usage?) : GenerationEvent
}

interface InferenceBackend {
    val name: String
    val supported: Set<Accelerator>
    suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int): LoadedModel
    fun generate(request: GenerationRequest): Flow<GenerationEvent>   // always ends with exactly one Done
    suspend fun unload()
}

sealed class EngineException(message: String) : Exception(message) {
    class QueueFull(val retryAfterSeconds: Int) : EngineException
    class ModelNotFound(val modelId: String) : EngineException
    class ModelNotLoaded(val modelId: String) : EngineException      // another model requested, switching off
    class NoModelAvailable : EngineException                          // nothing loaded, nothing installed
    class ModelLoadFailed(val modelId: String, cause: Throwable) : EngineException
    class Unavailable(val reason: String, val retryAfterSeconds: Int) : EngineException
    class ContextLengthExceeded(val limitTokens: Int) : EngineException
}

fun Flow<GenerationEvent>.withLimits(maxTokens: Int?, stop: List<String>): Flow<GenerationEvent>

class FakeBackend(
    val tokens: List<String> = listOf("Hello", " from", " PocketNode", "."),
    val tokenDelayMs: Long = 0,
    val failLoadFor: Set<String> = emptySet(),        // model IDs whose load throws
    val failAfterTokens: Int? = null,                 // throws IllegalStateException after n tokens
    override val supported: Set<Accelerator> = setOf(Accelerator.CPU, Accelerator.GPU),
) : InferenceBackend {
    val loadCalls: List<String>                       // loaded model IDs in order
    val activeGenerations: Int                        // currently running generate flows
}
```

`FakeBackend.load` returns the requested accelerator if it is in `supported`, otherwise `CPU`. `contextTokens = 4096`. `Usage` in `Done`: `promptTokens` = sum of the word counts of all messages, `completionTokens` = number of emitted tokens.

`withLimits` counts every `Token` event as one token.

- [ ] **Step 1: Write tests for `withLimits`**

```kotlin
@Test fun `stops after maxTokens with LENGTH`()        // 4 tokens, maxTokens=2 → 2 tokens, Done(LENGTH)
@Test fun `passes through without limits`()            // 4 tokens, Done(STOP) unchanged
@Test fun `cuts at stop sequence inside one token`()   // ["ab", "cXd"], stop=["X"] → text "abc", Done(STOP)
@Test fun `cuts at stop sequence spanning two tokens`()// ["Hel", "lo EN", "D more"], stop=["END"] → text "Hello ", Done(STOP)
@Test fun `does not hold back text forever`()          // stop=["XYZ"], tokens without a match → full text arrives
@Test fun `maxTokens zero yields only Done LENGTH`()
```

Each test checks the concatenated text of all `Token` events and the last event.

- [ ] **Step 2: Verify the failure**

Run: `./gradlew :core:test --tests '*GenerationLimitsTest'`
Expected: FAIL, `withLimits` not defined

- [ ] **Step 3: Implement types, interface, exceptions and `withLimits`**

Approach for `stop`: buffer text and pass on only the part that can no longer be the start of a stop sequence (buffer length at most the longest stop sequence minus 1). Emit the remainder at the end. The `Usage` of the original `Done` is kept; on an early end, `usage = null`.

- [ ] **Step 4: Write and implement tests for `FakeBackend`**

```kotlin
@Test fun `emits configured tokens then Done STOP`()
@Test fun `load records calls and reports accelerator`()      // preferred=NPU → CPU
@Test fun `load throws for ids in failLoadFor`()
@Test fun `throws after failAfterTokens`()
@Test fun `activeGenerations returns to zero after cancel`()  // tokenDelayMs=50, cancel after the first token
```

- [ ] **Step 5: Run all tests**

Run: `./gradlew :core:test`
Expected: PASS

- [ ] **Step 6: Commit**

```bash
git add -A && git commit -m "feat: engine contracts, limits and FakeBackend"
```

---

### Task 3: ModelCatalog and EngineManager

**Files:**
- Create: `engine/ModelCatalog.kt`, `engine/EngineManager.kt`
- Test: `engine/EngineManagerTest.kt`

**Interfaces:**
- Consumes: everything from Task 2
- Produces:

```kotlin
interface ModelCatalog {
    fun list(): List<ModelFile>
    fun find(id: String): ModelFile?
}
class InMemoryModelCatalog(models: List<ModelFile>) : ModelCatalog

fun interface AdmissionGate {
    fun rejection(): EngineException.Unavailable?     // null = admit the request
    companion object { val Open = AdmissionGate { null } }
}

data class EngineConfig(
    val maxWaiting: Int = 4,
    val autoSwitch: Boolean = true,
    val preferred: Accelerator = Accelerator.GPU,
    val cpuThreads: Int = 4,
    val queueRetryAfterSeconds: Int = 5,
)

data class EngineState(
    val loaded: LoadedModel? = null,
    val loading: String? = null,       // model ID while loading
    val running: Boolean = false,
    val waiting: Int = 0,
    val lastError: String? = null,
)

class EngineManager(
    private val backend: InferenceBackend,
    private val catalog: ModelCatalog,
    private val config: EngineConfig = EngineConfig(),
    private val gate: AdmissionGate = AdmissionGate.Open,
) {
    val state: StateFlow<EngineState>
    fun generate(modelId: String?, request: GenerationRequest): Flow<GenerationEvent>
    suspend fun load(modelId: String)
    suspend fun unload()
}
```

Rules for `generate` (cold flow, all checks happen on collection):

1. `gate.rejection()` returns something → throw it.
2. A generation is already running and `maxWaiting` requests are already waiting → `QueueFull(queueRetryAfterSeconds)`.
3. Otherwise enqueue (FIFO). `state.waiting` counts the waiting requests.
4. When its turn comes: determine the target model. `modelId == null` → the loaded model; if none is loaded, the first one from `catalog.list()`; if the catalog is empty → `NoModelAvailable`.
5. `modelId` not in the catalog → `ModelNotFound`.
6. Target model is not the loaded one: load it if `autoSwitch` is on, otherwise `ModelNotLoaded`. If nothing at all is loaded, load regardless of `autoSwitch`.
7. Loading throws → `backend.unload()`, `state.loaded = null`, `lastError` set, `ModelLoadFailed`.
8. Pass on `backend.generate(request).withLimits(request.maxTokens, request.stop)`.
9. On end, error or cancellation, release the slot, even if the request was still waiting.

- [ ] **Step 1: Write tests**

All tests use `runTest` and `FakeBackend`. Catalog: `m1`, `m2`.

```kotlin
@Test fun `loads first catalog model when nothing loaded and model is null`()
@Test fun `unknown model throws ModelNotFound`()
@Test fun `empty catalog throws NoModelAvailable`()
@Test fun `switches model when autoSwitch is on`()             // m1, then m2 → loadCalls == [m1, m2]
@Test fun `autoSwitch off throws ModelNotLoaded for other model`()
@Test fun `runs one generation at a time`()                    // 3 parallel requests, activeGenerations never > 1
@Test fun `serves waiting requests in arrival order`()
@Test fun `sixth concurrent request throws QueueFull`()        // 1 running + 4 waiting, no. 6 → QueueFull(5)
@Test fun `cancelled waiting request frees its slot`()         // Review Focus 2
@Test fun `cancelled running request stops backend and serves next`()
@Test fun `backend failure mid stream frees the queue`()       // Review Focus 3: failAfterTokens=1, then a normal request
@Test fun `failed load leaves no model loaded and retries later`() // Review Focus 5: failLoadFor={m2}
@Test fun `gate rejection throws Unavailable before queueing`() // state.waiting stays 0
@Test fun `applies maxTokens and stop from request`()
@Test fun `state reflects loading running and waiting`()
```

- [ ] **Step 2: Verify the failure**

Run: `./gradlew :core:test --tests '*EngineManagerTest'`
Expected: FAIL, `EngineManager` not defined

- [ ] **Step 3: Implement `ModelCatalog`, `InMemoryModelCatalog` and `EngineManager`**

Approach: a `Mutex` for the running generation plus a counter for waiters, incremented before `lock()` and decremented in `finally`. Kotlin's `Mutex` is fair, which gives the FIFO order.

- [ ] **Step 4: Run tests**

Run: `./gradlew :core:test --tests '*EngineManagerTest'`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add -A && git commit -m "feat: EngineManager with queue and model switching"
```

---

### Task 4: API types and request mapping

**Files:**
- Create: `api/Dto.kt`, `api/RequestMapper.kt`, `api/Errors.kt`
- Test: `api/RequestMapperTest.kt`, `api/DtoTest.kt`

**Interfaces:**
- Consumes: `GenerationRequest`, `ChatMessage`, `Role`, `Sampling`, `EngineException`
- Produces:

```kotlin
val ApiJson: Json   // ignoreUnknownKeys = true, encodeDefaults = true, explicitNulls = false

@Serializable data class ChatCompletionRequest(
    val model: String? = null,
    val messages: List<MessageDto> = emptyList(),
    val stream: Boolean = false,
    @SerialName("max_tokens") val maxTokens: Int? = null,
    @SerialName("max_completion_tokens") val maxCompletionTokens: Int? = null,
    val temperature: Double? = null,
    @SerialName("top_p") val topP: Double? = null,
    @SerialName("top_k") val topK: Int? = null,
    val stop: JsonElement? = null,              // string or array of strings
    val n: Int? = null,
    val tools: JsonElement? = null,
    @SerialName("stream_options") val streamOptions: StreamOptions? = null,
)
@Serializable data class MessageDto(val role: String, val content: JsonElement? = null)
@Serializable data class StreamOptions(@SerialName("include_usage") val includeUsage: Boolean = false)

// Response types: ChatCompletionResponse, Choice, AssistantMessage, UsageDto,
// ChatCompletionChunk, ChunkChoice, Delta, ModelList, ModelItem, HealthResponse,
// ErrorBody(error: ErrorDetail(message, type, code))

class ApiError(val status: Int, val type: String, val code: String, message: String,
               val retryAfterSeconds: Int? = null) : Exception(message)

fun ChatCompletionRequest.toGenerationRequest(): GenerationRequest   // throws ApiError(400, …)
fun Throwable.toApiError(): ApiError
```

Fixed values in the responses: `object` is `chat.completion`, `chat.completion.chunk`, `list` or `model`; `owned_by` is `pocketnode`; `id` is `chatcmpl-<UUID>`; `created` is the Unix time in seconds.

`HealthResponse`: `status` (`ok`, `loading`, `no_model`, `unavailable`), `model`, `accelerator` (lowercase), `queue`, `thermal` (nullable), `version`.

Rules for `toGenerationRequest`:

| Input | Result |
|---|---|
| `messages` empty | 400 `invalid_request_error` / `messages_required` |
| Role not `system`, `user`, `assistant` | 400 / `unsupported_role` |
| `content` is a string | Text |
| `content` is an array of `{"type":"text","text":…}` | Texts joined with `\n` |
| `content` contains another type or is missing | 400 / `unsupported_content` |
| `n > 1` | 400 / `unsupported_parameter` |
| `tools` set and not an empty array | 400 / `unsupported_parameter` |
| `max_tokens` and `max_completion_tokens` | `max_completion_tokens` wins |
| Token limit negative | 400 / `invalid_max_tokens` |
| `stop` string | List with one entry; empty strings are removed |
| `stop` array with more than 4 entries | 400 / `invalid_stop` |
| `temperature` outside 0..2, `top_p` outside 0..1 | 400 / `invalid_sampling` |

Mapping in `toApiError`:

| Exception | Status | type | code | Retry-After |
|---|---|---|---|---|
| `ApiError` | unchanged | | | |
| `QueueFull` | 429 | `rate_limit_error` | `queue_full` | yes |
| `ModelNotFound` | 404 | `invalid_request_error` | `model_not_found` | |
| `ModelNotLoaded` | 400 | `invalid_request_error` | `model_not_loaded` | |
| `NoModelAvailable` | 503 | `server_error` | `no_model` | |
| `ModelLoadFailed` | 503 | `server_error` | `model_load_failed` | |
| `Unavailable` | 503 | `server_error` | `unavailable` | yes |
| `ContextLengthExceeded` | 400 | `invalid_request_error` | `context_length_exceeded` | |
| `SerializationException` and Ktor's `BadRequestException` | 400 | `invalid_request_error` | `invalid_json` | |
| anything else | 500 | `server_error` | `internal_error` | |

The message for 500 is fixed as "Internal error"; the cause goes only to the log.

- [ ] **Step 1: Write tests**

`RequestMapperTest`: one test per row of the rules table, plus `maps roles and sampling into GenerationRequest` and `ignores unknown fields`.
`DtoTest`: `chunk serializes without null fields`, `response has fixed object values`, `toApiError` for each row of the mapping table.

- [ ] **Step 2: Verify the failure**

Run: `./gradlew :core:test --tests '*api*'`
Expected: FAIL, types not defined

- [ ] **Step 3: Implement `Dto.kt`, `RequestMapper.kt`, `Errors.kt`**

- [ ] **Step 4: Run tests**

Run: `./gradlew :core:test --tests '*api*'`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add -A && git commit -m "feat: API types, validation and error mapping"
```

---

### Task 5: Ktor module with auth, health, models and non-streamed chat

**Files:**
- Create: `api/Auth.kt`, `api/Module.kt`
- Test: `api/ModuleTest.kt`

**Interfaces:**
- Consumes: `EngineManager`, `ModelCatalog`, everything from Task 4
- Produces:

```kotlin
class ApiDeps(
    val engine: EngineManager,
    val catalog: ModelCatalog,
    val apiKey: () -> String?,              // null = auth disabled
    val corsEnabled: () -> Boolean = { false },
    val thermal: () -> String? = { null },
    val version: String = "0.1.0",
)

fun Application.pocketNodeModule(deps: ApiDeps)

fun checkBearer(header: String?, expected: String): Boolean
```

`checkBearer`: scheme compared case-insensitively, any number of spaces between scheme and token, comparison with `MessageDigest.isEqual` on the UTF-8 bytes.

If the token is missing or wrong: 401, `type = "authentication_error"`, `code = "invalid_api_key"`, header `WWW-Authenticate: Bearer`.

Size limit for request bodies: 4 MiB, above that 413 with `code = "request_too_large"`.

`/health` status: `loading` if `state.loading != null`; otherwise `ok` if a model is loaded; otherwise `no_model`.

CORS: If `corsEnabled()` is true, all origins and the headers `Authorization` and `Content-Type` are allowed.

- [ ] **Step 1: Write tests**

With `testApplication`, `FakeBackend`, catalog `m1`/`m2`, API key `test-key`.

```kotlin
@Test fun `health works without token and reports no_model`()
@Test fun `health reports ok model and accelerator after first chat`()
@Test fun `models requires token`()                              // 401 + error format + WWW-Authenticate
@Test fun `models lists catalog`()                               // ids [m1, m2], owned_by pocketnode
@Test fun `auth accepts lowercase scheme and extra spaces`()     // Review Focus 4
@Test fun `auth rejects wrong scheme empty token and wrong key`()// Review Focus 4, 401 each
@Test fun `auth disabled when apiKey is null`()
@Test fun `chat returns completion`()                            // content "Hello from PocketNode.", finish_reason stop, usage set
@Test fun `chat with max_tokens 2 returns finish_reason length`()
@Test fun `chat with unknown model returns 404 model_not_found`()
@Test fun `invalid json returns 400 invalid_json`()              // Review Focus 1
@Test fun `missing messages returns 400 messages_required`()     // Review Focus 1
@Test fun `empty body returns 400`()                             // Review Focus 1
@Test fun `oversized body returns 413`()
@Test fun `queue full returns 429 with Retry-After 5`()
@Test fun `gate rejection returns 503 with Retry-After`()
@Test fun `unknown route returns 404 in error format`()
@Test fun `cors headers only when enabled`()
```

- [ ] **Step 2: Verify the failure**

Run: `./gradlew :core:test --tests '*ModuleTest'`
Expected: FAIL, `pocketNodeModule` not defined

- [ ] **Step 3: Implement `Auth.kt` and `Module.kt`**

Approach: `ContentNegotiation` with `ApiJson`, `StatusPages` calls `toApiError()` and sets `Retry-After` where needed. The auth check runs as a route interceptor for `/v1`. The non-streamed chat collects `engine.generate(...)`. With `stream = true` this task still answers 400 `unsupported_parameter`; Task 6 replaces that.

- [ ] **Step 4: Run tests**

Run: `./gradlew :core:test --tests '*ModuleTest'`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add -A && git commit -m "feat: HTTP API with auth, health, models and chat"
```

---

### Task 6: Streaming via SSE

**Files:**
- Create: `api/Sse.kt`
- Modify: `api/Module.kt` (`stream = true` branch)
- Test: `api/SseTest.kt`

**Interfaces:**
- Consumes: `ChatCompletionChunk`, `EngineManager.generate`
- Produces:

```kotlin
suspend fun ApplicationCall.respondChatStream(
    events: Flow<GenerationEvent>,
    completionId: String,
    model: String,
    includeUsage: Boolean,
)
```

Flow of the stream, each line as `data: <json>\n\n`:

1. Chunk with `delta = {"role":"assistant","content":""}`
2. One chunk per token with `delta = {"content":"…"}`
3. Chunk with empty `delta` and `finish_reason` (`stop` or `length`)
4. Only with `includeUsage`: chunk with `choices = []` and `usage`
5. `data: [DONE]`

Headers: `Content-Type: text/event-stream`, `Cache-Control: no-cache`, `X-Accel-Buffering: no`. Flush after every event.

Errors **before** the first event (queue full, model missing) produce a normal error response with a status code. To achieve this, the first event is collected before the response begins. Errors **after** the stream has begun produce an event `data: {"error":{…}}` in the error format, after which the stream ends without `[DONE]`.

- [ ] **Step 1: Write tests**

```kotlin
@Test fun `stream has role chunk content chunks finish chunk and DONE`()
@Test fun `stream content concatenates to full text`()            // "Hello from PocketNode."
@Test fun `all chunks share id and model`()
@Test fun `stream with max_tokens 2 ends with finish_reason length`()
@Test fun `include_usage adds usage chunk before DONE`()
@Test fun `no usage chunk by default`()
@Test fun `queue full before stream start returns 429 json not sse`()
@Test fun `unknown model before stream start returns 404 json`()
@Test fun `backend failure mid stream emits error event and no DONE`()   // Review Focus 3
@Test fun `request after mid stream failure succeeds`()                   // Review Focus 3
@Test fun `client disconnect stops generation`()   // tokenDelayMs=50, abort the response after the first chunk,
                                                   // then backend.activeGenerations == 0
```

- [ ] **Step 2: Verify the failure**

Run: `./gradlew :core:test --tests '*SseTest'`
Expected: FAIL (`stream = true` still returns 400)

- [ ] **Step 3: Implement `Sse.kt` and hook it into `Module.kt`**

- [ ] **Step 4: Run all tests**

Run: `./gradlew :core:test`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add -A && git commit -m "feat: SSE streaming with cancellation and error events"
```

---

### Task 7: Server start, desktop run and README

**Files:**
- Create: `api/PocketNodeServer.kt`, `DevMain.kt`, `README.md`
- Modify: `core/build.gradle.kts` (plugin `application`, `mainClass = "com.pocketnode.server.DevMainKt"`)
- Test: `api/PocketNodeServerTest.kt`

**Interfaces:**
- Consumes: `pocketNodeModule`, `ApiDeps`
- Produces:

```kotlin
class PocketNodeServer(private val deps: ApiDeps, private val host: String = "0.0.0.0", private val port: Int = 8080) {
    val isRunning: Boolean
    fun start()          // second call has no effect
    fun stop()           // grace period 1 s, timeout 3 s; no effect without a running server
    val boundPort: Int   // actual port, important with port = 0
}

fun generateApiKey(): String   // "pn-" + 32 random bytes as URL-safe Base64 without padding (SecureRandom)
```

`DevMain`: starts the server with `FakeBackend(tokenDelayMs = 40)` and the catalog `fake-small`, `fake-large`. Port from `POCKETNODE_PORT` (default 8080), key from `POCKETNODE_API_KEY` or newly generated. Prints address and key to the console.

- [ ] **Step 1: Write tests**

```kotlin
@Test fun `starts on free port and answers health`()     // port = 0, real HTTP call with java.net.http.HttpClient
@Test fun `start twice is a no-op`()
@Test fun `stop releases the port`()                     // afterwards a new server can start on the same port
@Test fun `generateApiKey has prefix and is unique`()    // starts with "pn-", length ≥ 40, two calls differ
```

- [ ] **Step 2: Verify the failure**

Run: `./gradlew :core:test --tests '*PocketNodeServerTest'`
Expected: FAIL, `PocketNodeServer` not defined

- [ ] **Step 3: Implement `PocketNodeServer`, `generateApiKey` and `DevMain`**

- [ ] **Step 4: Run tests**

Run: `./gradlew :core:test`
Expected: PASS

- [ ] **Step 5: Cross-check by hand**

```bash
POCKETNODE_API_KEY=dev ./gradlew :core:run &
curl -s localhost:8080/health
curl -s localhost:8080/v1/models -H "Authorization: Bearer dev"
curl -sN localhost:8080/v1/chat/completions -H "Authorization: Bearer dev" \
  -H "Content-Type: application/json" \
  -d '{"model":"fake-small","stream":true,"messages":[{"role":"user","content":"Hi"}]}'
```

Expected: `/health` returns JSON with `"status":"no_model"`, `/v1/models` two entries, the stream ends with `data: [DONE]`.

- [ ] **Step 6: Write the README**

In English. Contents: short description from the template, project status ("Stage 1 of 5: server core with a fake backend, no on-device inference yet"), module layout, desktop start with the three `curl` commands, table of endpoints and error codes, pointer to spec and plan, note on the NPU on the Tensor G2 with a pointer to section 9 of the spec.

- [ ] **Step 7: Commit**

```bash
git add -A && git commit -m "feat: server start, desktop run and README"
```

---

## End of the stage

- [ ] `./gradlew :core:test` is green
- [ ] CI is green, the debug APK is available as an artifact
- [ ] The desktop run from Task 7 works
- [ ] Optional: connect Open WebUI to the desktop run and hold a chat

The plan for Stage 2 follows (LiteRT-LM backend, service, overview).
