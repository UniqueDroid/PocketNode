# Stufe 4 – Geräteprofile und Engine-Optimierung – Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** PocketNode wendet beim Laden eines Modells ein passendes Geräteprofil an (mitgeliefert oder gemessen), misst auf unbekannten Geräten selbst die beste Recheneinheit, lässt Profile exportieren und NPU-Bibliotheken in der App hinzufügen.

**Architecture:** Alle Regeln (Profil-Format, Abgleich, Gewinner, Gerätevorgabe, Speicherfaktor, Wiederholungsregel, Kandidatenliste) und der Messablauf liegen als reine Funktionen bzw. `EngineOptimizer` in `:core` und laufen gegen `FakeBackend`. `EngineManager` bekommt eine Profilwahl pro Modell, ein striktes Laden ohne Rückfall und einen Exklusiv-Modus für die Messung. `:app` liefert Geräte-Kennung, Fähigkeiten (OpenCL, NPU-Bibliotheken), Profilspeicher (Assets + lokal), Verdrahtung im `ServerController` und die Oberfläche.

**Tech Stack:** Kotlin, Coroutines, kotlinx.serialization, Ktor, Compose, LiteRT-LM 0.20.0, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-11-30-pocketnode-geraeteprofile-design.md` (Grundlage `docs/superpowers/specs/2026-11-27-pocketnode-design.md`)

## Global Constraints

- Schema-Version des Profils: `1`. Unbekannte Version oder kaputtes JSON → Profil überspringen, Protokollzeile, nie ein Absturz.
- Gewinner: höchste Decode-Token/s; NPU gewinnt, wenn sie höchstens 10 % hinter dem Besten liegt; bei unter 3 % Abstand GPU vor CPU.
- Speicherfaktor gemessen = Speicherzuwachs ÷ Dateigröße, mindestens 1,0; Standard ohne Profil 1,2; Puffer bleibt 512 MiB.
- Messung: etwa 256 Eingabe-Token, 64 Ausgabe-Token, `topK = 1`, zwei Durchläufe, der erste zählt nicht.
- Thermik vor jedem Kandidaten unter `MODERATE`, sonst bis zu 2 Minuten warten, dann Abbruch „Gerät zu warm“.
- Automatische Messung: höchstens 3 Versuche bei „zu warm“ oder Prozessende; keine weitere nach Nutzerabbruch oder „alle gescheitert“.
- API während der Messung: 503 `optimizing`, `Retry-After: 30`. `/health` bekommt `profile` ∈ {`bundled`, `measured`, `none`, `optimizing`}.
- Profil-Datei enthält nie Seriennummer, IP, API-Key, Pfade, App-Einstellungen.
- NPU-Bibliotheken: nur `arm64-v8a`-ELF, Ablage `files/npu/` (intern), schreibgeschützt, keine automatische Messung nach dem Hinzufügen.
- Profile im Repo: `profiles/<hersteller>-<modell>.json` (Kleinbuchstaben, Bindestriche), per Gradle in die Assets unter `profiles/`.
- Keine neue Bibliothek in `gradle/libs.versions.toml`.
- Texte deutsch und englisch. Verifikation: `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` → `tests N failed 0`, `exit=0`, Lint `0 errors`.

## Review Focus

1. Profil eines Geräts mit weniger RAM wird angewendet, Modell passt nicht: Speicherprüfung greift mit Profilfaktor, 503 `insufficient_memory`, kein Absturz.
2. Optimierung abgebrochen oder Prozess beendet, während ein Kandidat geladen ist: danach ist kein halbes Modell geladen, der Server nimmt wieder Anfragen an, der Versuch wird richtig gezählt.
3. Anfragen während der Optimierung (laufend und wartend): sofort 503 `optimizing`, keine Anfrage landet auf einem Mess-Kandidaten.
4. Kaputte oder fremde Profil-Datei in den Assets oder lokal: wird übersprungen, App startet normal.
5. NPU-Bibliothek, die keine arm64-ELF ist, oder ZIP mit Pfaden wie `../x.so`: wird abgewiesen, nichts landet außerhalb von `files/npu/`.

---

### Task 1: Profil-Format und Abgleich (`:core`)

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
  `Accelerator` bekommt `@Serializable`.

- [ ] **Step 1: Write the failing tests**
  - `ProfileJsonTest`: `round trip keeps every field`; `unknown schema version is rejected` (`schemaVersion = 2` → `Rejected`); `broken json is rejected` (`"{kaputt"` → `Rejected`, kein Throw); `unknown fields are ignored` (Zusatzfeld `"x": 1` → `Ok`); `encoded profile contains no path` (Profil mit `modelName = "gemma.litertlm"` → JSON enthält kein `/`).
  - `ProfileMatchingTest`:
    - `local measurement for this model wins` → `source == MEASURED`, Choice des Modelleintrags.
    - `local default applies to an unmeasured model` → `MEASURED`, `default`.
    - `bundled profile for the same device` (Hersteller + Modell gleich, Groß/Klein egal) → `BUNDLED_DEVICE`.
    - `bundled profile for the same soc` (anderes Gerät, gleicher `socManufacturer`+`socModel`) → `BUNDLED_SOC`.
    - `device match beats soc match` bei beiden vorhanden.
    - `nothing matches` → `NONE`, `choice == null`.
    - Modelleintrag wird über `modelName` und `sizeBytes` gefunden; gleicher Name, andere Größe → Gerätevorgabe.
    - `bundledFileName` für `("Google", "Pixel 7 Pro", …)` → `"google-pixel-7-pro.json"`.

- [ ] **Step 2: Run** `.superpowers/runall.sh` — Expected: Compile-Fehler (Klassen fehlen).
- [ ] **Step 3: Implement.** `Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }`. `decode` fängt jede Ausnahme und prüft `schemaVersion == PROFILE_SCHEMA_VERSION`.
- [ ] **Step 4: Run** — Expected: `tests N failed 0`.
- [ ] **Step 5: Commit** `feat: Geräteprofil-Format und Profilwahl`

### Task 2: Regeln für Gewinner, Vorgabe, Faktor, Kandidaten, Wiederholung (`:core`)

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/profile/OptimizationRules.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/profile/OptimizationRulesTest.kt`

