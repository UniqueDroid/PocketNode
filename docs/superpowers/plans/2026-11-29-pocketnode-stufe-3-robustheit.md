# PocketNode Stage 3 (Robustness) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** PocketNode runs stably in continuous operation: no crash from models that are too large, no overheating, start after boot, models via download, and the findings from the stage 2 device test are fixed.

**Architecture:** The rules (thermal levels, RAM check, idle, sampling, file names) live as pure functions and classes in `:core` and are tested there. `:app` only reads the Android sources (PowerManager, ActivityManager, DownloadManager, boot broadcast) and passes them on to these rules.

**Tech Stack:** as in stage 2. New: Android `DownloadManager` (system service, no new dependency).

**Spec:** `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (sections 7, 8, 10, 11, 13)

**Origin of the items:** Spec stage 3, plus findings from the device test (`docs/geraetetest-stufe-2.md`) and the items deferred from the stage 2 review.

## Global Constraints

- All constraints from the stage 1 and 2 plans still apply.
- New error codes in OpenAI format: `insufficient_memory` (503), `too_hot` (503 with `Retry-After`).
- Error messages to clients contain no file paths.
- Autostart and idle unloading are **off** by default (spec 7 and 8).
- No Android access in `:core`.
- Nothing that needs Android classes without a JVM test of the rule behind it.

## Review Focus

1. **Model larger than the free memory:** → 503 `insufficient_memory` with required and free MB, the model is not loaded, the previously loaded one stays, the server keeps running. (Test in Task 3)
2. **Thermal state oscillates around SEVERE:** When the level drops again, requests are accepted again immediately; no state gets stuck. (Tests in Task 2 and Task 4)
3. **Download aborts, URL is not a `.litertlm`, storage is insufficient:** No partial file in the catalog, understandable message, nothing is overwritten. (Tests in Task 7)
4. **Boot with `serverWanted = false` or without a model:** Without the wish, no start; with autostart but without a model, the server starts without a model. (Test in Task 6)
5. **Idle timer expires while a request is waiting or running:** No unloading as long as `running` or `waiting > 0`. (Test in Task 6)

---

## File Structure

```text
core/src/main/kotlin/com/pocketnode/server/
  engine/litert/LiteRtMapping.kt   Sampling always with a random seed
  engine/EngineManager.kt          abortRunning, memory check before loading
  engine/EngineException.kt        + InsufficientMemory, + TooHot
  engine/IdleUnloader.kt           Idle unloading
  hardware/ThermalPolicy.kt        Thermal levels → admit/reject/abort
  hardware/MemoryGuard.kt          Required memory per model
  models/ModelFileNames.kt         File names from URL/display name, sanitizing
  api/Errors.kt                    New error codes
app/src/main/java/com/pocketnode/server/
  hardware/ThermalMonitor.kt       PowerManager → StateFlow<ThermalLevel>, battery temperature
  hardware/BatteryExemption.kt     Check and request the battery exemption
  models/ModelDownloader.kt        DownloadManager
  models/ModelImporter.kt          Shared name sanitizing, clean up .part
  service/BootReceiver.kt          Autostart
  service/ServerController.kt      Wire up thermal, memory, idle
  service/PocketNodeService.kt     Low-latency lock, device info not on the main thread
  ui/…                             Notices, download, diagnosis tab
