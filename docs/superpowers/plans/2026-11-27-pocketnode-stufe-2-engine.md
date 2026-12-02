# PocketNode Stage 2 (Engine) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A real model answers through the API: first on the desktop (CPU), then as an Android app with a foreground service and an overview on the Pixel 7 Pro (GPU, CPU as fallback).

**Architecture:** `LiteRtLmBackend` lives in `:core` and is compiled against `litertlm-jvm`. The Android library `litertlm-android` has the same classes, and `:app` brings it along at runtime. This way the same backend runs on the desktop and can be verified there with a real model. `:app` gets settings (DataStore), an app container, the foreground service and three screens.

**Tech Stack:** as in Stage 1, plus LiteRT-LM 0.20.0 (`litertlm-jvm`, `litertlm-android`), AndroidX DataStore, Lifecycle/ViewModel, Navigation Compose, ZXing Core (QR code).

**Spec:** `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (sections 5, 6, 7, 10, 11, 13)

**Scope:** Stage 2 of the spec, plus the open items from the Stage 1 review. Not included: RAM check, thermals, autostart, battery exemption, download, idle unloading (Stage 3), NPU test (Stage 4).

## Global Constraints

- All constraints from the Stage 1 plan still apply (package `com.pocketnode.server`, `minSdk = 31`, `arm64-v8a` only, pinned versions, `:core` without `android.*`, JSON only via kotlinx.serialization, OpenAI error format).
- LiteRT-LM is pinned to **0.20.0**, the same version for `litertlm-jvm` and `litertlm-android`.
- The UI, the notification and `/health` always show the accelerator that is **actually active**, never the requested one.
- The server never starts without an API key, unless the "Turn off authentication" switch has been set deliberately.
- JNI calls of LiteRT-LM block. They never run on the main thread and never on Ktor's threads.
- UI texts live in `strings.xml`, German (`values-de`) and English (`values`).
- Everything that can be verified without a device has JVM tests. What can only be verified on the device is in the checklist in Task 7.

## Verified facts about LiteRT-LM 0.20.0

Read from the library's classes, not from the documentation:

```kotlin
EngineConfig(modelPath: String, backend: Backend, visionBackend: Backend?, audioBackend: Backend?,
             maxNumTokens: Int?, maxNumImages: Int?, cacheDir: String?, …)
Backend.CPU(threadCount: Int?, …)   Backend.GPU()   Backend.NPU(nativeLibraryDir: String)
Engine(config).initialize()         engine.createConversation(config)      engine.close()
ConversationConfig(systemInstruction: Contents?, initialMessages: List<Message>, tools, samplerConfig: SamplerConfig?,
                   …, maxOutputToken: Int?, …)
SamplerConfig(topK: Int, topP: Double, temperature: Double, seed: Int)
Message.system(String)  Message.user(String)  Message.model(String)       Role: SYSTEM, USER, MODEL, TOOL
conversation.sendMessageAsync(message: Message): Flow<Message>            // text in contents as Content.Text
conversation.cancelProcess()        conversation.close()
conversation.getBenchmarkInfo(): BenchmarkInfo   // lastPrefillTokenCount, lastDecodeTokenCount,
                                                 // lastDecodeTokensPerSecond, maxNumTokens
```

`litertlm-jvm` contains native libraries for Linux x86_64 and aarch64, macOS and Windows. On Hugging Face, `litert-community` offers freely downloadable models (e.g. `granite-4.0-350m-litert-lm`, `gemma-4-E2B-it-litert-lm`).

## Review Focus

1. **GPU start fails:** `Backend.GPU()` throws during initialization → load on the CPU, `LoadedModel.accelerator == CPU`, the request is answered. If the CPU fails too → `ModelLoadFailed`. (Test in Task 2)
2. **Last message is not from the user** (e.g. ends with `assistant`, or only `system`) → 400 `last_message_must_be_user`, no engine crash. (Tests in Task 1 and Task 2)
3. **Model file disappears or is broken:** file deleted after startup, 0 bytes, wrong format → 503 `model_load_failed` without a file path in the message, the server keeps running. (Tests in Task 1 and Task 3)
4. **Service restart by the system** (`onStartCommand` with `intent == null`) → the server starts with the stored settings, not with default values. Port in use → the notification shows the error, no crash. (Test in Task 5)
5. **Import aborts or name collides:** an aborted copy leaves no half-written `.litertlm` file in the catalog; a file of the same name is not silently overwritten. (Test in Task 4)

---

## File Structure

```text
core/src/main/kotlin/com/pocketnode/server/
  engine/Types.kt                 + GenerationEvent.Started
  engine/EngineManager.kt         Started event, tokens/s, unload when loading is cancelled
  engine/DirectoryModelCatalog.kt model folder as a catalog
  engine/litert/LiteRtMapping.kt  GenerationRequest → ConversationConfig + last message
  engine/litert/LiteRtRuntime.kt  thin interface over Engine/Conversation (replaceable for tests)
  engine/litert/LiteRtLmBackend.kt
  hardware/CpuTopology.kt         fast cores from maximum frequencies
  api/Module.kt, Sse.kt, RequestMapper.kt, Errors.kt   review items from Stage 1
  api/ServerLog.kt                log interface
  DevMain.kt                      real model folder via POCKETNODE_MODELS_DIR