**Interfaces:**
- Consumes: Task 1 Typen.
- Produces:
  ```kotlin
  data class Candidate(val accelerator: Accelerator, val cpuThreads: Int)
  fun pickWinner(results: List<CandidateResult>, memoryFactor: Double): EngineChoice?
  fun deriveDefault(models: List<ModelMeasurement>): EngineChoice?
  fun memoryFactor(growthBytes: Long, sizeBytes: Long): Double                 // >= 1.0
  fun cpuThreadOptions(maxFreqKhz: List<Long>): List<Int>                      // empfohlen + alle außer langsamste, ≤ 8, ohne Doppelte, aufsteigend
  fun candidates(gpuAvailable: Boolean, npuAvailable: Boolean, threadOptions: List<Int>): List<Candidate>
  fun unavailableResults(gpuAvailable: Boolean, npuAvailable: Boolean): List<CandidateResult>  // UNAVAILABLE-Einträge mit error "nicht vorhanden" / "Bibliotheken fehlen"
  enum class AttemptOutcome { CANCELLED, TOO_WARM, INTERRUPTED, ALL_FAILED, SUCCESS }
  data class AttemptRecord(val outcome: AttemptOutcome, val attempts: Int)
  const val MAX_AUTO_ATTEMPTS = 3
  fun autoOptimizationDue(record: AttemptRecord?): Boolean
  fun litertlmVersionDiffers(measured: String, current: String): Boolean      // Haupt- oder Nebenversion verschieden
  fun withMeasurement(profile: TaskProfile?, measurement: ModelMeasurement): TaskProfile  // ersetzt Eintrag gleichen Namens+Größe, Vorgabe neu
  ```

