# Stufe 5 – Dedizierter Server-Betrieb – Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** PocketNode nutzt ein reines Server-Handy bis an die vertretbare Grenze: Hitzegrenzen nach Thermik-Stufe und Akkutemperatur, alle CPU-Kerne als Messvariante, ein Server-Modus mit Bildschirm an, ein Hinweis zur Ladegrenze.

**Architecture:** Die Hitzeregeln (Grenzen, Pendelschutz) und die Thread-Varianten sind reine Funktionen bzw. ein kleiner Zustandshalter in `:core`. `ThermalMonitor` liefert zusätzlich die Akkutemperatur als Fluss; der `ServerController` bewertet Stufe und Akku zusammen. Server-Modus und Ladehinweis sind App-Oberfläche mit testbaren reinen Funktionen.

**Tech Stack:** Kotlin, Coroutines, Compose, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-01-pocketnode-server-betrieb-design.md` (Grundlage `docs/superpowers/specs/2026-11-27-pocketnode-design.md`)

## Global Constraints

- Neue Anfragen ablehnen (503 `too_hot`, `Retry-After: 30`): Stufe ≥ `CRITICAL` **oder** Akku ≥ 45,0 °C.
- Laufende Antwort abbrechen: Stufe ≥ `EMERGENCY` **oder** Akku ≥ 50,0 °C.
- Wieder annehmen, nachdem abgelehnt wurde: Stufe < `CRITICAL` **und** (Akku ≤ 42,0 °C oder unbekannt).
- Unbekannte Akkutemperatur (`null`): nur die Stufe zählt.
- Die Optimierung wartet weiter, bis die Stufe < `MODERATE` ist (unverändert).
- CPU-Varianten: empfohlene Threads, schnelle Kerne, alle Kerne; je höchstens 8; ohne Doppelte, aufsteigend.
- Server-Modus: Helligkeit des Fensters 0,01, `FLAG_KEEP_SCREEN_ON`, Systemleisten aus, Statuszeilen wandern alle 60 s, Beenden per Doppeltippen oder Zurück, Server läuft weiter.
- Ladehinweis: am Ladegerät **und** Akku ≥ 90 %, nicht ausgeblendet, nicht als begrenzt bekannt.
- Grenzwerte als Konstanten an einer Stelle in `:core`.
- Texte deutsch und englisch. Jeder Test gibt `Unit` zurück (JUnit 5 überspringt Tests mit Rückgabewert still).
- Keine neue Bibliothek. Verifikation: `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` → `tests N failed 0`, `exit=0`, Lint `0 errors`.

## Review Focus

1. Akkutemperatur pendelt um 45 °C: Server schaltet nicht im Sekundentakt zwischen Ablehnen und Annehmen.
2. Akku-Broadcast liefert keinen Wert oder Unsinn (z. B. −273 °C, Int.MIN_VALUE): kein Absturz, nur die Stufe zählt.
3. Server-Modus, während der Server stoppt oder abstürzt: Anzeige zeigt das, Zurück führt heraus, keine hängende Bildschirmsperre.
4. Server-Modus beim Start, aber App ist nach dem Booten nicht sichtbar (Autostart): kein Absturz, kein Start einer Activity aus dem Hintergrund.
5. Laufende Antwort, wenn der Akku 50 °C erreicht: Abbruch mit `too_hot` an den Client, Server bleibt bereit.

---

### Task 1: Hitzeregeln und CPU-Varianten (`:core`)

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
  /** Plausible Akkutemperatur oder null (außerhalb −20..90 °C gilt als unbekannt). */
  fun plausibleBatteryC(value: Double?): Double?
  /** Zustandshalter mit Pendelschutz; threadsicher. */
  class HeatGuard {
      val rejecting: Boolean
      fun evaluate(reading: HeatReading): ThermalAction    // ADMIT, REJECT_NEW, ABORT_RUNNING
  }
  ```
  `thermalAction(level)` aus `ThermalPolicy.kt` bleibt für bestehende Aufrufer, wird aber vom Server nicht mehr benutzt.
- [ ] **Step 1: Write the failing tests**
  - `severe alone is admitted now` (SEVERE, 30 °C → ADMIT); `critical rejects` (CRITICAL, null → REJECT_NEW); `emergency aborts`.
  - `battery 45 rejects` (NONE, 45.0 → REJECT_NEW); `battery 44.9 admits`; `battery 50 aborts` (NONE, 50.0 → ABORT_RUNNING).
  - `hysteresis keeps rejecting until 42` (45 → REJECT; 43 → REJECT; 42 → ADMIT; 44 → ADMIT; 45 → REJECT).
  - `level drop alone readmits when battery is cool` (CRITICAL, 30 → REJECT; SEVERE, 30 → ADMIT).
  - `unknown battery counts only the level` (NONE, null → ADMIT; nach REJECT durch Akku 46 und dann null → ADMIT).
  - `implausible battery values are ignored` (`plausibleBatteryC(-273.0)`, `(Int.MIN_VALUE / 10.0)`, `(150.0)` → null; `(31.5)` → 31.5).
  - `OptimizationRulesTest`: `thread options` anpassen und erweitern: Pixel-7-Pro-Frequenzen `[1803000×4, 2348000×2, 2850000×2]` → `[4, 8]`; 10 Kerne → `[4, 8]` (Deckel 8); 4 gleiche Kerne → `[4]`; leer → `[1]`.