app/src/main/java/com/pocketnode/server/
  PocketNodeApp.kt                Application + AppContainer
  settings/Settings.kt, SettingsStore.kt
  models/ModelImporter.kt
  hardware/DeviceInfo.kt          read SoC, RAM, addresses, core frequencies
  service/PocketNodeService.kt, ServerController.kt, Notifications.kt
  ui/MainActivity.kt, OverviewScreen.kt, ModelsScreen.kt, SettingsScreen.kt, viewmodels, QrCode.kt
app/src/main/res/values/strings.xml, values-de/strings.xml
app/src/test/java/…               JVM tests for SettingsStore, ModelImporter, ServerController
docs/geraetetest-stufe-2.md       checklist for the Pixel 7 Pro
```

---

### Task 1: Open items from the Stage 1 review

**Files:**
- Modify: `engine/Types.kt`, `engine/EngineManager.kt`, `engine/GenerationLimits.kt`, `engine/FakeBackend.kt`
- Modify: `api/Module.kt`, `api/Sse.kt`, `api/RequestMapper.kt`, `api/Errors.kt`, `DevMain.kt`
- Create: `api/ServerLog.kt`
- Modify: `.github/workflows/ci.yml`
- Test: extend existing test files

**Interfaces:**
- Produces:

```kotlin
// Types.kt: first event of every generation, after loading and before the first token
data class Started(val model: LoadedModel) : GenerationEvent

// EngineState: new
val lastTokensPerSecond: Double? = null     // of the last completed generation

// ServerLog.kt
fun interface ServerLog {
    fun log(level: Level, message: String, error: Throwable?)
    enum class Level { INFO, WARN, ERROR }
    companion object { val Stderr: ServerLog }      // writes "LEVEL message" and the stack trace to System.err
}
// ApiDeps: new
val log: ServerLog = ServerLog.Stderr
```

Changes in detail:

| Item | Decision |
|---|---|
| Auth | All routes under `/v1` live in one block with a route-wide plugin that **throws** `ApiError(401, …)` when the key is missing. `requireAuth` per route is dropped. |
| Model name | `EngineManager.generate` sends `Started(model)` as the first event. `Module.kt` and `Sse.kt` take the model name from it. The parameter `model: () -> String` of `respondChatStream` is dropped. `withLimits` passes `Started` through unchanged and does not count it. |
| Usage when truncated | Stays as in Stage 1: if `withLimits` truncates because of a stop sequence, `usage` is missing. For `max_tokens`, `LiteRtLmBackend` enforces the limit in the engine itself and delivers `usage` (Task 2). The limitation goes into the README. |
| Load error | `model_load_failed` answers with the fixed message "Model '<id>' could not be loaded". The cause goes to `ServerLog`. |
| Cancel while loading | If `backend.load` is cancelled, `EngineManager` calls `backend.unload()` (in `NonCancellable`). |
| `n` | `n < 1` → 400 `unsupported_parameter`. |
| Role `developer` | is treated like `system`. |
| Last message | If the last message is not from `user` → 400 `last_message_must_be_user`. |
| Logging | `application.log` is replaced by `deps.log`. |
| Tokens/s | `EngineManager` measures tokens and duration from the first token to `Done` and writes `lastTokensPerSecond`. With fewer than 2 tokens the old value stays. |
| `DevMain` | binds to `127.0.0.1` unless `POCKETNODE_HOST` is set. |
| CI | `actions/checkout`, `setup-java`, `upload-artifact`, `gradle/actions/setup-gradle` to the current major version. Triggers: `push` only on `main`, plus `pull_request`. Additionally `:app:testDebugUnitTest`. |

- [ ] **Step 1: Write tests**

```kotlin
// EngineManagerTest
@Test fun `first event is Started with the loaded model`()
@Test fun `cancelled load unloads the backend`()            // FakeBackend gets loadDelayMs and unloadCalls
@Test fun `lastTokensPerSecond is set after a generation`() // tokenDelayMs=10, 4 tokens → value between 50 and 200
// GenerationLimitsTest
@Test fun `Started passes through and is not counted`()
// RequestMapperTest
@Test fun `n below one is rejected`()
@Test fun `developer role maps to SYSTEM`()
@Test fun `last message from assistant is rejected`()       // code last_message_must_be_user
@Test fun `only system message is rejected`()
// ModuleTest
@Test fun `every v1 route rejects a missing key`()          // walks through all registered routes under /v1, expects 401
@Test fun `model load failure hides the cause and logs it`()// message contains neither "intentionally" nor a path; log has 1 ERROR
@Test fun `response model name comes from the Started event`()
```

`every v1 route rejects a missing key` reads the routes from the application's routing tree, so that a new route without auth breaks the test.

- [ ] **Step 2: Verify the failure**

Run: `./gradlew :core:test`
Expected: FAIL, the new tests fail or do not compile

- [ ] **Step 3: Implement the changes**

- [ ] **Step 4: Run tests**

Run: `./gradlew :core:test`
Expected: PASS, all 107 existing tests plus the new ones

- [ ] **Step 5: Adjust the CI file and commit**

```bash
git add -A && git commit -m "fix: open items from the Stage 1 review"
```

---

### Task 2: LiteRtLmBackend

**Files:**
- Modify: `gradle/libs.versions.toml`, `core/build.gradle.kts` (`compileOnly` and `testImplementation` for `litertlm-jvm`)
- Create: `engine/litert/LiteRtMapping.kt`, `engine/litert/LiteRtRuntime.kt`, `engine/litert/LiteRtLmBackend.kt`
- Test: `engine/litert/LiteRtMappingTest.kt`, `engine/litert/LiteRtLmBackendTest.kt`, `engine/litert/LiteRtRealModelTest.kt`

**Interfaces:**
- Consumes: `InferenceBackend`, `GenerationRequest`, `GenerationEvent`, `EngineException`
- Produces:

```kotlin
// LiteRtMapping.kt: pure functions
data class ConversationPlan(
    val systemInstruction: String?,           // all system messages, joined with "\n\n"
    val history: List<ChatMessage>,           // all non-system messages except the last one
    val lastUserText: String,
    val sampler: SamplerValues?,              // null = model defaults
    val maxOutputTokens: Int?,
)
data class SamplerValues(val topK: Int, val topP: Double, val temperature: Double, val seed: Int)
fun GenerationRequest.toConversationPlan(): ConversationPlan   // throws IllegalArgumentException if the last message is not USER