- [ ] **Step 1: Write the failing tests**
  - `fastest decode wins` (GPU 15, CPU 9 → GPU).
  - `npu wins within ten percent` (GPU 15, NPU 13.6 → NPU); `npu loses beyond ten percent` (GPU 15, NPU 13.4 → GPU).
  - `gpu beats cpu within three percent` (CPU 10, GPU 9.8 → GPU); CPU 10, GPU 9.6 → CPU mit dessen Threads.
  - `no ok result gives no winner` (nur FAILED/OUT_OF_MEMORY/UNAVAILABLE → `null`).
  - `default follows the majority` (2× GPU, 1× CPU → GPU); `tie goes to the latest measurement` (nach `measuredOn`, bei Gleichheit Listenreihenfolge).
  - `out of memory does not count against an accelerator` (Modell B: GPU OUT_OF_MEMORY, CPU gewinnt; Modell A: GPU gewinnt → Vorgabe GPU).
  - `default memory factor is the highest measured`; `threads come from the latest cpu measurement`.
  - `memory factor is at least one` (`memoryFactor(500, 1000) == 1.0`, `memoryFactor(1500, 1000) == 1.5`).
  - `thread options` (`[1800,1800,1800,1800,2350,2350,2850,2850]` → `[4]`; `[1000,2000,2000,2000,2000,2000,2000,2000,2000,2000]` → `[4, 8]`).
  - `candidates list only what is possible` (GPU false, NPU false, Threads `[4]` → nur `CPU/4`; alle true → `CPU/4, GPU, NPU`).
  - `auto optimization rules`: `null` → true; `CANCELLED` → false; `ALL_FAILED` → false; `SUCCESS` → false; `TOO_WARM` mit 1 und 2 → true, mit 3 → false; `INTERRUPTED` analog.
  - `litertlm version`: `0.20.0` vs `0.20.3` → false; `0.20.0` vs `0.21.0` → true; `1.0.0` vs `0.20.0` → true.
  - `new measurement replaces the same model and recomputes default`.

- [ ] **Step 2: Run** — Expected: Compile-Fehler.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** — Expected: grün.
- [ ] **Step 5: Commit** `feat: Regeln der Engine-Optimierung`

### Task 3: Profilwahl, striktes Laden und Exklusiv-Modus in der Engine (`:core`)

**Files:**
- Modify: `core/.../hardware/MemoryGuard.kt`, `core/.../engine/InferenceBackend.kt`, `core/.../engine/FakeBackend.kt`, `core/.../engine/EngineManager.kt`, `core/.../engine/EngineException.kt`, `core/.../api/Errors.kt`, `core/.../api/Module.kt`, `core/.../api/Dto.kt`, `core/.../engine/litert/LiteRtLmBackend.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/engine/EngineManagerTest.kt`, `core/src/test/kotlin/com/pocketnode/server/api/HealthTest.kt` (oder bestehende Health-Tests), `core/src/test/kotlin/com/pocketnode/server/hardware/MemoryGuardTest.kt`

**Interfaces:**
- Consumes: `EngineChoice` (Task 1).
- Produces:
  ```kotlin
  fun requiredMemoryBytes(model: ModelFile, factor: Double = DEFAULT_MEMORY_FACTOR): Long   // DEFAULT_MEMORY_FACTOR = 1.2
  // InferenceBackend
  suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean = false): LoadedModel   // strict: kein Rückfall, Fehler wird geworfen
  // FakeBackend neue Parameter
  val failAccelerators: Set<Accelerator> = emptySet(); val tokenDelayMsFor: Map<Accelerator, Long> = emptyMap()
  // EngineManager neuer Konstruktor-Parameter
  choiceFor: (ModelFile) -> EngineChoice? = { null }         // null → config.preferred / config.cpuThreads / Faktor 1.2
  // EngineManager neu
  suspend fun <T> exclusive(onStart: () -> Unit = {}, block: suspend (InferenceBackend) -> T): T   // Sperre, entlädt, state.optimizing = true, danach false, kein Modell geladen
  // EngineState neu
  val optimizing: Boolean = false
  // EngineException neu
  class Optimizing(val retryAfterSeconds: Int = 30) : EngineException   // → 503 optimizing, Retry-After
  // ApiDeps neu
  val profile: () -> String? = { null }    // HealthResponse.profile
  ```