app/debug.keystore                 Fixed debug key for CI builds
```

---

### Task 1: Sampling without client values

**Finding:** Without `temperature`/`top_p`/`top_k`, LiteRT-LM uses its defaults with a fixed seed; the same question always gives the same answer.

**Files:**
- Modify: `core/…/engine/litert/LiteRtMapping.kt`
- Test: `core/…/engine/litert/LiteRtMappingTest.kt`

**Interfaces:**
- Produces: `ConversationPlan.sampler` is never `null` anymore. Missing values: `topK = 40`, `topP = 0.95`, `temperature = 1.0` (OpenAI default for `temperature`), `seed` new per request.

- [ ] **Step 1: Adjust and add tests**

```kotlin
@Test fun `no sampling values still samples with a fresh seed`()   // sampler == SamplerValues(40, 0.95, 1.0, 7) with nextSeed = { 7 }
@Test fun `requests without sampling values get different seeds`() // 10 plans, more than one seed
```

The previous test `no sampling values means model defaults` is dropped.

- [ ] **Step 2: Verify the failure, implement, run all tests**

Run: `./gradlew :core:test`
Expected: first FAIL, then PASS

- [ ] **Step 3: Cross-check with a real model**

Send two identical requests without sampling values to the test model; the answers differ. Record the result in the ledger.

- [ ] **Step 4: Commit** `fix: random seed even without sampling values`

---

### Task 2: Thermal rules and aborting running generations

**Files:**
- Create: `core/…/hardware/ThermalPolicy.kt`
- Modify: `core/…/engine/EngineException.kt`, `core/…/engine/EngineManager.kt`, `core/…/api/Errors.kt`
- Test: `core/…/hardware/ThermalPolicyTest.kt`, `EngineManagerTest.kt`, `DtoTest.kt`

**Interfaces:**
- Produces:

```kotlin
/** Corresponds to PowerManager.THERMAL_STATUS_* (0..6). */
enum class ThermalLevel { NONE, LIGHT, MODERATE, SEVERE, CRITICAL, EMERGENCY, SHUTDOWN;
    companion object { fun fromAndroid(status: Int): ThermalLevel } }   // unknown values → NONE, > 6 → SHUTDOWN

enum class ThermalAction { ADMIT, REJECT_NEW, ABORT_RUNNING }
fun thermalAction(level: ThermalLevel): ThermalAction
// up to MODERATE → ADMIT, SEVERE → REJECT_NEW, from CRITICAL → ABORT_RUNNING

const val THERMAL_RETRY_AFTER_SECONDS = 30

class EngineException.TooHot(val retryAfterSeconds: Int) : EngineException("The device is too hot")

// EngineManager
fun abortRunning(error: EngineException)   // the running generation ends with this error, waiting ones stay
```

Mapping in `toApiError`: `TooHot` → 503, `server_error`, `too_hot`, `Retry-After`.

`abortRunning` sets a flag that the collection loop in `generate` checks before every further token; if it is set, the loop throws the error. The flag applies only to the generation that is running at that moment.

- [ ] **Step 1: Write tests**

```kotlin
// ThermalPolicyTest
@Test fun `levels up to moderate are admitted`()
@Test fun `severe rejects new requests`()
@Test fun `critical and above abort running work`()
@Test fun `android status values map to levels`()   // 0→NONE, 3→SEVERE, 6→SHUTDOWN, -1→NONE, 99→SHUTDOWN
// EngineManagerTest
@Test fun `abortRunning ends the running generation with the error`()   // tokenDelayMs=50, abortRunning(TooHot(30)) after the first token
@Test fun `abortRunning does not affect the next request`()
@Test fun `abortRunning without running generation is a no-op`()
// DtoTest
@Test fun `TooHot maps to 503 with retry`()
```

- [ ] **Step 2: Verify the failure, implement, run tests** — `./gradlew :core:test`

- [ ] **Step 3: Commit** `feat: thermal rules and aborting running generations`

---

### Task 3: Memory check before loading

**Files:**
- Create: `core/…/hardware/MemoryGuard.kt`
- Modify: `EngineException.kt`, `EngineManager.kt`, `Errors.kt`
- Test: `core/…/hardware/MemoryGuardTest.kt`, `EngineManagerTest.kt`, `ModuleTest.kt`

**Interfaces:**
- Produces:

```kotlin
const val MEMORY_HEADROOM_BYTES = 512L * 1024 * 1024
/** File size × 1.2 plus 512 MiB for context and runtime. */
fun requiredMemoryBytes(model: ModelFile): Long

class EngineException.InsufficientMemory(val modelId: String, val requiredMb: Long, val availableMb: Long) :
    EngineException("Not enough free memory for '$modelId': $requiredMb MB needed, $availableMb MB free")