// LiteRtRuntime.kt: the only place that touches LiteRT-LM classes
interface LiteRtRuntime {
    /** Blocking. Throws on errors. */
    fun open(modelPath: String, accelerator: Accelerator, cpuThreads: Int, cacheDir: String?, maxTokens: Int?): LiteRtSession
}
interface LiteRtSession : AutoCloseable {
    val contextTokens: Int
    /** Cold flow of text chunks. Cancellation calls cancelProcess(). At the end delivers the token counts. */
    fun generate(plan: ConversationPlan, onDone: (promptTokens: Int?, completionTokens: Int?) -> Unit): Flow<String>
}
object RealLiteRtRuntime : LiteRtRuntime

// LiteRtLmBackend.kt
class LiteRtLmBackend(
    private val runtime: LiteRtRuntime = RealLiteRtRuntime,
    private val cacheDir: String? = null,
    private val maxTokens: Int? = null,
    private val log: ServerLog = ServerLog.Stderr,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) : InferenceBackend {
    override val name = "LiteRT-LM"
    override val supported = setOf(Accelerator.CPU, Accelerator.GPU)
}
```

Rules:

- **Sampler:** If `temperature`, `topP` and `topK` are all `null`, then `sampler = null`. Otherwise missing values are filled in: `topK = 40`, `topP = 0.95`, `temperature = 1.0`, `seed = 0`.
- **Loading:** The requested accelerator first. If `open` throws on `GPU`, the error is logged as WARN and `CPU` is tried. If that throws too, the second exception propagates. `NPU` is treated like `GPU` (not in `supported`, so GPU first).
- **Unloading:** closes the session. A previously loaded model is closed before the new one loads.
- **Generating:** One new conversation per request, closed at the end. `maxOutputTokens` goes to the engine as `maxOutputToken`. `Done.usage` comes from `onDone` if both values are present, otherwise `null`. `Done.reason` is `LENGTH` if `completionTokens >= maxOutputTokens`, otherwise `STOP`. `withLimits` in `EngineManager` stays behind it as a safety net.
- **Context too long:** If the engine reports this, `ContextLengthExceeded(contextTokens)` is thrown. Which exception the engine throws for this is determined in Step 5 with the real model and noted in the code.
- **Threads:** All calls to `runtime` and the flow run on `dispatcher`.

- [ ] **Step 1: Write tests for the mapping**

```kotlin
@Test fun `single user message`()                         // system=null, history empty, lastUserText="Hi"
@Test fun `system messages are joined`()                  // two system → "A\n\nB"
@Test fun `history keeps order and drops the last user message`()
@Test fun `no sampling values means model defaults`()     // sampler == null
@Test fun `partial sampling is filled with defaults`()    // only temperature=0.2 → SamplerValues(40, 0.95, 0.2, 0)
@Test fun `maxTokens is passed through`()
@Test fun `last message from assistant throws`()
```

- [ ] **Step 2: Write tests for the backend with a test runtime**

A `FakeRuntime` in the test code records `open` calls and can throw per accelerator.

```kotlin
@Test fun `loads on GPU when it works`()                          // accelerator == GPU
@Test fun `falls back to CPU when GPU fails and logs a warning`() // Review Focus 1: open calls [GPU, CPU], accelerator == CPU, 1 WARN
@Test fun `throws when CPU fails too`()                           // Review Focus 1
@Test fun `CPU preference never tries GPU`()
@Test fun `load closes the previous session`()
@Test fun `generate emits tokens then Done with usage`()
@Test fun `generate without usage yields Done with null usage`()
@Test fun `cancelling the flow cancels the session`()
@Test fun `generate before load throws`()
@Test fun `last message from assistant throws ApiError-compatible exception`() // Review Focus 2: IllegalArgumentException → already 400 via Task 1
```

- [ ] **Step 3: Verify the failure**

Run: `./gradlew :core:test --tests '*litert*'`
Expected: FAIL, types not defined

- [ ] **Step 4: Implement `LiteRtMapping`, `LiteRtRuntime`, `RealLiteRtRuntime` and `LiteRtLmBackend`**

`RealLiteRtRuntime` builds `EngineConfig`, `ConversationConfig` and `Message` from the "Verified facts" section. Token counts come from `getBenchmarkInfo()`; if the call throws, both are `null`.

- [ ] **Step 5: Test with a real model**

`LiteRtRealModelTest` only runs if `POCKETNODE_TEST_MODEL` points to a `.litertlm` file (`assumeTrue`).

```kotlin
@Test fun `real model answers on CPU`()                 // non-empty text, Done at the end, contextTokens > 0
@Test fun `real model respects maxTokens`()             // maxTokens=5 → at most 5 tokens, finish LENGTH
@Test fun `real model honours a system instruction`()   // System: "Answer only with the word YES." → answer contains "YES"
@Test fun `real model can be cancelled`()               // cancel after the first token, then a new request succeeds
@Test fun `real model reports usage`()                  // promptTokens > 0, completionTokens > 0, otherwise note in the ledger
@Test fun `corrupt model file fails to load`()          // Review Focus 3: 0-byte file → exception, no JVM crash
```

Download a small, freely available model from Hugging Face (`litert-community/granite-4.0-350m-litert-lm` or smaller) to `/tmp` and run the tests with it. The model file is **not** committed.

Run: `POCKETNODE_TEST_MODEL=/tmp/model.litertlm ./gradlew :core:test --tests '*LiteRtRealModelTest'`
Expected: PASS. If a test fails because the library behaves differently than assumed, the finding is recorded in the ledger and the backend is adjusted.

- [ ] **Step 6: Run all tests and commit**

Run: `./gradlew :core:test`
Expected: PASS (the real-model tests are skipped without the variable)

```bash
git add -A && git commit -m "feat: LiteRtLmBackend with GPU/CPU fallback"
```

---

### Task 3: Model folder and real desktop run

**Files:**
- Create: `engine/DirectoryModelCatalog.kt`
- Modify: `DevMain.kt`, `core/build.gradle.kts` (`runtimeOnly` `litertlm-jvm` for the desktop run), `README.md`
- Test: `engine/DirectoryModelCatalogTest.kt`

**Interfaces:**
- Produces:

```kotlin
class DirectoryModelCatalog(private val directory: File) : ModelCatalog
// list(): all regular files with the extension ".litertlm" (case-insensitive), size > 0,
//         sorted by name. id = file name without extension. Re-reads the directory on every call.
// find(id): entry with exactly this id. If id contains a path separator or "..", the result is null.
```

`DevMain`: If `POCKETNODE_MODELS_DIR` is set, `DirectoryModelCatalog` and `LiteRtLmBackend` (CPU) run, otherwise `FakeBackend` as before.

- [ ] **Step 1: Write tests**

```kotlin
@Test fun `lists litertlm files sorted by name`()
@Test fun `id is the file name without extension`()
@Test fun `ignores other extensions directories and empty files`()   // Review Focus 3 and 5
@Test fun `ignores temporary import files`()                         // "x.litertlm.part"
@Test fun `missing directory yields an empty list`()
@Test fun `sees files added after construction`()
@Test fun `find rejects path traversal`()                            // "../x", "a/b" → null
@Test fun `deleted file disappears from the list`()                  // Review Focus 3
```

- [ ] **Step 2: Verify the failure, implement, run tests**

Run: `./gradlew :core:test --tests '*DirectoryModelCatalogTest'`
Expected: first FAIL (class missing), PASS after the implementation

- [ ] **Step 3: Real desktop run by hand**

```bash
POCKETNODE_MODELS_DIR=/tmp/models POCKETNODE_API_KEY=dev ./gradlew :core:run &
curl -s localhost:8080/v1/models -H "Authorization: Bearer dev"
curl -sN localhost:8080/v1/chat/completions -H "Authorization: Bearer dev" \
  -d '{"stream":true,"messages":[{"role":"user","content":"Say hello."}]}'