- [ ] **Step 1: Write the failing tests**
  - `MemoryGuardTest`: `profile factor changes the requirement` (1 GiB × 1.5 + 512 MiB).
  - `EngineManagerTest`:
    - `choice from the profile decides accelerator and threads` (FakeBackend zeichnet `preferred`/`cpuThreads` auf → `CPU/6` aus `choiceFor`).
    - `profile memory factor is used for the memory check` (Faktor 3.0, freier Speicher reicht nur für 1.2 → `InsufficientMemory`).
    - `strict load does not fall back` (FakeBackend `failAccelerators = setOf(GPU)`, `strict = true` → Ausnahme; `strict = false` → CPU).
    - `requests during exclusive work get optimizing` (während `exclusive { delay(…) }` → `Optimizing` mit 30; danach wieder 200-Weg).
    - `exclusive waits for a running generation` (laufende Generierung endet regulär, erst dann startet der Block).
    - `exclusive leaves nothing loaded and clears the flag after an exception` (Block wirft → `loaded == null`, `optimizing == false`, `unloadCalls` gestiegen).
  - Health-Test: `/health` liefert `"profile":"measured"` aus `ApiDeps.profile`; Chat während `exclusive` → 503, Code `optimizing`, Header `Retry-After: 30`.

- [ ] **Step 2: Run** — Expected: Compile-Fehler bzw. FAIL.
- [ ] **Step 3: Implement.** `LiteRtLmBackend.load`: bei `strict` nur `listOf(preferred)`. `exclusive` hält `engineLock`, setzt `optimizing`, entlädt vorher und im `finally` (auch bei Abbruch, `NonCancellable`). `generate` prüft `state.optimizing` vor dem Einreihen und nach Erhalt der Sperre wie das Gate.
- [ ] **Step 4: Run** — Expected: grün.
- [ ] **Step 5: Commit** `feat: Profilwahl, striktes Laden und Exklusiv-Modus der Engine`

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
  }   // Abbruch durch den Nutzer = CancellationException
  class EngineOptimizer(
      engine: EngineManager, thermal: () -> ThermalLevel, availableMemoryBytes: () -> Long?,
      litertlmVersion: String, today: () -> String, nanoTime: () -> Long = System::nanoTime,
      thermalPollMs: Long = 5_000, thermalMaxWaitMs: Long = 120_000,
  ) {
      suspend fun optimize(model: ModelFile, candidates: List<Candidate>, unavailable: List<CandidateResult>, onProgress: (OptimizationProgress) -> Unit): OptimizationResult
  }
  val BENCHMARK_PROMPT: String   // ~256 Token, fester Text
  ```

- [ ] **Step 1: Write the failing tests** (FakeBackend mit `tokenDelayMsFor`, virtuelle Zeit über `runTest` + `testScheduler.currentTime` als `nanoTime`):
  - `measures every candidate and picks the fastest` (GPU 50 ms/Token, CPU 100 ms → `choice.accelerator == GPU`, zwei `OK`-Ergebnisse mit `decodeTps` ≈ 20 und ≈ 10).
  - `first run is warm up` (FakeBackend zählt `generate`-Aufrufe: 2 pro Kandidat; Werte nur aus dem zweiten).
  - `failed candidate is a result not an abort` (`failAccelerators = setOf(GPU)` → GPU `FAILED` mit Fehlertext, CPU gewinnt).
  - `insufficient memory is out of memory` (freier Speicher zu klein → `OUT_OF_MEMORY`, nicht geladen).
  - `all failed gives no choice` → `AllFailed`.
  - `waits for the device to cool down` (Thermik `MODERATE` für 30 s, dann `LIGHT` → misst normal).
  - `too warm after two minutes` (dauerhaft `SEVERE` → `TooWarm` mit bisherigen Ergebnissen).
  - `memory growth becomes the memory factor` (freier Speicher sinkt beim Laden um 1,5 × Größe → Faktor 1.5).
  - `cancel unloads and leaves the engine free` (Job abbrechen während Kandidat 2 → `loaded == null`, `optimizing == false`).
  - `unavailable results are kept in the measurement`.
  - `progress reports each candidate`.
- [ ] **Step 2: Run** — Expected: Compile-Fehler.
- [ ] **Step 3: Implement.** Alles innerhalb `engine.exclusive`. Pro Kandidat: Thermik prüfen/warten, freien Speicher messen, `requiredMemoryBytes(file)` gegen freien Speicher (sonst `OUT_OF_MEMORY`), `backend.load(strict = true)`, Zuwachs messen, zwei Läufe mit `maxTokens = 64`, `Sampling(topK = 1)`, Prefill = `usage.promptTokens` ÷ Zeit bis erstes Token, Decode = (Token − 1) ÷ Zeit ab erstem Token, entladen. Gewinner mit `pickWinner` und dem höchsten gemessenen Faktor.
- [ ] **Step 4: Run** — Expected: grün.
- [ ] **Step 5: Commit** `feat: EngineOptimizer misst Kandidaten und wählt den Gewinner`

### Task 5: Geräte-Kennung, Fähigkeiten und Profilspeicher (`:app`)

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/profile/DeviceIdentityReader.kt`, `.../profile/HardwareCapabilities.kt`, `.../profile/ProfileStore.kt`
- Create: `profiles/README.md` (Format, Dateiname, Beitragen)
- Modify: `app/build.gradle.kts` (Task `copyBundledProfiles` aus `$rootDir/profiles/*.json` nach `build/generated/profileAssets/profiles/`, als Assets-Quelle registriert)
- Test: `app/src/test/java/com/pocketnode/server/profile/ProfileStoreTest.kt`