- [ ] **Step 2: Run** `.superpowers/runall.sh` — Expected: Compile-Fehler bzw. FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** — Expected: grün.
- [ ] **Step 5: Commit** `feat: Hitzegrenzen mit Akkutemperatur und Pendelschutz, alle Kerne als CPU-Variante`

### Task 2: Akkutemperatur im Server

**Files:**
- Modify: `app/src/main/java/com/pocketnode/server/hardware/ThermalMonitor.kt`, `app/src/main/java/com/pocketnode/server/service/ServerController.kt`, `app/src/main/java/com/pocketnode/server/PocketNodeApp.kt`, `app/src/main/java/com/pocketnode/server/ui/OverviewViewModel.kt`, `app/src/main/java/com/pocketnode/server/ui/OverviewScreen.kt`, Strings
- Test: `app/src/test/java/com/pocketnode/server/service/ServerControllerTest.kt`, `app/src/test/java/com/pocketnode/server/ui/OverviewViewModelTest.kt`

**Interfaces:**
- Consumes: Task 1.
- Produces:
  ```kotlin
  // ThermalMonitor
  val battery: StateFlow<Double?>         // aus ACTION_BATTERY_CHANGED (registrierter Empfänger), plausibleBatteryC
  val heat: StateFlow<HeatReading>        // Stufe + Akku zusammengeführt
  // ServerController: Parameter thermal: StateFlow<ThermalLevel> → heat: StateFlow<HeatReading>
  val heatAction: StateFlow<ThermalAction>  // aktueller Zustand des HeatGuard, für die Übersicht
  ```
- [ ] **Step 1: Write the failing tests** (ServerControllerTest mit `MutableStateFlow<HeatReading>`):
  - `severe level no longer rejects` (SEVERE, null → 200).
  - `hot battery rejects with too_hot` (NONE, 46.0 → 503 `too_hot`, `Retry-After: 30`).
  - `battery must cool to 42 before requests are admitted again` (46 → 503; 43 → 503; 42 → 200).
  - `battery at 50 aborts a running answer` (laufende Antwort mit `tokenDelayMs`, dann 50.0 → Antwort endet mit `too_hot`; danach Akku 30 → nächste Anfrage 200).
  - `heat transitions are logged once` (ablehnen → 1 WARN-Zeile mit Stufe und °C; wieder annehmen → 1 INFO-Zeile; gleicher Zustand erneut → keine weitere Zeile).
  - `optimizer still waits below moderate` (bestehendes Verhalten über `heat.value.level`).
  - `OverviewViewModelTest`: `thermal warning follows the heat guard` (Warnung bei REJECT_NEW/ABORT_RUNNING, nicht bei SEVERE allein).
- [ ] **Step 2: Run** — Expected: Compile-Fehler.
- [ ] **Step 3: Implement.** Empfänger für `ACTION_BATTERY_CHANGED` einmal in `ThermalMonitor` registrieren (lebt mit der App). Im Controller ersetzt ein `HeatGuard` die bisherige `thermalAction`-Prüfung im Gate und im Abbruch-Job; der Job beobachtet `heat` statt `thermal`. Text der Übersicht bei Hitze: „Gerät zu heiß (Stufe x, Akku y °C) …“ (de/en).
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: grün.
- [ ] **Step 5: Commit** `feat: Server bewertet Thermik-Stufe und Akkutemperatur zusammen`