curl -s localhost:8080/health
```

Expected: `/v1/models` lists the model, the stream delivers real text and ends with `[DONE]`, `/health` shows `"status":"ok"` and `"accelerator":"cpu"`. Additionally: delete the model file while running and request a different model → 404; replace the file with a broken one → 503 without a path (Review Focus 3).

- [ ] **Step 4: Extend the README and commit**

README: section "Run a real model on a desktop" with `POCKETNODE_MODELS_DIR` and a note on where models come from.

```bash
git add -A && git commit -m "feat: model folder and desktop run with a real model"
```

---

### Task 4: Settings, app container, device info, import

**Files:**
- Modify: `gradle/libs.versions.toml`, `app/build.gradle.kts` (LiteRT-LM Android, DataStore, Lifecycle, Navigation, ZXing, test dependencies)
- Create: `core/…/hardware/CpuTopology.kt`
- Create: `app/…/PocketNodeApp.kt`, `settings/Settings.kt`, `settings/SettingsStore.kt`, `models/ModelImporter.kt`, `hardware/DeviceInfo.kt`
- Modify: `AndroidManifest.xml` (`android:name=".PocketNodeApp"`)
- Test: `core/…/hardware/CpuTopologyTest.kt`, `app/src/test/…/SettingsStoreTest.kt`, `app/src/test/…/ModelImporterTest.kt`

**Interfaces:**
- Produces:

```kotlin
// core: CpuTopology.kt
/** maxFreqKhz: maximum frequency per core. Result: number of cores above the slowest group, at least 1, at most 4.
    If all cores are equally fast or the list is empty: min(core count, 4), at least 1. */