**Interfaces:**
- Consumes: Task 1, Task 2 (`AttemptRecord`, `withMeasurement`).
- Produces:
  ```kotlin
  object DeviceIdentityReader { fun current(): DeviceIdentity }                   // Build.*
  class HardwareCapabilities(npuDir: File, vendorLibDirs: List<File> = listOf(File("/vendor/lib64"), File("/system/vendor/lib64"))) {
      fun gpuAvailable(): Boolean          // libOpenCL.so oder libOpenCL-pixel.so vorhanden
      fun npuAvailable(): Boolean          // npuDir enthält mindestens eine .so
  }
  class ProfileStore(filesDir: File, readBundled: () -> List<Pair<String, String>>, log: ServerLog) {
      fun bundled(): List<DeviceProfile>                // ungültige werden übersprungen und geloggt
      fun local(): DeviceProfile?
      fun saveMeasurement(base: DeviceProfile, measurement: ModelMeasurement)       // schreibt files/profiles/local.json
      fun attempt(identity: DeviceIdentity, modelName: String, sizeBytes: Long): AttemptRecord?
      fun recordAttempt(identity: DeviceIdentity, modelName: String, sizeBytes: Long, outcome: AttemptOutcome)
      fun exportFile(): File?                           // Kopie unter cacheDir/export/<bundledFileName>
  }
  ```

- [ ] **Step 1: Write the failing tests** (`@TempDir`):
  - `broken bundled profile is skipped and logged` (eine gültige, eine kaputte → 1 Profil, 1 WARN-Zeile).
  - `local measurement is saved and read back`.
  - `second measurement keeps the first model` (zwei Modelle → beide Einträge, Vorgabe neu).
  - `attempts are counted per model` (`TOO_WARM` zweimal → `attempts == 2`; anderes Modell unberührt).
  - `export uses the bundled file name and contains no path` (Datei heißt `google-pixel-7-pro.json`, Inhalt ohne `/data/`).
  - `HardwareCapabilities`: Temp-Verzeichnisse mit/ohne `libOpenCL-pixel.so` bzw. `.so` in `npuDir`.
