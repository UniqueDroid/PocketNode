# Stage 4 – Device profiles and engine optimization – Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** When loading a model, PocketNode applies a matching device profile (bundled or measured), measures the best compute unit itself on unknown devices, lets profiles be exported and lets NPU libraries be added in the app.

**Architecture:** All rules (profile format, matching, winner, device default, memory factor, retry rule, candidate list) and the measurement flow live as pure functions or `EngineOptimizer` in `:core` and run against `FakeBackend`. `EngineManager` gets a per-model profile choice, strict loading without fallback and an exclusive mode for the measurement. `:app` provides the device identity, capabilities (OpenCL, NPU libraries), profile storage (assets + local), the wiring in `ServerController` and the UI.

**Tech Stack:** Kotlin, Coroutines, kotlinx.serialization, Ktor, Compose, LiteRT-LM 0.20.0, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-11-30-pocketnode-geraeteprofile-design.md` (based on `docs/superpowers/specs/2026-11-27-pocketnode-design.md`)

## Global Constraints

- Profile schema version: `1`. Unknown version or broken JSON → skip the profile, log line, never a crash.
- Winner: highest decode tokens/s; the NPU wins if it is at most 10 % behind the best; with a gap under 3 %, GPU before CPU.
- Measured memory factor = memory growth ÷ file size, at least 1.0; default without a profile 1.2; headroom stays 512 MiB.
- Measurement: about 256 input tokens, 64 output tokens, `topK = 1`, two runs, the first one does not count.
- Thermal below `MODERATE` before each candidate, otherwise wait up to 2 minutes, then abort with "device too warm".
- Automatic measurement: at most 3 attempts on "too warm" or process end; no further one after user cancellation or "all failed".
- API during the measurement: 503 `optimizing`, `Retry-After: 30`. `/health` gets `profile` ∈ {`bundled`, `measured`, `none`, `optimizing`}.
- A profile file never contains serial number, IP, API key, paths, app settings.
- NPU libraries: only `arm64-v8a` ELF, stored in `files/npu/` (internal), read-only, no automatic measurement after adding.
- Profiles in the repo: `profiles/<manufacturer>-<model>.json` (lower case, hyphens), copied by Gradle into the assets under `profiles/`.
- No new library in `gradle/libs.versions.toml`.
- Texts in German and English. Verification: `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` → `tests N failed 0`, `exit=0`, lint `0 errors`.

## Review Focus

1. Profile of a device with less RAM is applied, the model does not fit: the memory check applies with the profile factor, 503 `insufficient_memory`, no crash.
2. Optimization cancelled or process ended while a candidate is loaded: afterwards no half model is loaded, the server accepts requests again, the attempt is counted correctly.
3. Requests during the optimization (running and waiting): immediately 503 `optimizing`, no request ends up on a measurement candidate.
4. Broken or foreign profile file in the assets or locally: is skipped, the app starts normally.
5. NPU library that is not an arm64 ELF, or ZIP with paths like `../x.so`: is rejected, nothing ends up outside `files/npu/`.

---

### Task 1: Profile format and matching (`:core`)

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/profile/DeviceProfile.kt`, `core/src/main/kotlin/com/pocketnode/server/profile/ProfileJson.kt`, `core/src/main/kotlin/com/pocketnode/server/profile/ProfileMatching.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/profile/ProfileJsonTest.kt`, `core/src/test/kotlin/com/pocketnode/server/profile/ProfileMatchingTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  const val PROFILE_SCHEMA_VERSION = 1
  const val TASK_CHAT = "chat"
  @Serializable data class DeviceIdentity(val manufacturer: String, val model: String, val device: String, val socManufacturer: String, val socModel: String)
  @Serializable data class EngineChoice(val accelerator: Accelerator, val cpuThreads: Int, val memoryFactor: Double)
  @Serializable enum class CandidateOutcome { OK, FAILED, OUT_OF_MEMORY, UNAVAILABLE }
  @Serializable data class CandidateResult(val accelerator: Accelerator, val cpuThreads: Int?, val outcome: CandidateOutcome,
      val loadMs: Long? = null, val prefillTps: Double? = null, val decodeTps: Double? = null, val memoryMb: Long? = null, val error: String? = null)
  @Serializable data class ModelMeasurement(val modelName: String, val sizeBytes: Long, val measuredOn: String, val litertlmVersion: String,
      val choice: EngineChoice?, val candidates: List<CandidateResult>)
  @Serializable data class TaskProfile(val default: EngineChoice?, val models: List<ModelMeasurement>)
  @Serializable data class DeviceProfile(val schemaVersion: Int, val device: DeviceIdentity, val ramMb: Long, val androidApi: Int,
      val appVersion: String, val litertlmVersion: String, val measuredOn: String, val tasks: Map<String, TaskProfile>)

  sealed interface ProfileParse { data class Ok(val profile: DeviceProfile) : ProfileParse; data class Rejected(val reason: String) : ProfileParse }
  object ProfileJson { fun encode(profile: DeviceProfile): String; fun decode(text: String): ProfileParse }

  enum class ProfileSource { MEASURED, BUNDLED_DEVICE, BUNDLED_SOC, NONE }
  data class ActiveChoice(val choice: EngineChoice?, val source: ProfileSource, val profile: DeviceProfile?)
  fun chooseProfile(identity: DeviceIdentity, local: DeviceProfile?, bundled: List<DeviceProfile>, modelName: String, sizeBytes: Long, task: String = TASK_CHAT): ActiveChoice
  fun bundledFileName(identity: DeviceIdentity): String   // "google-pixel-7-pro.json"
  ```
  `Accelerator` gets `@Serializable`.