fun recommendedThreads(maxFreqKhz: List<Long>): Int
// Tensor G2: [1803000×4, 2348000×2, 2850000×2] → 4

// app: Settings.kt
enum class AcceleratorPreference { AUTO, GPU, CPU }      // AUTO = GPU with CPU fallback
data class Settings(
    val port: Int = 8080,
    val apiKey: String,                                  // generated and stored on first read
    val authDisabled: Boolean = false,
    val selectedModel: String? = null,
    val accelerator: AcceleratorPreference = AcceleratorPreference.AUTO,
    val autoSwitch: Boolean = true,
    val corsEnabled: Boolean = false,
    val serverWanted: Boolean = false,                   // true as long as the user wants the server to keep running
)

// SettingsStore.kt (Preferences DataStore, file "settings")
class SettingsStore(private val dataStore: DataStore<Preferences>, private val newKey: () -> String = ::generateApiKey) {
    val settings: Flow<Settings>
    suspend fun current(): Settings
    suspend fun update(transform: (Settings) -> Settings)
    suspend fun regenerateApiKey(): String
}
// A port outside 1024..65535 is rejected on write (IllegalArgumentException).

// ModelImporter.kt
class ModelImporter(private val modelsDir: File) {
    sealed interface Result { data class Imported(val id: String) : Result
                              data class NameTaken(val id: String) : Result
                              data class Failed(val reason: String) : Result }
    /** Copies to "<name>.litertlm.part" and renames only after the copy is complete.
        displayName without ".litertlm" → Failed. An existing file of the same name → NameTaken, nothing is overwritten.
        On cancellation or error the .part file is deleted. */
    suspend fun import(displayName: String, source: InputStream, onProgress: (copiedBytes: Long) -> Unit = {}): Result
    fun delete(id: String): Boolean
}
// The file name is sanitized: only the last path component, characters outside [A-Za-z0-9._-] become "_".

// DeviceInfo.kt
data class DeviceSnapshot(val socModel: String, val cpuCores: Int, val recommendedThreads: Int,
                          val totalRamMb: Long, val availableRamMb: Long, val addresses: List<NetworkAddress>)