- [ ] **Step 2: Run** — Expected: Compile-Fehler.
- [ ] **Step 3: Implement.** Versuche als kleine JSON-Datei `files/profiles/attempts.json`. Gradle: `val copyBundledProfiles by tasks.registering(Copy::class)`, `android.sourceSets["main"].assets.srcDir(...)`, `preBuild` hängt davon ab.
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:assembleDebug`; zusätzlich `unzip -l app/build/outputs/apk/debug/app-debug.apk | grep assets/profiles/` — Expected: grün; Liste leer, solange `profiles/` noch kein JSON enthält (README wird nicht kopiert).
- [ ] **Step 5: Commit** `feat: Geräte-Kennung, Fähigkeiten und Profilspeicher`

### Task 6: Verdrahtung im ServerController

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
      fun choiceFor(file: ModelFile, preference: AcceleratorPreference): EngineChoice?   // AUTO → Profil; GPU/CPU → Profil-Faktor/Threads, Recheneinheit aus der Einstellung
      fun shouldAutoOptimize(file: ModelFile): Boolean
      suspend fun optimize(optimizer: EngineOptimizer, file: ModelFile, automatic: Boolean)   // speichert Profil bzw. Versuch, setzt status
  }
  // ServerController
  fun startOptimization(modelId: String? = null)    // von Hand; nimmt ausgewähltes bzw. geladenes Modell
  fun cancelOptimization()
  ```
  `ApiDeps.profile` = `status.source` → `bundled`/`measured`/`none`, während Messung `optimizing`.

- [ ] **Step 1: Write the failing tests**
  - `ProfileCoordinatorTest` (FakeBackend + echter `EngineManager`, `@TempDir`):
    - `automatic optimization runs once on an unknown device` (`shouldAutoOptimize` true vor, false nach Erfolg; Profil lokal gespeichert, `status.source == MEASURED`).
    - `bundled profile prevents automatic optimization` (Asset-Profil für dieselbe Identität → false).
    - `cancel records cancelled and stops automatic runs`.
    - `too warm counts an attempt` (3× → danach false).
    - `interrupted attempt is counted on next start` (Versuch „läuft“ vor Messung als `INTERRUPTED` gespeichert, bei Erfolg überschrieben).
    - `manual preference keeps the profile factor` (`GPU` gewählt, Profil sagt CPU/Faktor 1.5 → `EngineChoice(GPU, …, 1.5)`).
    - `engine outdated hint` (Profil mit `0.19.0`, aktuell `0.20.0` → `engineOutdated == true`).
  - `ServerControllerTest`:
    - `unknown device optimizes before the first answer` (erste Anfrage nach Start: 503 `optimizing`; nach Ende 200, `/health` `profile == measured`).
    - `health reports none without profile and optimization disabled` (Versuch `CANCELLED` vorbelegt → `none`).
    - `manual optimization works with the server stopped` (Server aus, `startOptimization("m1")` → Profil gespeichert; der Controller nutzt dafür einen eigenen `EngineManager` mit demselben Backend, der danach verworfen wird, und lehnt einen Server-Start währenddessen mit einer Meldung ab).
- [ ] **Step 2: Run** — Expected: Compile-Fehler.
- [ ] **Step 3: Implement.** `startLocked` gibt `EngineManager` `choiceFor = { coordinator.choiceFor(it, settings.accelerator) }`. Nach dem Start: ist das ausgewählte bzw. erste Modell fällig (`shouldAutoOptimize`), startet die automatische Messung im Controller-Scope; danach wird der Gewinner geladen. Versuch wird vor der Messung als `INTERRUPTED` vermerkt und danach mit dem echten Ausgang überschrieben.
- [ ] **Step 4: Run** — Expected: grün.
- [ ] **Step 5: Commit** `feat: Profile beim Laden anwenden, Optimierung automatisch und von Hand`