- [ ] **Step 1: Write the failing tests**
  - `ProfileJsonTest`: `round trip keeps every field`; `unknown schema version is rejected` (`schemaVersion = 2` → `Rejected`); `broken json is rejected` (`"{kaputt"` → `Rejected`, no throw); `unknown fields are ignored` (extra field `"x": 1` → `Ok`); `encoded profile contains no path` (profile with `modelName = "gemma.litertlm"` → JSON contains no `/`).
  - `ProfileMatchingTest`:
    - `local measurement for this model wins` → `source == MEASURED`, choice of the model entry.
    - `local default applies to an unmeasured model` → `MEASURED`, `default`.
    - `bundled profile for the same device` (manufacturer + model equal, case irrelevant) → `BUNDLED_DEVICE`.
    - `bundled profile for the same soc` (different device, same `socManufacturer`+`socModel`) → `BUNDLED_SOC`.
    - `device match beats soc match` when both are present.
    - `nothing matches` → `NONE`, `choice == null`.
    - A model entry is found via `modelName` and `sizeBytes`; same name, different size → device default.
    - `bundledFileName` for `("Google", "Pixel 7 Pro", …)` → `"google-pixel-7-pro.json"`.

- [ ] **Step 2: Run** `.superpowers/runall.sh` — Expected: compile error (classes missing).
- [ ] **Step 3: Implement.** `Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }`. `decode` catches every exception and checks `schemaVersion == PROFILE_SCHEMA_VERSION`.
- [ ] **Step 4: Run** — Expected: `tests N failed 0`.
- [ ] **Step 5: Commit** `feat: device profile format and profile selection`