data class NetworkAddress(val label: String, val ip: String)   // label: "Wi-Fi", "Tailscale", "Ethernet", otherwise the interface name
class DeviceInfo(private val context: Context) { fun snapshot(): DeviceSnapshot }
// Addresses: IPv4 of the active network via ConnectivityManager/LinkProperties, plus IPv4 of interfaces named "tailscale*" or "tun*"
//            with an address in 100.64.0.0/10. No loopback, no mobile-data addresses.

// PocketNodeApp.kt
class AppContainer(context: Context) {
    val settingsStore: SettingsStore
    val modelsDir: File                       // getExternalFilesDir(null)/models, is created
    val catalog: DirectoryModelCatalog
    val importer: ModelImporter
    val deviceInfo: DeviceInfo
    val eventLog: EventLog                    // ServerLog, keeps the last 200 entries and writes to Logcat
    val controller: ServerController          // Task 5
}
class PocketNodeApp : Application() { lateinit var container: AppContainer }
```

- [ ] **Step 1: Write tests**

```kotlin
// CpuTopologyTest
@Test fun `tensor g2 layout recommends four threads`()
@Test fun `uniform cores are capped at four`()         // 8 identical → 4, 2 identical → 2
@Test fun `empty list recommends one`()
@Test fun `single fast core recommends one`()          // [1800×7, 3000×1] → 1
// SettingsStoreTest (DataStore with temp file, runTest)
@Test fun `first read creates and persists an api key`()   // two reads, same key, starts with "pn-"
@Test fun `update persists across instances`()
@Test fun `regenerateApiKey changes the key`()
@Test fun `rejects ports outside 1024 to 65535`()
@Test fun `defaults are safe`()                            // authDisabled=false, corsEnabled=false, serverWanted=false
// ModelImporterTest (temp directory)
@Test fun `imports a file and reports progress`()
@Test fun `rejects names without litertlm extension`()
@Test fun `does not overwrite an existing model`()         // Review Focus 5: NameTaken, old content stays
@Test fun `failed copy leaves no file behind`()            // Review Focus 5: InputStream throws after 10 bytes
@Test fun `cancelled copy leaves no file behind`()         // Review Focus 5
@Test fun `sanitizes the file name`()                      // "../../bøse name.litertlm" → "b_se_name.litertlm" in the model folder
@Test fun `delete removes the model`()
```

- [ ] **Step 2: Verify the failure**

Run: `./gradlew :core:test :app:testDebugUnitTest`
Expected: FAIL, types not defined

- [ ] **Step 3: Implement**

`DeviceInfo` reads the frequencies from `/sys/devices/system/cpu/cpu<N>/cpufreq/cpuinfo_max_freq` and passes them to `recommendedThreads`. Unreadable files are skipped.

- [ ] **Step 4: Tests and build**

Run: `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug`
Expected: PASS and `BUILD SUCCESSFUL`

- [ ] **Step 5: Commit**

```bash
git add -A && git commit -m "feat: settings, app container, device info and model import"
```

---

### Task 5: ServerController and foreground service

**Files:**
- Create: `service/ServerController.kt`, `service/PocketNodeService.kt`, `service/Notifications.kt`
- Modify: `AndroidManifest.xml` (service with `foregroundServiceType="specialUse"` and `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="local_llm_inference_server" />`), `strings.xml`
- Test: `app/src/test/…/ServerControllerTest.kt`

**Interfaces:**
- Consumes: `SettingsStore`, `ModelCatalog`, `InferenceBackend`, `EngineManager`, `PocketNodeServer`, `ApiDeps`
- Produces:

```kotlin
sealed interface ServerStatus {
    data object Stopped : ServerStatus
    data object Starting : ServerStatus
    data class Running(val port: Int, val engine: EngineState) : ServerStatus
    data class Failed(val reason: String) : ServerStatus
}