### Task 7: NPU-Backend und NPU-Bibliotheken

**Files:**
- Modify: `core/.../engine/litert/LiteRtRuntime.kt`, `core/.../engine/litert/LiteRtLmBackend.kt`, `app/src/main/java/com/pocketnode/server/PocketNodeApp.kt`
- Create: `core/src/main/kotlin/com/pocketnode/server/profile/NativeLibraryCheck.kt`, `app/src/main/java/com/pocketnode/server/profile/NpuLibraryStore.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/profile/NativeLibraryCheckTest.kt`, `app/src/test/java/com/pocketnode/server/profile/NpuLibraryStoreTest.kt`, bestehender `LiteRtMapping`/Runtime-Test falls vorhanden

**Interfaces:**
- Produces:
  ```kotlin
  fun isArm64Elf(header: ByteArray): Boolean               // ELF-Magie, Klasse 64 Bit, Little Endian, e_machine 183 (AArch64)
  fun safeLibraryName(entryName: String): String?          // nur letzter Pfadteil, muss auf .so enden, sonst null
  data class NpuLibrary(val name: String, val sizeBytes: Long, val sha256: String)
  sealed interface NpuImport { data class Added(val libraries: List<NpuLibrary>) : NpuImport; data class Rejected(val reason: String) : NpuImport }
  class NpuLibraryStore(dir: File) {
      fun list(): List<NpuLibrary>
      fun import(name: String, input: InputStream): NpuImport       // .so oder .zip
      fun removeAll()
      fun fingerprint(): String?                                     // Hash über alle SHA-256, für „geändert“-Hinweis
  }
  // LiteRtLmBackend: neuer Parameter npuLibraryDir: String? = null; supported enthält NPU nur wenn gesetzt
  // LiteRtRuntime: Accelerator.NPU -> Backend.NPU(nativeLibraryDir = npuLibraryDir)
  ```
- [ ] **Step 1: Write the failing tests**
  - `isArm64Elf`: echter arm64-Kopf (Bytes `7F 45 4C 46 02 01 …`, `e_machine` an Offset 18 = `0xB7 0x00`) → true; x86-64 (`0x3E`) → false; 32-Bit → false; Text → false; leer → false.
  - `safeLibraryName`: `"libX.so"` → `"libX.so"`; `"a/b/libX.so"` → `"libX.so"`; `"../libX.so"` → `"libX.so"`; `"libX.txt"` → null; `".so"` → null.
  - `NpuLibraryStoreTest`: `single so file is added read only` (Datei schreibgeschützt, SHA-256 korrekt); `zip adds only arm64 so files` (ZIP mit arm64-`.so`, x86-`.so`, `readme.txt`, `../evil.so` → nur arm64 als `evil.so`/`lib.so` in `dir`, keine Datei außerhalb); `non elf is rejected`; `remove all empties the folder` (auch schreibgeschützte Dateien); `fingerprint changes when libraries change`.
  - `LiteRtLmBackend` meldet `NPU` in `supported` nur mit `npuLibraryDir`.
- [ ] **Step 2: Run** — Expected: Compile-Fehler.
- [ ] **Step 3: Implement.** In `PocketNodeApp`: vor dem ersten `LiteRtLmBackend` `Os.setenv("ADSP_LIBRARY_PATH", npuDir.path, true)`, wenn `npuDir` Bibliotheken enthält; `npuLibraryDir = npuDir.path` nur dann. `HardwareCapabilities.npuAvailable()` nutzt denselben Ordner.
- [ ] **Step 4: Run** — Expected: grün.
- [ ] **Step 5: Commit** `feat: NPU-Backend und NPU-Bibliotheken aus der App`