### Task 2: Rules for winner, default, factor, candidates, retry (`:core`)

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/profile/OptimizationRules.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/profile/OptimizationRulesTest.kt`

**Interfaces:**
- Consumes: Task 1 types.
- Produces:
  ```kotlin
  data class Candidate(val accelerator: Accelerator, val cpuThreads: Int)
  fun pickWinner(results: List<CandidateResult>, memoryFactor: Double): EngineChoice?
  fun deriveDefault(models: List<ModelMeasurement>): EngineChoice?
  fun memoryFactor(growthBytes: Long, sizeBytes: Long): Double                 // >= 1.0
  fun cpuThreadOptions(maxFreqKhz: List<Long>): List<Int>                      // recommended + all except the slowest, ≤ 8, no duplicates, ascending
  fun candidates(gpuAvailable: Boolean, npuAvailable: Boolean, threadOptions: List<Int>): List<Candidate>
  fun unavailableResults(gpuAvailable: Boolean, npuAvailable: Boolean): List<CandidateResult>  // UNAVAILABLE entries with error "gpu_unavailable" / "npu_libraries_missing"
  enum class AttemptOutcome { CANCELLED, TOO_WARM, INTERRUPTED, ALL_FAILED, SUCCESS }
  data class AttemptRecord(val outcome: AttemptOutcome, val attempts: Int)
  const val MAX_AUTO_ATTEMPTS = 3
  fun autoOptimizationDue(record: AttemptRecord?): Boolean
  fun litertlmVersionDiffers(measured: String, current: String): Boolean      // major or minor version differs
  fun withMeasurement(profile: TaskProfile?, measurement: ModelMeasurement): TaskProfile  // replaces the entry with the same name+size, default recomputed
  ```

- [ ] **Step 1: Write the failing tests**
  - `fastest decode wins` (GPU 15, CPU 9 → GPU).
  - `npu wins within ten percent` (GPU 15, NPU 13.6 → NPU); `npu loses beyond ten percent` (GPU 15, NPU 13.4 → GPU).
  - `gpu beats cpu within three percent` (CPU 10, GPU 9.8 → GPU); CPU 10, GPU 9.6 → CPU with its threads.
  - `no ok result gives no winner` (only FAILED/OUT_OF_MEMORY/UNAVAILABLE → `null`).
  - `default follows the majority` (2× GPU, 1× CPU → GPU); `tie goes to the latest measurement` (by `measuredOn`, on equality list order).
  - `out of memory does not count against an accelerator` (model B: GPU OUT_OF_MEMORY, CPU wins; model A: GPU wins → default GPU).
  - `default memory factor is the highest measured`; `threads come from the latest cpu measurement`.
  - `memory factor is at least one` (`memoryFactor(500, 1000) == 1.0`, `memoryFactor(1500, 1000) == 1.5`).
  - `thread options` (`[1800,1800,1800,1800,2350,2350,2850,2850]` → `[4]`; `[1000,2000,2000,2000,2000,2000,2000,2000,2000,2000]` → `[4, 8]`).
  - `candidates list only what is possible` (GPU false, NPU false, threads `[4]` → only `CPU/4`; all true → `CPU/4, GPU, NPU`).
  - `auto optimization rules`: `null` → true; `CANCELLED` → false; `ALL_FAILED` → false; `SUCCESS` → false; `TOO_WARM` with 1 and 2 → true, with 3 → false; `INTERRUPTED` likewise.
  - `litertlm version`: `0.20.0` vs `0.20.3` → false; `0.20.0` vs `0.21.0` → true; `1.0.0` vs `0.20.0` → true.
  - `new measurement replaces the same model and recomputes default`.

- [ ] **Step 2: Run** — Expected: compile error.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** — Expected: green.
- [ ] **Step 5: Commit** `feat: rules of the engine optimization`

### Task 3: Profile choice, strict loading and exclusive mode in the engine (`:core`)

**Files:**
- Modify: `core/.../hardware/MemoryGuard.kt`, `core/.../engine/InferenceBackend.kt`, `core/.../engine/FakeBackend.kt`, `core/.../engine/EngineManager.kt`, `core/.../engine/EngineException.kt`, `core/.../api/Errors.kt`, `core/.../api/Module.kt`, `core/.../api/Dto.kt`, `core/.../engine/litert/LiteRtLmBackend.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/engine/EngineManagerTest.kt`, `core/src/test/kotlin/com/pocketnode/server/api/HealthTest.kt` (or existing health tests), `core/src/test/kotlin/com/pocketnode/server/hardware/MemoryGuardTest.kt`

**Interfaces:**
- Consumes: `EngineChoice` (Task 1).
- Produces:
  ```kotlin
  fun requiredMemoryBytes(model: ModelFile, factor: Double = DEFAULT_MEMORY_FACTOR): Long   // DEFAULT_MEMORY_FACTOR = 1.2
  // InferenceBackend
  suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean = false): LoadedModel   // strict: no fallback, the error is thrown
  // FakeBackend new parameters
  val failAccelerators: Set<Accelerator> = emptySet(); val tokenDelayMsFor: Map<Accelerator, Long> = emptyMap()
  // EngineManager new constructor parameter
  choiceFor: (ModelFile) -> EngineChoice? = { null }         // null → config.preferred / config.cpuThreads / factor 1.2
  // EngineManager new
  suspend fun <T> exclusive(onStart: () -> Unit = {}, block: suspend (InferenceBackend) -> T): T   // lock, unloads, state.optimizing = true, then false, no model loaded
  // EngineState new
  val optimizing: Boolean = false
  // EngineException new
  class Optimizing(val retryAfterSeconds: Int = 30) : EngineException   // → 503 optimizing, Retry-After
  // ApiDeps new
  val profile: () -> String? = { null }    // HealthResponse.profile
  ```

- [ ] **Step 1: Write the failing tests**
  - `MemoryGuardTest`: `profile factor changes the requirement` (1 GiB × 1.5 + 512 MiB).
  - `EngineManagerTest`:
    - `choice from the profile decides accelerator and threads` (FakeBackend records `preferred`/`cpuThreads` → `CPU/6` from `choiceFor`).
    - `profile memory factor is used for the memory check` (factor 3.0, free memory only suffices for 1.2 → `InsufficientMemory`).
    - `strict load does not fall back` (FakeBackend `failAccelerators = setOf(GPU)`, `strict = true` → exception; `strict = false` → CPU).
    - `requests during exclusive work get optimizing` (during `exclusive { delay(…) }` → `Optimizing` with 30; afterwards the 200 path again).
    - `exclusive waits for a running generation` (the running generation ends normally, only then does the block start).
    - `exclusive leaves nothing loaded and clears the flag after an exception` (block throws → `loaded == null`, `optimizing == false`, `unloadCalls` increased).
  - Health test: `/health` returns `"profile":"measured"` from `ApiDeps.profile`; chat during `exclusive` → 503, code `optimizing`, header `Retry-After: 30`.

- [ ] **Step 2: Run** — Expected: compile error or FAIL.
- [ ] **Step 3: Implement.** `LiteRtLmBackend.load`: with `strict` only `listOf(preferred)`. `exclusive` holds `engineLock`, sets `optimizing`, unloads before and in the `finally` (also on cancellation, `NonCancellable`). `generate` checks `state.optimizing` before queueing and after acquiring the lock, like the gate.
- [ ] **Step 4: Run** — Expected: green.
- [ ] **Step 5: Commit** `feat: profile choice, strict loading and exclusive mode of the engine`

### Task 4: EngineOptimizer (`:core`)

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/profile/EngineOptimizer.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/profile/EngineOptimizerTest.kt`