/** Owns the engine and the HTTP server. Knows no Android classes, so that it runs as a JVM test. */
class ServerController(
    private val settingsStore: SettingsStore,
    private val catalog: ModelCatalog,
    private val backendFactory: () -> InferenceBackend,
    private val cpuThreads: () -> Int,
    private val log: ServerLog,
    private val scope: CoroutineScope,
    private val host: String = "0.0.0.0",
) {
    val status: StateFlow<ServerStatus>
    suspend fun start()     // reads the settings; no effect if already Running or Starting
    suspend fun stop()      // stops the server, unloads the model
    suspend fun restart()
    suspend fun loadModel(id: String)   // only in state Running; sets selectedModel
}
```

Rules for `start`:

1. Status `Starting`.
2. `EngineManager` with `EngineConfig(autoSwitch, preferred, cpuThreads)`. `AUTO` and `GPU` → `Accelerator.GPU`, `CPU` → `Accelerator.CPU`.
3. `PocketNodeServer` with `ApiDeps(apiKey = { if (authDisabled) null else apiKey }, corsEnabled, log)`. The key is read fresh from the settings on every request, so a newly generated key applies immediately.
4. Start the server. If that throws (port in use), status `Failed("Port <n> is in use")`, nothing stays open.
5. Status `Running`. The engine state is continuously mirrored into `Running.engine`.
6. If `selectedModel` is set and installed, it is loaded in the background. An error there leaves the server running (`EngineState.lastError`).

If `port`, `corsEnabled`, `accelerator` or `autoSwitch` change in state `Running`, the UI calls `restart()`.

`PocketNodeService`:

- `onStartCommand`: `ACTION_STOP` → `serverWanted = false`, `controller.stop()`, `stopSelf()`, `START_NOT_STICKY`. Otherwise (also `intent == null`): create the notification channel, `startForeground` with `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`, acquire locks, `controller.start()`, `START_STICKY`.
- Locks: `PARTIAL_WAKE_LOCK` ("PocketNode:Wake") and `WifiLock` (`WIFI_MODE_FULL_HIGH_PERF`, "PocketNode:Wifi"). Released in `onDestroy`.
- The notification follows `controller.status`: "Starting …", "Running on <ip>:<port> · <model> · <GPU|CPU>" (without a model: "no model loaded"), "Error: <reason>". Action "Stop".
- `Notifications.kt` contains a pure function `notificationText(status: ServerStatus, address: String?, strings: (Int) -> String): String`.

- [ ] **Step 1: Write tests**

`ServerControllerTest` with `FakeBackend`, `InMemoryModelCatalog`, `SettingsStore` on a temp file; port 0 via the settings is not allowed, so a free port from `ServerSocket(0)` is used.

```kotlin
@Test fun `start runs the server and answers health`()
@Test fun `start twice keeps one server`()
@Test fun `start uses stored settings not defaults`()             // Review Focus 4: stored port and key apply
@Test fun `taken port yields Failed and leaves nothing running`() // Review Focus 4
@Test fun `stop releases the port and unloads the model`()
@Test fun `selected model is loaded after start`()
@Test fun `failing selected model keeps the server running`()     // FakeBackend(failLoadFor), status Running, lastError set
@Test fun `missing selected model is ignored`()
@Test fun `regenerated key applies without restart`()             // old key 401, new key 200
@Test fun `authDisabled allows requests without key`()
@Test fun `restart applies a changed port`()
@Test fun `loadModel switches the model and stores the selection`()
@Test fun `status mirrors engine state`()                         // after a request: Running.engine.loaded != null
// NotificationsTest
@Test fun `notification text for each status`()                   // four states, with and without a model
```

- [ ] **Step 2: Verify the failure**

Run: `./gradlew :app:testDebugUnitTest`
Expected: FAIL, `ServerController` not defined

- [ ] **Step 3: Implement `ServerController`, `Notifications`, `PocketNodeService` and the manifest**

- [ ] **Step 4: Tests and build**

Run: `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug`
Expected: PASS and `BUILD SUCCESSFUL`

- [ ] **Step 5: Commit**

```bash
git add -A && git commit -m "feat: ServerController and foreground service"
```

---

### Task 6: User interface

**Files:**
- Create: `ui/MainActivity.kt` (replaces the previous one), `ui/OverviewScreen.kt`, `ui/ModelsScreen.kt`, `ui/SettingsScreen.kt`, `ui/OverviewViewModel.kt`, `ui/ModelsViewModel.kt`, `ui/SettingsViewModel.kt`, `ui/QrCode.kt`
- Modify: `res/values/strings.xml`, `res/values-de/strings.xml`, `AndroidManifest.xml`
- Test: `app/src/test/…/OverviewViewModelTest.kt`, `ModelsViewModelTest.kt`, `SettingsViewModelTest.kt`, `QrCodeTest.kt`

**Interfaces:**
- Consumes: `AppContainer`, `ServerController`, `ServerStatus`, `SettingsStore`, `ModelImporter`, `DeviceInfo`
- Produces:

```kotlin
data class OverviewUiState(
    val status: ServerStatus,
    val addresses: List<String>,          // "http://<ip>:<port>", Wi-Fi first, then Tailscale
    val modelId: String?, val accelerator: String?,      // "GPU" / "CPU", from EngineState.loaded
    val fallbackNotice: Boolean,          // true if GPU was requested and CPU is active
    val tokensPerSecond: Double?, val queue: Int, val loading: String?, val lastError: String?,
    val ramAvailableMb: Long, val ramTotalMb: Long,
    val apiKey: String, val authDisabled: Boolean,
)
data class ModelRow(val id: String, val sizeMb: Long, val loaded: Boolean, val loading: Boolean)
data class ModelsUiState(val models: List<ModelRow>, val importProgressMb: Long?, val message: String?)