### Task 8: Oberfläche – Übersicht und Diagnose

**Files:**
- Modify: `app/src/main/java/com/pocketnode/server/ui/OverviewViewModel.kt`, `OverviewScreen.kt`, `DiagnosisViewModel.kt`, `DiagnosisScreen.kt`, `MainActivity.kt`, `app/src/main/AndroidManifest.xml` (FileProvider), `app/src/main/res/xml/file_paths.xml`, Strings (de/en)
- Test: `app/src/test/java/com/pocketnode/server/ui/OverviewViewModelTest.kt`, `DiagnosisViewModelTest.kt`, `app/src/test/java/com/pocketnode/server/ManifestTest.kt`

**Interfaces:**
- Consumes: `ProfileStatus`, `ServerController.startOptimization/cancelOptimization`, `ProfileStore.exportFile`, `NpuLibraryStore`.
- Produces: `OverviewUiState.profileLine: ProfileLine` (`Bundled(deviceName)`, `Measured(date)`, `None`, `Optimizing(index, total, accelerator)`); `DiagnosisViewModel` neu: `optimization: StateFlow<ProfileStatus>`, `startOptimization()`, `cancelOptimization()`, `npuLibraries: StateFlow<List<NpuLibrary>>`, `importNpu(name, open)`, `removeNpu()`, `npuMessage`.

- [ ] **Step 1: Write the failing tests**
  - `OverviewViewModelTest`: `profile line shows bundled device`, `measured date`, `optimizing progress`, `none`.
  - `DiagnosisViewModelTest`: `start and cancel reach the controller`; `npu import result becomes a message` (Rejected → Meldung, Added → Liste aktualisiert); `remove clears the list`.
  - `ManifestTest`: `file provider exports only the profile folder` (`file_paths.xml` enthält nur `cache-path` mit `path="export/"`).
- [ ] **Step 2: Run** — Expected: Compile-Fehler/FAIL.
- [ ] **Step 3: Implement.** Diagnose: Karte „Engine-Optimierung“ (Tabelle Kandidat · Laden · Prefill · Decode · Speicher · Ergebnis, Gewinner fett, Hinweise „neu messen empfohlen“ bei `engineOutdated` oder geändertem NPU-Fingerabdruck, Knöpfe Starten/Abbrechen/Exportieren über `Intent.ACTION_SEND` mit `FileProvider`-URI). Karte „NPU-Bibliotheken“ (Liste mit Größe und kurzem SHA-256, „Hinzufügen“ mit einmaligem Warn-Dialog, „Alle entfernen“). „Kopieren“ nimmt das aktive Profil auf. Übersicht: Profil-Zeile unter der Thermik-Zeile.
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: grün, Lint 0 Fehler.
- [ ] **Step 5: Commit** `feat: Profil und Optimierung in Übersicht und Diagnose`

### Task 9: Doku und Gerätetest

**Files:**
- Modify: `README.md` (Status Stufe 4, Abschnitte „Device profiles“, „Contributing a device profile“, „NPU libraries“, Fehlercode `optimizing`), `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (Abschnitt 9 und Fahrplan verweisen auf das neue Design)
- Create: `docs/geraetetest-stufe-4.md`

- [ ] **Step 1:** README und Haupt-Design anpassen; Checkliste mit: erster Start auf dem Pixel misst automatisch (Dauer, Ergebnis notieren), API währenddessen 503 `optimizing`, Abbrechen und erneut starten, Profil exportieren und an Jan bzw. ins Repo (`profiles/google-pixel-7-pro.json`), danach Neuinstallation: Profil wird als „mitgeliefert“ erkannt, keine Messung; NPU-Karte: eine beliebige Nicht-ELF-Datei wird abgewiesen.
- [ ] **Step 2: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: grün.
- [ ] **Step 3: Commit** `docs: Stufe 4 – Geräteprofile, Beitragen, NPU-Bibliotheken, Gerätetest`
