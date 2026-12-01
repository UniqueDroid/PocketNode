# Stage 5 – Dedicated server operation – Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** PocketNode uses a dedicated server phone up to a reasonable limit: heat limits by thermal level and battery temperature, all CPU cores as a measured variant, a server mode with the screen on, a charge-limit hint.

**Architecture:** The heat rules (limits, anti-flapping) and the thread variants are pure functions or a small state holder in `:core`. `ThermalMonitor` additionally provides the battery temperature as a flow; the `ServerController` evaluates level and battery together. Server mode and charge hint are app UI backed by testable pure functions.

**Tech Stack:** Kotlin, Coroutines, Compose, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-01-pocketnode-server-betrieb-design.md` (based on `docs/superpowers/specs/2026-11-27-pocketnode-design.md`)

## Global Constraints

- Reject new requests (503 `too_hot`, `Retry-After: 30`): level ≥ `CRITICAL` **or** battery ≥ 45.0 °C.
- Abort the running answer: level ≥ `EMERGENCY` **or** battery ≥ 50.0 °C.
- Admit again after rejecting: level < `CRITICAL` **and** (battery ≤ 42.0 °C or unknown).
- Unknown battery temperature (`null`): only the level counts.
- The optimization still waits until the level is < `MODERATE` (unchanged).
- CPU variants: recommended threads, fast cores, all cores; each at most 8; no duplicates, ascending.
- Server mode: window brightness 0.01, `FLAG_KEEP_SCREEN_ON`, system bars hidden, status lines move every 60 s, exit by double tap or back, the server keeps running.
- Charge hint: charging **and** battery ≥ 90 %, not dismissed, not known to be limited.
- Limits as constants in one place in `:core`.
- UI texts in German and English. Code comments, KDoc, log lines, commit messages and docs in English (Jan's rule for everything on GitHub; only the device-test checklists `docs/geraetetest-*.md` stay German).
- Every test returns `Unit` (JUnit 5 silently skips test methods that return a value).
- No new library. Verification: `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` → `tests N failed 0`, `exit=0`, lint `0 errors`.

## Review Focus

1. Battery temperature hovers around 45 °C: the server does not flip between rejecting and admitting every second.
2. The battery broadcast delivers no value or nonsense (e.g. −273 °C, `Int.MIN_VALUE`): no crash, only the level counts.
3. Server mode while the server stops or crashes: the display shows it, back leads out, no stuck keep-screen-on.
4. Server mode on start, but the app is not visible after boot (autostart): no crash, no activity start from the background.
5. Running answer when the battery reaches 50 °C: abort with `too_hot` to the client, the server stays ready.

---

### Task 1: Heat rules and CPU variants (`:core`)

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/hardware/HeatGuard.kt`
- Modify: `core/src/main/kotlin/com/pocketnode/server/profile/OptimizationRules.kt` (`cpuThreadOptions`)
- Test: `core/src/test/kotlin/com/pocketnode/server/hardware/HeatGuardTest.kt`, `core/src/test/kotlin/com/pocketnode/server/profile/OptimizationRulesTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  const val BATTERY_REJECT_C = 45.0
  const val BATTERY_ABORT_C = 50.0
  const val BATTERY_READMIT_C = 42.0
  data class HeatReading(val level: ThermalLevel, val batteryC: Double?)
  /** Plausible battery temperature or null (outside −20..90 °C counts as unknown). */
  fun plausibleBatteryC(value: Double?): Double?
  /** State holder with anti-flapping; thread-safe. */
  class HeatGuard {
      val rejecting: Boolean
      fun evaluate(reading: HeatReading): ThermalAction    // ADMIT, REJECT_NEW, ABORT_RUNNING
  }
  ```
  `thermalAction(level)` in `ThermalPolicy.kt` stays for existing callers but is no longer used by the server.

- [ ] **Step 1: Write the failing tests**
  - `severe alone is admitted now` (SEVERE, 30 °C → ADMIT); `critical rejects` (CRITICAL, null → REJECT_NEW); `emergency aborts`.
  - `battery 45 rejects` (NONE, 45.0 → REJECT_NEW); `battery 44.9 admits`; `battery 50 aborts` (NONE, 50.0 → ABORT_RUNNING).
  - `hysteresis keeps rejecting until 42` (45 → REJECT; 43 → REJECT; 42 → ADMIT; 44 → ADMIT; 45 → REJECT).
  - `level drop alone readmits when battery is cool` (CRITICAL, 30 → REJECT; SEVERE, 30 → ADMIT).
  - `unknown battery counts only the level` (NONE, null → ADMIT; after REJECT by battery 46 and then null → ADMIT).
  - `implausible battery values are ignored` (`plausibleBatteryC(-273.0)`, `(Int.MIN_VALUE / 10.0)`, `(150.0)` → null; `(31.5)` → 31.5).
  - `OptimizationRulesTest`: adapt and extend `thread options`: Pixel 7 Pro frequencies `[1803000×4, 2348000×2, 2850000×2]` → `[4, 8]`; 10 cores → `[4, 8]` (cap 8); 4 equal cores → `[4]`; empty → `[1]`.