fun qrMatrix(text: String): Array<BooleanArray>   // ZXing QRCodeWriter, error correction M
```

Screens (navigation with a bottom bar: Overview, Models, Settings):

- **Overview:** Layout as in section 11 of the spec. "Start server" starts or stops the service and sets `serverWanted`. "Show API key" opens a dialog with the key, "Copy" and a QR code. With `fallbackNotice`, a clearly visible notice "GPU not available, running on the CPU" is shown. `RAM` is refreshed every 5 s while the screen is visible.
- **Models:** List from the catalog with sizes. "Import model" opens `ACTION_OPEN_DOCUMENT` (`*/*`), copies via `ModelImporter` and shows the progress. `NameTaken` and `Failed` appear as a message. "Load" calls `controller.loadModel`, "Delete" asks for confirmation and is disabled for the loaded model. Empty list: notice with the path of the model folder and `adb push`.
- **Settings:** Port, accelerator (Automatic, GPU, CPU), automatic model switching, CORS, "Generate new API key" (with confirmation), "Turn off authentication" (with a warning and confirmation). Changes to port, accelerator, model switching and CORS restart a running server.
- On first start the app requests the `POST_NOTIFICATIONS` permission.

- [ ] **Step 1: Write tests**

```kotlin
// OverviewViewModelTest
@Test fun `addresses combine ip and port with wifi first`()
@Test fun `fallback notice when GPU wanted and CPU active`()
@Test fun `no fallback notice when CPU was chosen`()
@Test fun `stopped server shows no addresses`()
// ModelsViewModelTest
@Test fun `rows mark the loaded and the loading model`()
@Test fun `delete is refused for the loaded model`()
@Test fun `import result NameTaken becomes a message`()
@Test fun `successful import refreshes the list`()
// SettingsViewModelTest
@Test fun `invalid port is rejected with a message and not saved`()   // "80", "abc", "70000"
@Test fun `changing the port restarts a running server`()
@Test fun `changing the port does not start a stopped server`()
// QrCodeTest
@Test fun `qr matrix is square and non trivial`()
```

- [ ] **Step 2: Verify the failure**

Run: `./gradlew :app:testDebugUnitTest`
Expected: FAIL, ViewModels not defined

- [ ] **Step 3: Implement ViewModels, screens, texts**

- [ ] **Step 4: Tests, lint and build**

Run: `./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`
Expected: PASS, no lint errors, `BUILD SUCCESSFUL`

- [ ] **Step 5: Commit**

```bash
git add -A && git commit -m "feat: overview, models and settings"
```

---

### Task 7: Device test checklist and documentation

**Files:**
- Create: `docs/geraetetest-stufe-2.md`
- Modify: `README.md`, `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (section 5: backend in `:core`, `Started` event)

- [ ] **Step 1: Write the checklist**

`docs/geraetetest-stufe-2.md`, to be ticked off on the Pixel 7 Pro, each with the expected result:

1. Install the APK from CI, start the app, allow notifications.
2. Put a model into the model folder with `adb push`; it appears under "Models".
3. Add a second model via "Import model"; progress is visible.
4. Start the server; the notification shows the address.
5. Load a model; the overview shows **GPU**. If it shows CPU with the notice: save `adb logcat -s PocketNode` (cause of the GPU error).
6. `curl` from the PC: `/health`, `/v1/models`, chat without and with streaming.
7. Connect Open WebUI, three messages in one chat; the history is respected.
8. Abort a stream midway; afterwards the overview shows no running generation.
9. Request a second model via the API; the switch works.
10. Screen off, wait 10 minutes, request again.
11. Swipe the app out of the recent apps overview; the server keeps answering.
12. Note tokens/s and how warm the device feels after 5 minutes of continuous load.
13. "Stop"; the port is free, the notification disappears.

At the end a table to fill in: model, accelerator, tokens/s, load time, observations.

- [ ] **Step 2: Update README and spec**

README: status "Stage 2 of 5", installation on the device, model folder, pointer to the checklist, an honest note that until the device test Stage 2 has only been verified on the desktop (CPU) with a real model.

- [ ] **Step 3: Full run and commit**

Run: `./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`
Expected: PASS and `BUILD SUCCESSFUL`

```bash
git add -A && git commit -m "docs: device test checklist and Stage 2 status"
```

---

## End of the stage

- [ ] All JVM tests green, CI green, APK as an artifact
- [ ] A real model answers on the desktop (CPU)
- [ ] **Open until the device test by Jan:** GPU on the Mali-G710, behavior of the foreground service in Doze, import through the file dialog. These items cannot be verified in the development environment.

The plan for Stage 3 (robustness) follows, into which the results of the device test will feed.