**Interfaces:**
- Consumes: Task 2 (`Candidate`, `pickWinner`, `memoryFactor`), Task 3 (`exclusive`, `strict`).
- Produces:
  ```kotlin
  data class OptimizationProgress(val index: Int, val total: Int, val candidate: Candidate)
  sealed interface OptimizationResult {
      data class Done(val measurement: ModelMeasurement) : OptimizationResult          // choice != null
      data class AllFailed(val measurement: ModelMeasurement) : OptimizationResult     // choice == null
      data class TooWarm(val partial: List<CandidateResult>) : OptimizationResult
  }   // cancellation by the user = CancellationException
  class EngineOptimizer(
      engine: EngineManager, thermal: () -> ThermalLevel, availableMemoryBytes: () -> Long?,
      litertlmVersion: String, today: () -> String, nanoTime: () -> Long = System::nanoTime,
      thermalPollMs: Long = 5_000, thermalMaxWaitMs: Long = 120_000,
  ) {
      suspend fun optimize(model: ModelFile, candidates: List<Candidate>, unavailable: List<CandidateResult>, onProgress: (OptimizationProgress) -> Unit): OptimizationResult
  }
  val BENCHMARK_PROMPT: String   // ~256 tokens, fixed text
  ```

- [ ] **Step 1: Write the failing tests** (FakeBackend with `tokenDelayMsFor`, virtual time via `runTest` + `testScheduler.currentTime` as `nanoTime`):
  - `measures every candidate and picks the fastest` (GPU 50 ms/token, CPU 100 ms → `choice.accelerator == GPU`, two `OK` results with `decodeTps` ≈ 20 and ≈ 10).
  - `first run is warm up` (FakeBackend counts `generate` calls: 2 per candidate; values only from the second).
  - `failed candidate is a result not an abort` (`failAccelerators = setOf(GPU)` → GPU `FAILED` with error text, CPU wins).
  - `insufficient memory is out of memory` (free memory too small → `OUT_OF_MEMORY`, not loaded).
  - `all failed gives no choice` → `AllFailed`.
  - `waits for the device to cool down` (thermal `MODERATE` for 30 s, then `LIGHT` → measures normally).
  - `too warm after two minutes` (permanently `SEVERE` → `TooWarm` with the results so far).
  - `memory growth becomes the memory factor` (free memory drops by 1.5 × size on loading → factor 1.5).
  - `cancel unloads and leaves the engine free` (cancel the job during candidate 2 → `loaded == null`, `optimizing == false`).
  - `unavailable results are kept in the measurement`.
  - `progress reports each candidate`.