// EngineManager: new parameter
availableMemoryBytes: () -> Long? = { null }   // null = no check
```

The check happens in `loadLocked` before unloading the old model. The free memory includes the memory of the currently loaded model (`available + requiredMemoryBytes(loaded)`), because it is unloaded before loading. If the check fails, the old model stays loaded.

Mapping: `InsufficientMemory` → 503, `server_error`, `insufficient_memory`, message with the numbers.

- [ ] **Step 1: Write tests**

```kotlin
@Test fun `required memory adds twenty percent and headroom`()          // 1000 MiB → 1200 MiB + 512 MiB
@Test fun `too large model is rejected and the old model stays loaded`() // Review Focus 1
@Test fun `memory of the loaded model counts as available for a switch`()
@Test fun `no memory source means no check`()
@Test fun `insufficient memory returns 503 with numbers and no path`()   // ModuleTest
```

- [ ] **Step 2: Verify the failure, implement, run tests** — `./gradlew :core:test`

- [ ] **Step 3: Commit** `feat: memory check before loading a model`

---

### Task 4: Thermal, memory and battery in the app

**Files:**
- Create: `app/…/hardware/ThermalMonitor.kt`, `app/…/hardware/BatteryExemption.kt`
- Modify: `ServerController.kt`, `PocketNodeApp.kt`, `PocketNodeService.kt`, `OverviewViewModel.kt`, `OverviewScreen.kt`, `MainActivity.kt`, strings
- Test: `ServerControllerTest.kt`, `OverviewViewModelTest.kt`

**Interfaces:**
- Consumes: `ThermalLevel`, `thermalAction`, `EngineManager.abortRunning`, `EngineException.TooHot`, `availableMemoryBytes`
- Produces:

```kotlin
class ThermalMonitor(context: Context) {
    val level: StateFlow<ThermalLevel>          // PowerManager.addThermalStatusListener
    fun batteryTemperatureC(): Double?          // ACTION_BATTERY_CHANGED, EXTRA_TEMPERATURE / 10
}
object BatteryExemption {
    fun isExempt(context: Context): Boolean      // PowerManager.isIgnoringBatteryOptimizations
    fun requestIntent(context: Context): Intent  // ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, package URI
}
// ServerController: new parameters
thermal: StateFlow<ThermalLevel> = MutableStateFlow(ThermalLevel.NONE),
availableMemoryBytes: () -> Long? = { null },
// OverviewUiState: new
val thermalLevel: ThermalLevel, val batteryTempC: Double?, val batteryOptimized: Boolean
```

Wiring in the controller: `AdmissionGate` returns `TooHot(30)` for `REJECT_NEW` and higher; a job observes `thermal` and calls `engine.abortRunning(TooHot(30))` on `ABORT_RUNNING`. `ApiDeps.thermal` returns the level name in lower case.

Overview: line "Thermal: normal · Battery 31 °C" (from spec 11), in the error color at SEVERE and higher. If battery optimization is active, a card with a button that starts `requestIntent`. On the first server start the app asks for the exemption once.

- [ ] **Step 1: Write tests**

```kotlin
// ServerControllerTest (thermal as MutableStateFlow)
@Test fun `severe thermal level rejects requests with 503 too_hot`()
@Test fun `requests are admitted again when the level drops`()        // Review Focus 2
@Test fun `critical level aborts a running generation`()              // FakeBackend(tokenDelayMs=100)
@Test fun `health reports the thermal level`()
@Test fun `memory source is passed to the engine`()                   // availableMemoryBytes = 1 → 503 insufficient_memory
// OverviewViewModelTest
@Test fun `battery optimisation shows a notice`()
@Test fun `severe thermal level is flagged`()
```

- [ ] **Step 2: Verify the failure, implement, tests and build** — `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug`

- [ ] **Step 3: Commit** `feat: thermal, memory check and battery exemption in the app`

---

### Task 5: Wi-Fi lock and main thread

**Findings:** `WIFI_MODE_FULL_HIGH_PERF` has been deprecated since Android 14; the service reads device info on the main thread on every state change (stage 2 review).

**Files:**
- Modify: `PocketNodeService.kt`, `ModelsViewModel.kt`, `ModelsScreen.kt`

Decisions:
- Wi-Fi lock: `WIFI_MODE_FULL_LOW_LATENCY`. Android keeps it active only while the screen is on and the app is in the foreground; this is stated as a comment in the code.
- Notification: the address is read in `Dispatchers.IO` and only set again on change (`distinctUntilChanged` on the text).
- `ModelsViewModel.refresh` lists the folder in `Dispatchers.IO`; the name query in the file dialog runs in `Dispatchers.IO`.

- [ ] **Step 1: Implement, tests and build** — `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`, Expected: PASS, no lint errors

- [ ] **Step 2: Commit** `fix: low-latency Wi-Fi lock, no file and network queries on the main thread`

---

### Task 6: Autostart and idle unloading

**Files:**
- Create: `core/…/engine/IdleUnloader.kt`, `app/…/service/BootReceiver.kt`
- Modify: `Settings.kt`, `SettingsStore.kt`, `ServerController.kt`, `SettingsViewModel.kt`, `SettingsScreen.kt`, `AndroidManifest.xml`, strings
- Test: `core/…/engine/IdleUnloaderTest.kt`, `SettingsStoreTest.kt`, `app/…/service/BootDecisionTest.kt`

**Interfaces:**
- Produces:

```kotlin
// core
class IdleUnloader(private val engine: EngineManager, private val timeoutMs: Long, private val scope: CoroutineScope) {
    fun start(): Job   // unloads when for timeoutMs neither running nor waiting > 0 and a model is loaded
}
// Settings: new
val autostart: Boolean = false, val idleUnloadMinutes: Int = 0   // 0 = off; allowed 0..240
// app
fun shouldStartOnBoot(settings: Settings): Boolean = settings.autostart && settings.serverWanted
```

`BootReceiver` reacts to `BOOT_COMPLETED` (not `LOCKED_BOOT_COMPLETED`, because the DataStore is only readable after unlocking), reads the settings with `goAsync()` and starts the service if `shouldStartOnBoot` is true. A model requested afterwards is loaded by the controller as before from `selectedModel`. The controller starts an `IdleUnloader` when `idleUnloadMinutes > 0`; the next request loads the model automatically as before.

- [ ] **Step 1: Write tests**

```kotlin
// IdleUnloaderTest (runTest, virtual time, FakeBackend)
@Test fun `unloads after the timeout without activity`()
@Test fun `activity resets the timer`()
@Test fun `does not unload while a request is waiting or running`()   // Review Focus 5
@Test fun `nothing happens without a loaded model`()
// SettingsStoreTest
@Test fun `autostart and idle unload default to off`()
@Test fun `idle unload minutes outside 0 to 240 are rejected`()
// BootDecisionTest
@Test fun `boot starts only with autostart and server wanted`()       // Review Focus 4: four combinations
```

- [ ] **Step 2: Verify the failure, implement, tests and build** — `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug`

- [ ] **Step 3: Commit** `feat: autostart after boot and idle unloading`

---

### Task 7: Model download and cleanup

**Files:**
- Create: `core/…/models/ModelFileNames.kt`, `app/…/models/ModelDownloader.kt`
- Modify: `ModelImporter.kt`, `ModelsViewModel.kt`, `ModelsScreen.kt`, `PocketNodeApp.kt`, strings
- Test: `core/…/models/ModelFileNamesTest.kt`, `ModelImporterTest.kt`, `ModelsViewModelTest.kt`

**Interfaces:**
- Produces:

```kotlin
// core
/** Only the last path component; ".." and characters outside [A-Za-z0-9._-] become "_". */
fun sanitizeModelFileName(name: String): String
/** File name from an https URL (without query), or null if it is not an https URL or not ".litertlm". */
fun modelFileNameFromUrl(url: String): String?
/** true if 1 GiB is still free after the download. Unknown size (−1) counts as fitting. */
fun hasSpaceFor(downloadBytes: Long, freeBytes: Long): Boolean