### Task 3: Server-Modus

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/ui/ServerModeActivity.kt`, `app/src/main/java/com/pocketnode/server/ui/ServerModeState.kt`
- Modify: `app/src/main/AndroidManifest.xml`, `OverviewScreen.kt`, `OverviewViewModel.kt`, `settings/Settings.kt`, `settings/SettingsStore.kt`, `ui/SettingsScreen.kt`, `ui/SettingsViewModel.kt`, `ui/MainActivity.kt`, Strings
- Test: `app/src/test/java/com/pocketnode/server/ui/ServerModeStateTest.kt`, `app/src/test/java/com/pocketnode/server/settings/SettingsStoreTest.kt`, `app/src/test/java/com/pocketnode/server/ManifestTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  // Settings
  val serverModeOnStart: Boolean = false
  // ServerModeState.kt (rein, testbar)
  data class ServerModeLines(val address: String?, val model: String?, val accelerator: String?, val queue: Int, val thermal: ThermalLevel, val batteryC: Double?, val lastTokensPerSecond: Double?, val running: Boolean)
  fun serverModeLines(status: ServerStatus, address: String?, heat: HeatReading): ServerModeLines
  /** Zufällige Lage des Textblocks, ganz im Bildschirm: (x, y) in px. */
  fun nextPosition(screenW: Int, screenH: Int, blockW: Int, blockH: Int, random: Random): Pair<Int, Int>
  class ExitGesture(nowMs: () -> Long) { fun tap(): Boolean }   // true beim zweiten Tippen innerhalb von 5 000 ms; erster Tap zeigt den Hinweis
  ```
- [ ] **Step 1: Write the failing tests**
  - `ServerModeStateTest`: `lines show address model queue and heat` (Running mit Modell auf GPU, 2 wartend, 12.3 tok/s, MODERATE, 38.5 °C); `stopped server is shown as stopped` (`running == false`, Adresse null); `position always keeps the block on screen` (1000 Zufallsläufe, Block 400×200 auf 1080×2400 → 0 ≤ x ≤ 680, 0 ≤ y ≤ 2200; Block größer als Bildschirm → (0, 0)); `second tap within five seconds exits` (Tap → false, +4 999 ms Tap → true; Tap, +5 001 ms Tap → false).
  - `SettingsStoreTest`: `server mode on start defaults to off and is saved`.
  - `ManifestTest`: `server mode activity is not exported`.
- [ ] **Step 2: Run** — Expected: Compile-Fehler.
- [ ] **Step 3: Implement.** Eigene Activity (`exported="false"`, Vollbild, `FLAG_KEEP_SCREEN_ON`, `screenBrightness = 0.01f`, Systemleisten über `WindowInsetsControllerCompat` aus, schwarzer Hintergrund, graue Schrift ~12 sp). Inhalt aus `ServerController.status`, Adresse aus `DeviceInfo` (IO), Hitze aus `ThermalMonitor.heat`. Alle 60 s neue Position. Tippen → Hinweis 5 s „Zum Beenden doppelt tippen“; zweites Tippen oder Zurück → `finish()`. Übersicht: Knopf „Server-Modus“ nur bei laufendem Server. Einstellung „Server-Modus beim Start“: `MainActivity` öffnet den Server-Modus, wenn der Server läuft (oder nach dem Start in den Laufen-Zustand wechselt) und die Einstellung an ist, nur während die `MainActivity` selbst sichtbar ist (nie aus dem Hintergrund oder vom `BootReceiver`).
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: grün.
- [ ] **Step 5: Commit** `feat: Server-Modus mit dunklem Dauerbildschirm`

### Task 4: Hinweis zur Ladegrenze

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/hardware/ChargeState.kt`
- Modify: `app/src/main/java/com/pocketnode/server/hardware/ThermalMonitor.kt` (Ladezustand aus demselben Akku-Empfänger), `OverviewViewModel.kt`, `OverviewScreen.kt`, `PocketNodeApp.kt`, Strings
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
  - `OverviewViewModelTest`: `charge hint reaches the overview state` und `dismiss is remembered` (injiziertes Speichern/Lesen).
- [ ] **Step 2: Run** — Expected: Compile-Fehler.
- [ ] **Step 3: Implement.** Ladezustand aus `ACTION_BATTERY_CHANGED` (`EXTRA_STATUS` CHARGING/FULL, `EXTRA_LEVEL`/`EXTRA_SCALE`). `limited`: nur setzen, wenn ohne Sonderrecht lesbar (z. B. `BatteryManager.BATTERY_PROPERTY_CHARGING_POLICY` ab API 34; bei `SecurityException` oder unbekanntem Wert `null`). Karte in der Übersicht mit Text (de/en: „Für den Dauerbetrieb die Ladung begrenzen: Einstellungen → Akku → Ladeoptimierung → auf 80 % begrenzen.“), Knopf „Akku-Einstellungen“ (`Intent.ACTION_POWER_USAGE_SUMMARY`, Fallback `Settings.ACTION_SETTINGS`, `ActivityNotFoundException` abfangen) und „Ausblenden“ (SharedPreferences).
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: grün.
- [ ] **Step 5: Commit** `feat: Hinweis zur Ladegrenze im Dauerbetrieb`

### Task 5: Doku und Gerätetest

**Files:**
- Modify: `README.md` (Status Stufe 5, Abschnitt „Continuous operation“: neue Hitzegrenzen, Server-Modus, Ladegrenze, CPU-Varianten), `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (Abschnitt 8 Thermik: Verweis auf die neuen Grenzen)
- Create: `docs/geraetetest-stufe-5.md` (deutsch, Format wie Stufe 4)

- [ ] **Step 1:** README und Haupt-Design anpassen. Checkliste mit: Server-Modus starten/beenden (Doppeltippen, Zurück), Helligkeit und Wandern der Anzeige, Antwortzeit mit Server-Modus gegen Bildschirm aus (Ping und `curl`-Zeit), Dauerlast 30 min mit `scripts/dauerlast.sh` im Server-Modus (höchste Stufe, höchste Akkutemperatur, Token/s Anfang/Ende, ob und wann 503 `too_hot` kam), Optimierung neu starten → CPU 4 und 8 Threads erscheinen, Ladehinweis bei ≥ 90 % am Ladegerät, „Server-Modus beim Start“ mit Neustart der App.
- [ ] **Step 2: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: grün.
- [ ] **Step 3: Commit** `docs: Stufe 5 – Server-Betrieb, Gerätetest`