- [ ] **Step 2: Run** `.superpowers/runall.sh` — Expected: compile error or FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** — Expected: green.
- [ ] **Step 5: Commit** `feat: heat limits with battery temperature and anti-flapping, all cores as CPU variant`

### Task 2: Battery temperature in the server

**Files:**
- Modify: `app/src/main/java/com/pocketnode/server/hardware/ThermalMonitor.kt`, `app/src/main/java/com/pocketnode/server/service/ServerController.kt`, `app/src/main/java/com/pocketnode/server/PocketNodeApp.kt`, `app/src/main/java/com/pocketnode/server/ui/OverviewViewModel.kt`, `app/src/main/java/com/pocketnode/server/ui/OverviewScreen.kt`, strings
- Test: `app/src/test/java/com/pocketnode/server/service/ServerControllerTest.kt`, `app/src/test/java/com/pocketnode/server/ui/OverviewViewModelTest.kt`

**Interfaces:**
- Consumes: Task 1.
- Produces:
  ```kotlin
  // ThermalMonitor
  val battery: StateFlow<Double?>         // from ACTION_BATTERY_CHANGED (registered receiver), plausibleBatteryC
  val heat: StateFlow<HeatReading>        // level + battery combined
  // ServerController: parameter thermal: StateFlow<ThermalLevel> → heat: StateFlow<HeatReading>
  val heatAction: StateFlow<ThermalAction>  // current HeatGuard state, for the overview
  ```
- [ ] **Step 1: Write the failing tests** (ServerControllerTest with `MutableStateFlow<HeatReading>`):
  - `severe level no longer rejects` (SEVERE, null → 200).
  - `hot battery rejects with too_hot` (NONE, 46.0 → 503 `too_hot`, `Retry-After: 30`).
  - `battery must cool to 42 before requests are admitted again` (46 → 503; 43 → 503; 42 → 200).
  - `battery at 50 aborts a running answer` (running answer with `tokenDelayMs`, then 50.0 → answer ends with `too_hot`; then battery 30 → next request 200).
  - `heat transitions are logged once` (reject → 1 WARN line with level and °C; admit again → 1 INFO line; same state again → no further line).
  - `optimizer still waits below moderate` (existing behaviour via `heat.value.level`).
  - `OverviewViewModelTest`: `thermal warning follows the heat guard` (warning on REJECT_NEW/ABORT_RUNNING, not on SEVERE alone).
- [ ] **Step 2: Run** — Expected: compile error.
- [ ] **Step 3: Implement.** Register the receiver for `ACTION_BATTERY_CHANGED` once in `ThermalMonitor` (lives with the app). In the controller a `HeatGuard` replaces the old `thermalAction` check in the gate and in the abort job; the job observes `heat` instead of `thermal`. Overview text when hot: "Device too hot (level x, battery y °C) …" (de/en).
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 5: Commit** `feat: server evaluates thermal level and battery temperature together`