// app
class ModelDownloader(context: Context, modelsDir: File) {
    sealed interface Result { data class Started(val id: String) : Result; data class NameTaken(val id: String) : Result
                              data class Rejected(val reason: String) : Result }
    fun start(url: String, hfToken: String?): Result
    val progress: StateFlow<Map<String, DownloadProgress>>   // id → bytes, total, status
}
// ModelImporter: old "*.litertlm.part" files are deleted on creation
```

The download goes through `DownloadManager` to `<modelsDir>/<id>.litertlm.part` (`setDestinationUri`), header `Authorization: Bearer <hfToken>` if set; the system notification is visible. When done → rename to `<id>.litertlm`; if the name exists in the meantime → delete the partial file, message `NameTaken`. Failed → delete the partial file. Progress is polled while the models screen is visible; completion is detected via `ACTION_DOWNLOAD_COMPLETE`. The app does not store the Hugging Face token.

- [ ] **Step 1: Write tests**

```kotlin
// ModelFileNamesTest
@Test fun `sanitizes traversal and odd characters`()          // "../../böse name.litertlm" → "b_se_name.litertlm", "a..b.litertlm" → "a_b.litertlm"
@Test fun `file name from a hugging face resolve url`()       // …/resolve/main/gemma-4-E2B-it.litertlm?download=true → "gemma-4-E2B-it.litertlm"
@Test fun `non https or non litertlm urls are rejected`()     // http://…, …/model.task, "no link" → null   (Review Focus 3)
@Test fun `space check keeps one gigabyte free`()
// ModelImporterTest
@Test fun `leftover part files are removed on creation`()
@Test fun `names with double dots become loadable`()          // import "a..b.litertlm" → catalog ID "a_b"
// ModelsViewModelTest
@Test fun `rejected download url becomes a message`()
```

- [ ] **Step 2: Verify the failure, implement, tests and build** — `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug`

- [ ] **Step 3: Commit** `feat: model download via the DownloadManager, cleaning up partial files`

---

### Task 8: Diagnosis tab with log

**Files:**
- Create: `app/…/ui/DiagnosisScreen.kt`, `app/…/ui/LogFormat.kt`
- Modify: `MainActivity.kt` (fourth tab), strings
- Test: `app/…/ui/LogFormatTest.kt`

**Interfaces:**
- Consumes: `EventLog.entries`, `DeviceInfo.snapshot()`, `ThermalMonitor`
- Produces: `fun formatLog(entries: List<LogEntry>, zone: ZoneId): String` — one line per entry, `HH:mm:ss LEVEL message`, detail in parentheses.

Content: device profile (SoC, cores, recommended threads, RAM, addresses, local network permission, battery exemption, thermal status), below it the last 200 log entries, a "Copy" button. Space for the NPU test from stage 4 stays free.

- [ ] **Step 1: Write the test, verify the failure, implement**

```kotlin
@Test fun `log lines contain time level message and detail`()
@Test fun `empty log yields an empty string`()
```

- [ ] **Step 2: Tests, lint, build** — `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`

- [ ] **Step 3: Commit** `feat: diagnosis tab with device profile and log`

---

### Task 9: Fixed debug key and documentation

**Finding:** Every CI build had a new debug key; updates forced an uninstall including the models.

**Files:**
- Create: `app/debug.keystore`
- Modify: `app/build.gradle.kts` (`signingConfigs.debug` points to `debug.keystore`, default passwords `android`), `README.md`, `docs/geraetetest-stufe-2.md`, spec

- [ ] **Step 1: Generate the key and wire it in**

```bash
keytool -genkeypair -keystore app/debug.keystore -storepass android -keypass android \
  -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=PocketNode Debug"
```

- [ ] **Step 2: Check that two builds have the same signature**

Run: `./gradlew :app:assembleDebug` twice with `clean` in between, then `apksigner verify --print-certs` on both
Expected: same SHA-256 fingerprint

- [ ] **Step 3: Docs**

README: sections on thermal, memory check, autostart, download, diagnosis; a note that the debug APK is signed with a public key and is intended for your own use only; a note on Wi-Fi power saving when the screen is off. Checklist: new steps for thermal (let it run hot), download, autostart after restart, update without uninstalling.

- [ ] **Step 4: Full run and commit**

Run: `./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`
Expected: PASS, `BUILD SUCCESSFUL`

`chore: fixed debug key, docs for stage 3`

---

## Completion of the stage

- [ ] All tests green, CI green, APK as artifact
- [ ] An update from CI can be installed over the previous version (only verifiable from the build after next, because the currently installed build still has the old key)
- [ ] **Device test by Jan:** thermal under sustained load, download of a real model, autostart after restart, behavior with the screen off