- [ ] **Step 2: Run** — Expected: compile error.
- [ ] **Step 3: Implement.** Everything inside `engine.exclusive`. Per candidate: check/wait for thermal, measure free memory, `requiredMemoryBytes(file)` against free memory (otherwise `OUT_OF_MEMORY`), `backend.load(strict = true)`, measure growth, two runs with `maxTokens = 64`, `Sampling(topK = 1)`, prefill = `usage.promptTokens` ÷ time to first token, decode = (tokens − 1) ÷ time from first token, unload. Winner with `pickWinner` and the highest measured factor.
- [ ] **Step 4: Run** — Expected: green.
- [ ] **Step 5: Commit** `feat: EngineOptimizer measures candidates and picks the winner`

### Task 5: Device identity, capabilities and profile storage (`:app`)

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/profile/DeviceIdentityReader.kt`, `.../profile/HardwareCapabilities.kt`, `.../profile/ProfileStore.kt`
- Create: `profiles/README.md` (format, file name, contributing)
- Modify: `app/build.gradle.kts` (task `copyBundledProfiles` from `$rootDir/profiles/*.json` to `build/generated/profileAssets/profiles/`, registered as assets source)
- Test: `app/src/test/java/com/pocketnode/server/profile/ProfileStoreTest.kt`

**Interfaces:**
- Consumes: Task 1, Task 2 (`AttemptRecord`, `withMeasurement`).
- Produces:
  ```kotlin
  object DeviceIdentityReader { fun current(): DeviceIdentity }                   // Build.*
  class HardwareCapabilities(npuDir: File, vendorLibDirs: List<File> = listOf(File("/vendor/lib64"), File("/system/vendor/lib64"))) {
      fun gpuAvailable(): Boolean          // libOpenCL.so or libOpenCL-pixel.so present
      fun npuAvailable(): Boolean          // npuDir contains at least one .so
  }
  class ProfileStore(filesDir: File, readBundled: () -> List<Pair<String, String>>, log: ServerLog) {
      fun bundled(): List<DeviceProfile>                // invalid ones are skipped and logged
      fun local(): DeviceProfile?
      fun saveMeasurement(base: DeviceProfile, measurement: ModelMeasurement)       // writes files/profiles/local.json
      fun attempt(identity: DeviceIdentity, modelName: String, sizeBytes: Long): AttemptRecord?
      fun recordAttempt(identity: DeviceIdentity, modelName: String, sizeBytes: Long, outcome: AttemptOutcome)
      fun exportFile(): File?                           // copy under cacheDir/export/<bundledFileName>
  }
  ```

- [ ] **Step 1: Write the failing tests** (`@TempDir`):
  - `broken bundled profile is skipped and logged` (one valid, one broken → 1 profile, 1 WARN line).
  - `local measurement is saved and read back`.
  - `second measurement keeps the first model` (two models → both entries, default recomputed).
  - `attempts are counted per model` (`TOO_WARM` twice → `attempts == 2`; another model untouched).
  - `export uses the bundled file name and contains no path` (file is named `google-pixel-7-pro.json`, content without `/data/`).
  - `HardwareCapabilities`: temp directories with/without `libOpenCL-pixel.so` or a `.so` in `npuDir`.
- [ ] **Step 2: Run** — Expected: compile error.
- [ ] **Step 3: Implement.** Attempts as a small JSON file `files/profiles/attempts.json`. Gradle: `val copyBundledProfiles by tasks.registering(Copy::class)`, `android.sourceSets["main"].assets.srcDir(...)`, `preBuild` depends on it.
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:assembleDebug`; additionally `unzip -l app/build/outputs/apk/debug/app-debug.apk | grep assets/profiles/` — Expected: green; list empty as long as `profiles/` contains no JSON yet (README is not copied).
- [ ] **Step 5: Commit** `feat: device identity, capabilities and profile storage`

### Task 6: Wiring in the ServerController

**Files:**
- Modify: `app/src/main/java/com/pocketnode/server/service/ServerController.kt`, `app/src/main/java/com/pocketnode/server/PocketNodeApp.kt`
- Create: `app/src/main/java/com/pocketnode/server/profile/ProfileCoordinator.kt`
- Test: `app/src/test/java/com/pocketnode/server/profile/ProfileCoordinatorTest.kt`, `app/src/test/java/com/pocketnode/server/service/ServerControllerTest.kt`

**Interfaces:**
- Consumes: Tasks 1–5.
- Produces:
  ```kotlin
  data class ProfileStatus(val source: ProfileSource, val deviceName: String?, val measuredOn: String?, val optimizing: OptimizationProgress?,
      val lastResult: ModelMeasurement?, val engineOutdated: Boolean, val lastProblem: String?)
  class ProfileCoordinator(store: ProfileStore, identity: DeviceIdentity, capabilities: HardwareCapabilities, threadOptions: List<Int>,
      litertlmVersion: String, ramMb: Long, androidApi: Int, appVersion: String, today: () -> String, log: ServerLog) {
      val status: StateFlow<ProfileStatus>
      fun choiceFor(file: ModelFile, preference: AcceleratorPreference): EngineChoice?   // AUTO → profile; GPU/CPU → profile factor/threads, compute unit from the setting
      fun shouldAutoOptimize(file: ModelFile): Boolean
      suspend fun optimize(optimizer: EngineOptimizer, file: ModelFile, automatic: Boolean)   // saves profile or attempt, sets status
  }
  // ServerController
  fun startOptimization(modelId: String? = null)    // manual; takes the selected or loaded model
  fun cancelOptimization()
  ```
  `ApiDeps.profile` = `status.source` → `bundled`/`measured`/`none`, `optimizing` during the measurement.

- [ ] **Step 1: Write the failing tests**
  - `ProfileCoordinatorTest` (FakeBackend + real `EngineManager`, `@TempDir`):
    - `automatic optimization runs once on an unknown device` (`shouldAutoOptimize` true before, false after success; profile saved locally, `status.source == MEASURED`).
    - `bundled profile prevents automatic optimization` (asset profile for the same identity → false).
    - `cancel records cancelled and stops automatic runs`.
    - `too warm counts an attempt` (3× → false afterwards).
    - `interrupted attempt is counted on next start` (attempt "running" saved as `INTERRUPTED` before the measurement, overwritten on success).
    - `manual preference keeps the profile factor` (`GPU` chosen, profile says CPU/factor 1.5 → `EngineChoice(GPU, …, 1.5)`).
    - `engine outdated hint` (profile with `0.19.0`, current `0.20.0` → `engineOutdated == true`).
  - `ServerControllerTest`:
    - `unknown device optimizes before the first answer` (first request after start: 503 `optimizing`; after the end 200, `/health` `profile == measured`).
    - `health reports none without profile and optimization disabled` (attempt `CANCELLED` preset → `none`).
    - `manual optimization works with the server stopped` (server off, `startOptimization("m1")` → profile saved; the controller uses its own `EngineManager` with the same backend for this, which is discarded afterwards, and rejects a server start in the meantime with a message).
- [ ] **Step 2: Run** — Expected: compile error.
- [ ] **Step 3: Implement.** `startLocked` gives `EngineManager` `choiceFor = { coordinator.choiceFor(it, settings.accelerator) }`. After the start: if the selected or first model is due (`shouldAutoOptimize`), the automatic measurement starts in the controller scope; afterwards the winner is loaded. The attempt is noted as `INTERRUPTED` before the measurement and overwritten with the real outcome afterwards.
- [ ] **Step 4: Run** — Expected: green.
- [ ] **Step 5: Commit** `feat: apply profiles on loading, optimization automatic and manual`

### Task 7: NPU backend and NPU libraries

**Files:**
- Modify: `core/.../engine/litert/LiteRtRuntime.kt`, `core/.../engine/litert/LiteRtLmBackend.kt`, `app/src/main/java/com/pocketnode/server/PocketNodeApp.kt`
- Create: `core/src/main/kotlin/com/pocketnode/server/profile/NativeLibraryCheck.kt`, `app/src/main/java/com/pocketnode/server/profile/NpuLibraryStore.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/profile/NativeLibraryCheckTest.kt`, `app/src/test/java/com/pocketnode/server/profile/NpuLibraryStoreTest.kt`, existing `LiteRtMapping`/runtime test if present

**Interfaces:**
- Produces:
  ```kotlin
  fun isArm64Elf(header: ByteArray): Boolean               // ELF magic, class 64-bit, little endian, e_machine 183 (AArch64)
  fun safeLibraryName(entryName: String): String?          // only the last path part, must end in .so, otherwise null
  data class NpuLibrary(val name: String, val sizeBytes: Long, val sha256: String)
  sealed interface NpuImport { data class Added(val libraries: List<NpuLibrary>) : NpuImport; data class Rejected(val reason: String) : NpuImport }
  class NpuLibraryStore(dir: File) {
      fun list(): List<NpuLibrary>
      fun import(name: String, input: InputStream): NpuImport       // .so or .zip
      fun removeAll()
      fun fingerprint(): String?                                     // hash over all SHA-256, for the "changed" hint
  }
  // LiteRtLmBackend: new parameter npuLibraryDir: String? = null; supported contains NPU only if set
  // LiteRtRuntime: Accelerator.NPU -> Backend.NPU(nativeLibraryDir = npuLibraryDir)
  ```
- [ ] **Step 1: Write the failing tests**
  - `isArm64Elf`: real arm64 header (bytes `7F 45 4C 46 02 01 …`, `e_machine` at offset 18 = `0xB7 0x00`) → true; x86-64 (`0x3E`) → false; 32-bit → false; text → false; empty → false.
  - `safeLibraryName`: `"libX.so"` → `"libX.so"`; `"a/b/libX.so"` → `"libX.so"`; `"../libX.so"` → `"libX.so"`; `"libX.txt"` → null; `".so"` → null.
  - `NpuLibraryStoreTest`: `single so file is added read only` (file read-only, SHA-256 correct); `zip adds only arm64 so files` (ZIP with arm64 `.so`, x86 `.so`, `readme.txt`, `../evil.so` → only arm64 ones as `evil.so`/`lib.so` in `dir`, no file outside); `non elf is rejected`; `remove all empties the folder` (including read-only files); `fingerprint changes when libraries change`.
  - `LiteRtLmBackend` reports `NPU` in `supported` only with `npuLibraryDir`.
- [ ] **Step 2: Run** — Expected: compile error.
- [ ] **Step 3: Implement.** In `PocketNodeApp`: before the first `LiteRtLmBackend`, `Os.setenv("ADSP_LIBRARY_PATH", npuDir.path, true)` if `npuDir` contains libraries; `npuLibraryDir = npuDir.path` only then. `HardwareCapabilities.npuAvailable()` uses the same folder.
- [ ] **Step 4: Run** — Expected: green.
- [ ] **Step 5: Commit** `feat: NPU backend and NPU libraries from the app`

### Task 8: UI – overview and diagnosis

**Files:**
- Modify: `app/src/main/java/com/pocketnode/server/ui/OverviewViewModel.kt`, `OverviewScreen.kt`, `DiagnosisViewModel.kt`, `DiagnosisScreen.kt`, `MainActivity.kt`, `app/src/main/AndroidManifest.xml` (FileProvider), `app/src/main/res/xml/file_paths.xml`, strings (de/en)
- Test: `app/src/test/java/com/pocketnode/server/ui/OverviewViewModelTest.kt`, `DiagnosisViewModelTest.kt`, `app/src/test/java/com/pocketnode/server/ManifestTest.kt`

**Interfaces:**
- Consumes: `ProfileStatus`, `ServerController.startOptimization/cancelOptimization`, `ProfileStore.exportFile`, `NpuLibraryStore`.
- Produces: `OverviewUiState.profileLine: ProfileLine` (`Bundled(deviceName)`, `Measured(date)`, `None`, `Optimizing(index, total, accelerator)`); `DiagnosisViewModel` new: `optimization: StateFlow<ProfileStatus>`, `startOptimization()`, `cancelOptimization()`, `npuLibraries: StateFlow<List<NpuLibrary>>`, `importNpu(name, open)`, `removeNpu()`, `npuMessage`.

- [ ] **Step 1: Write the failing tests**
  - `OverviewViewModelTest`: `profile line shows bundled device`, `measured date`, `optimizing progress`, `none`.
  - `DiagnosisViewModelTest`: `start and cancel reach the controller`; `npu import result becomes a message` (Rejected → message, Added → list updated); `remove clears the list`.
  - `ManifestTest`: `file provider exports only the profile folder` (`file_paths.xml` contains only `cache-path` with `path="export/"`).
- [ ] **Step 2: Run** — Expected: compile error/FAIL.
- [ ] **Step 3: Implement.** Diagnosis: card "Engine optimization" (table candidate · load · prefill · decode · memory · result, winner in bold, hints "The profile comes from an older engine version – measuring again is recommended." for `engineOutdated` or "NPU libraries changed – measure again recommended" for a changed NPU fingerprint, buttons "Start optimization"/"Cancel"/"Export profile" via `Intent.ACTION_SEND` with `FileProvider` URI). Card "NPU libraries" (list with size and short SHA-256, "Add" with a one-time warning dialog, "Remove all"). "Copy" includes the active profile. Overview: profile line below the thermal line.
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green, lint 0 errors.
- [ ] **Step 5: Commit** `feat: profile and optimization in overview and diagnosis`

### Task 9: Docs and device test

**Files:**
- Modify: `README.md` (status stage 4, sections "Device profiles", "Contributing a device profile", "NPU libraries", error code `optimizing`), `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (section 9 and roadmap point to the new design)
- Create: `docs/geraetetest-stufe-4.md`

- [ ] **Step 1:** Adjust README and main design; checklist with: first start on the Pixel measures automatically (note duration, result), API meanwhile 503 `optimizing`, cancel and start again, export the profile and send it to Jan or into the repo (`profiles/google-pixel-7-pro.json`), then reinstall: the profile is recognized as "bundled", no measurement; NPU card: any non-ELF file is rejected.
- [ ] **Step 2: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 3: Commit** `docs: stage 4 – device profiles, contributing, NPU libraries, device test`