### Task 3: Server mode

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/ui/ServerModeActivity.kt`, `app/src/main/java/com/pocketnode/server/ui/ServerModeState.kt`
- Modify: `app/src/main/AndroidManifest.xml`, `OverviewScreen.kt`, `OverviewViewModel.kt`, `settings/Settings.kt`, `settings/SettingsStore.kt`, `ui/SettingsScreen.kt`, `ui/SettingsViewModel.kt`, `ui/MainActivity.kt`, strings
- Test: `app/src/test/java/com/pocketnode/server/ui/ServerModeStateTest.kt`, `app/src/test/java/com/pocketnode/server/settings/SettingsStoreTest.kt`, `app/src/test/java/com/pocketnode/server/ManifestTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  // Settings
  val serverModeOnStart: Boolean = false
  // ServerModeState.kt (pure, testable)
  data class ServerModeLines(val address: String?, val model: String?, val accelerator: String?, val queue: Int, val thermal: ThermalLevel, val batteryC: Double?, val lastTokensPerSecond: Double?, val running: Boolean)
  fun serverModeLines(status: ServerStatus, address: String?, heat: HeatReading): ServerModeLines
  /** Random position of the text block, fully on screen: (x, y) in px. */
  fun nextPosition(screenW: Int, screenH: Int, blockW: Int, blockH: Int, random: Random): Pair<Int, Int>
  class ExitGesture(nowMs: () -> Long) { fun tap(): Boolean }   // true on the second tap within 5 000 ms; the first tap shows the hint
  ```
- [ ] **Step 1: Write the failing tests**
  - `ServerModeStateTest`: `lines show address model queue and heat` (Running with model on GPU, 2 waiting, 12.3 tok/s, MODERATE, 38.5 °C); `stopped server is shown as stopped` (`running == false`, address null); `position always keeps the block on screen` (1000 random runs, block 400×200 on 1080×2400 → 0 ≤ x ≤ 680, 0 ≤ y ≤ 2200; block larger than the screen → (0, 0)); `second tap within five seconds exits` (tap → false, +4 999 ms tap → true; tap, +5 001 ms tap → false).
  - `SettingsStoreTest`: `server mode on start defaults to off and is saved`.
  - `ManifestTest`: `server mode activity is not exported`.
- [ ] **Step 2: Run** — Expected: compile error.
- [ ] **Step 3: Implement.** Own activity (`exported="false"`, full screen, `FLAG_KEEP_SCREEN_ON`, `screenBrightness = 0.01f`, system bars hidden via `WindowInsetsControllerCompat`, black background, grey text ~12 sp). Content from `ServerController.status`, address from `DeviceInfo` (IO), heat from `ThermalMonitor.heat`. New position every 60 s. Tap → hint for 5 s "Double-tap to exit"; second tap or back → `finish()`. Overview: "Server mode" button only while the server runs. Setting "Server mode on start": `MainActivity` opens the server mode when the server runs (or switches to running after start) and the setting is on, only while `MainActivity` itself is visible (never from the background or from the `BootReceiver`).
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 5: Commit** `feat: server mode with a dark always-on screen`

### Task 4: Charge-limit hint

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/hardware/ChargeState.kt`
- Modify: `app/src/main/java/com/pocketnode/server/hardware/ThermalMonitor.kt` (charge state from the same battery receiver), `OverviewViewModel.kt`, `OverviewScreen.kt`, `PocketNodeApp.kt`, strings
- Test: `app/src/test/java/com/pocketnode/server/hardware/ChargeStateTest.kt`, `app/src/test/java/com/pocketnode/server/ui/OverviewViewModelTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  data class ChargeState(val charging: Boolean, val levelPercent: Int?, val limited: Boolean?)
  fun chargeHintVisible(state: ChargeState, dismissed: Boolean): Boolean
  // ThermalMonitor
  val charge: StateFlow<ChargeState>
  // OverviewUiState
  val chargeHint: Boolean
  ```
- [ ] **Step 1: Write the failing tests**
  - `hint shows when charging at ninety percent or more` (true, 90, null → true; true, 89 → false; false, 100 → false).
  - `hint stays hidden after dismiss`; `hint hidden when the system reports a limit` (`limited == true` → false); `unknown level hides the hint`.
  - `OverviewViewModelTest`: `charge hint reaches the overview state` and `dismiss is remembered` (injected save/read).
- [ ] **Step 2: Run** — Expected: compile error.
- [ ] **Step 3: Implement.** Charge state from `ACTION_BATTERY_CHANGED` (`EXTRA_STATUS` CHARGING/FULL, `EXTRA_LEVEL`/`EXTRA_SCALE`). `limited`: only set when readable without special permissions (e.g. `BatteryManager.BATTERY_PROPERTY_CHARGING_POLICY` from API 34; `null` on `SecurityException` or an unknown value). Card on the overview with the text (de: „Für den Dauerbetrieb die Ladung begrenzen: Einstellungen → Akku → Ladeoptimierung → auf 80 % begrenzen.“ / en: "For continuous operation, limit charging: Settings → Battery → Charging optimization → Limit to 80 %."), button "Battery settings" (`Intent.ACTION_POWER_USAGE_SUMMARY`, fallback `Settings.ACTION_SETTINGS`, catch `ActivityNotFoundException`) and "Hide" (SharedPreferences).
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 5: Commit** `feat: charge-limit hint for continuous operation`

### Task 5: Docs and device test

**Files:**
- Modify: `README.md` (status stage 5, section "Continuous operation": new heat limits, server mode, charge limit, CPU variants), `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (section 8 thermal: pointer to the new limits)
- Create: `docs/geraetetest-stufe-5.md` (German — Jan's test instructions stay German; same format as stage 4)

- [ ] **Step 1:** Update README and main design. Checklist with: start/exit server mode (double tap, back), brightness and moving display, response time with server mode vs. screen off (ping and `curl` time), 30 min sustained load with `scripts/dauerlast.sh` in server mode (highest level, highest battery temperature, tokens/s start/end, whether and when 503 `too_hot` came), restart the optimization → CPU 4 and 8 threads appear, charge hint at ≥ 90 % on the charger, "Server mode on start" with an app restart.
- [ ] **Step 2: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 3: Commit** `docs: stage 5 – server operation, device test`
