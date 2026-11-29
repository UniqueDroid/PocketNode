# PocketNode Stufe 3 (Robustheit) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** PocketNode läuft im Dauerbetrieb stabil: kein Absturz durch zu große Modelle, kein Überhitzen, Start nach dem Booten, Modelle per Download, und die Befunde aus dem Gerätetest von Stufe 2 sind behoben.

**Architecture:** Die Regeln (Thermik-Stufen, RAM-Prüfung, Leerlauf, Sampling, Dateinamen) liegen als reine Funktionen und Klassen in `:core` und sind dort getestet. `:app` liest nur die Android-Quellen aus (PowerManager, ActivityManager, DownloadManager, Boot-Broadcast) und reicht sie an diese Regeln weiter.

**Tech Stack:** wie Stufe 2. Neu: Android `DownloadManager` (Systemdienst, keine neue Abhängigkeit).

**Spec:** `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (Abschnitte 7, 8, 10, 11, 13)

**Herkunft der Punkte:** Spec Stufe 3, dazu Befunde aus dem Gerätetest (`docs/geraetetest-stufe-2.md`) und die zurückgestellten Punkte aus dem Review von Stufe 2.

## Global Constraints

- Alle Constraints aus den Plänen zu Stufe 1 und 2 gelten weiter.
- Neue Fehlercodes im OpenAI-Format: `insufficient_memory` (503), `too_hot` (503 mit `Retry-After`).
- Fehlermeldungen an Clients enthalten keine Dateipfade.
- Autostart und Leerlauf-Entladen sind standardmäßig **aus** (Spec 7 und 8).
- Kein Android-Zugriff in `:core`.
- Nichts, was Android-Klassen braucht, ohne JVM-Test der dahinterliegenden Regel.

## Review Focus

1. **Modell größer als der freie Speicher:** → 503 `insufficient_memory` mit benötigten und freien MB, Modell wird nicht geladen, das vorher geladene bleibt, Server läuft weiter. (Test in Task 3)
2. **Thermik pendelt um SEVERE:** Sinkt die Stufe wieder, werden Anfragen sofort wieder angenommen; kein Zustand bleibt hängen. (Tests in Task 2 und Task 4)
3. **Download bricht ab, URL ist kein `.litertlm`, Speicher reicht nicht:** Keine halbe Datei im Katalog, verständliche Meldung, nichts wird überschrieben. (Tests in Task 7)
4. **Booten mit `serverWanted = false` oder ohne Modell:** Ohne Wunsch kein Start; mit Autostart, aber ohne Modell startet der Server ohne Modell. (Test in Task 6)
5. **Leerlauf-Timer läuft ab, während eine Anfrage wartet oder läuft:** Kein Entladen, solange `running` oder `waiting > 0`. (Test in Task 6)

---

## File Structure

```text
core/src/main/kotlin/com/pocketnode/server/
  engine/litert/LiteRtMapping.kt   Sampling immer mit zufälligem Seed
  engine/EngineManager.kt          abortRunning, Speicherprüfung vor dem Laden
  engine/EngineException.kt        + InsufficientMemory, + TooHot
  engine/IdleUnloader.kt           Leerlauf-Entladen
  hardware/ThermalPolicy.kt        Thermik-Stufen → Zulassen/Ablehnen/Abbrechen
  hardware/MemoryGuard.kt          benötigter Speicher je Modell
  models/ModelFileNames.kt         Dateinamen aus URL/Anzeigename, Bereinigung
  api/Errors.kt                    neue Fehlercodes
app/src/main/java/com/pocketnode/server/
  hardware/ThermalMonitor.kt       PowerManager → StateFlow<ThermalLevel>, Akkutemperatur
  hardware/BatteryExemption.kt     Akku-Ausnahme prüfen und anfragen
  models/ModelDownloader.kt        DownloadManager
  models/ModelImporter.kt          gemeinsame Namensbereinigung, .part aufräumen
  service/BootReceiver.kt          Autostart
  service/ServerController.kt      Thermik, Speicher, Leerlauf verdrahten
  service/PocketNodeService.kt     Low-Latency-Lock, Geräteinfo nicht auf dem Main-Thread
  ui/…                             Hinweise, Download, Diagnose-Tab
app/debug.keystore                 fester Debug-Schlüssel für CI-Builds
```

---

### Task 1: Sampling ohne Client-Werte

**Befund:** Ohne `temperature`/`top_p`/`top_k` nutzt LiteRT-LM seine Vorgaben mit festem Seed; dieselbe Frage gibt immer dieselbe Antwort.

**Files:**
- Modify: `core/…/engine/litert/LiteRtMapping.kt`
- Test: `core/…/engine/litert/LiteRtMappingTest.kt`

**Interfaces:**
- Produces: `ConversationPlan.sampler` ist nie mehr `null`. Fehlende Werte: `topK = 40`, `topP = 0.95`, `temperature = 1.0` (OpenAI-Vorgabe für `temperature`), `seed` neu je Anfrage.

- [ ] **Step 1: Tests anpassen und ergänzen**

```kotlin
@Test fun `no sampling values still samples with a fresh seed`()   // sampler == SamplerValues(40, 0.95, 1.0, 7) mit nextSeed = { 7 }
@Test fun `requests without sampling values get different seeds`() // 10 Pläne, mehr als ein Seed
```

Der bisherige Test `no sampling values means model defaults` entfällt.

- [ ] **Step 2: Fehlschlag prüfen, umsetzen, alle Tests ausführen**

Run: `./gradlew :core:test`
Expected: erst FAIL, dann PASS

- [ ] **Step 3: Gegenprobe mit echtem Modell**

Zwei gleiche Anfragen ohne Sampling-Werte an das Testmodell; die Antworten unterscheiden sich. Ergebnis im Ledger festhalten.

- [ ] **Step 4: Commit** `fix: zufälliger Seed auch ohne Sampling-Werte`

---

### Task 2: Thermik-Regeln und Abbruch laufender Generierungen

**Files:**
- Create: `core/…/hardware/ThermalPolicy.kt`
- Modify: `core/…/engine/EngineException.kt`, `core/…/engine/EngineManager.kt`, `core/…/api/Errors.kt`
- Test: `core/…/hardware/ThermalPolicyTest.kt`, `EngineManagerTest.kt`, `DtoTest.kt`

**Interfaces:**
- Produces:

```kotlin
/** Entspricht PowerManager.THERMAL_STATUS_* (0..6). */
enum class ThermalLevel { NONE, LIGHT, MODERATE, SEVERE, CRITICAL, EMERGENCY, SHUTDOWN;
    companion object { fun fromAndroid(status: Int): ThermalLevel } }   // unbekannte Werte → NONE, > 6 → SHUTDOWN

enum class ThermalAction { ADMIT, REJECT_NEW, ABORT_RUNNING }
fun thermalAction(level: ThermalLevel): ThermalAction
// bis MODERATE → ADMIT, SEVERE → REJECT_NEW, ab CRITICAL → ABORT_RUNNING

const val THERMAL_RETRY_AFTER_SECONDS = 30

class EngineException.TooHot(val retryAfterSeconds: Int) : EngineException("Das Gerät ist zu heiß")

// EngineManager
fun abortRunning(error: EngineException)   // die laufende Generierung endet mit diesem Fehler, Wartende bleiben
```

Zuordnung in `toApiError`: `TooHot` → 503, `server_error`, `too_hot`, `Retry-After`.

`abortRunning` setzt ein Flag, das die Sammelschleife in `generate` vor jedem weiteren Token prüft; ist es gesetzt, wirft sie den Fehler. Das Flag gilt nur für die zu diesem Zeitpunkt laufende Generierung.

- [ ] **Step 1: Tests schreiben**

```kotlin
// ThermalPolicyTest
@Test fun `levels up to moderate are admitted`()
@Test fun `severe rejects new requests`()
@Test fun `critical and above abort running work`()
@Test fun `android status values map to levels`()   // 0→NONE, 3→SEVERE, 6→SHUTDOWN, -1→NONE, 99→SHUTDOWN
// EngineManagerTest
@Test fun `abortRunning ends the running generation with the error`()   // tokenDelayMs=50, nach erstem Token abortRunning(TooHot(30))
@Test fun `abortRunning does not affect the next request`()
@Test fun `abortRunning without running generation is a no-op`()
// DtoTest
@Test fun `TooHot maps to 503 with retry`()
```

- [ ] **Step 2: Fehlschlag prüfen, umsetzen, Tests ausführen** — `./gradlew :core:test`

- [ ] **Step 3: Commit** `feat: Thermik-Regeln und Abbruch laufender Generierungen`

---

### Task 3: Speicherprüfung vor dem Laden

**Files:**
- Create: `core/…/hardware/MemoryGuard.kt`
- Modify: `EngineException.kt`, `EngineManager.kt`, `Errors.kt`
- Test: `core/…/hardware/MemoryGuardTest.kt`, `EngineManagerTest.kt`, `ModuleTest.kt`

**Interfaces:**
- Produces:

```kotlin
const val MEMORY_HEADROOM_BYTES = 512L * 1024 * 1024
/** Dateigröße × 1,2 plus 512 MiB für Kontext und Laufzeit. */
fun requiredMemoryBytes(model: ModelFile): Long

class EngineException.InsufficientMemory(val modelId: String, val requiredMb: Long, val availableMb: Long) :
    EngineException("Zu wenig freier Speicher für '$modelId': $requiredMb MB nötig, $availableMb MB frei")

// EngineManager: neuer Parameter
availableMemoryBytes: () -> Long? = { null }   // null = keine Prüfung
```

Prüfung in `loadLocked` vor dem Entladen des alten Modells. Der freie Speicher zählt den Speicher des gerade geladenen Modells mit (`verfügbar + requiredMemoryBytes(geladenes)`), weil es vor dem Laden entladen wird. Schlägt die Prüfung fehl, bleibt das alte Modell geladen.

Zuordnung: `InsufficientMemory` → 503, `server_error`, `insufficient_memory`, Meldung mit den Zahlen.

- [ ] **Step 1: Tests schreiben**

```kotlin
@Test fun `required memory adds twenty percent and headroom`()          // 1000 MiB → 1200 MiB + 512 MiB
@Test fun `too large model is rejected and the old model stays loaded`() // Review Focus 1
@Test fun `memory of the loaded model counts as available for a switch`()
@Test fun `no memory source means no check`()
@Test fun `insufficient memory returns 503 with numbers and no path`()   // ModuleTest
```

- [ ] **Step 2: Fehlschlag prüfen, umsetzen, Tests ausführen** — `./gradlew :core:test`

- [ ] **Step 3: Commit** `feat: Speicherprüfung vor dem Laden eines Modells`

---

### Task 4: Thermik, Speicher und Akku in der App

**Files:**
- Create: `app/…/hardware/ThermalMonitor.kt`, `app/…/hardware/BatteryExemption.kt`
- Modify: `ServerController.kt`, `PocketNodeApp.kt`, `PocketNodeService.kt`, `OverviewViewModel.kt`, `OverviewScreen.kt`, `MainActivity.kt`, Strings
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
    fun requestIntent(context: Context): Intent  // ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, package-Uri
}
// ServerController: neue Parameter
thermal: StateFlow<ThermalLevel> = MutableStateFlow(ThermalLevel.NONE),
availableMemoryBytes: () -> Long? = { null },
// OverviewUiState: neu
val thermalLevel: ThermalLevel, val batteryTempC: Double?, val batteryOptimized: Boolean
```

Verdrahtung im Controller: `AdmissionGate` liefert `TooHot(30)` bei `REJECT_NEW` und höher; ein Job beobachtet `thermal` und ruft bei `ABORT_RUNNING` `engine.abortRunning(TooHot(30))`. `ApiDeps.thermal` liefert den Namen der Stufe klein geschrieben.

Übersicht: Zeile „Thermik: normal · Akku 31 °C“ (aus Spec 11), bei SEVERE und höher in Fehlerfarbe. Ist die Akku-Optimierung aktiv, eine Karte mit Knopf, der `requestIntent` startet. Beim ersten Server-Start fragt die App die Ausnahme einmal an.

- [ ] **Step 1: Tests schreiben**

```kotlin
// ServerControllerTest (thermal als MutableStateFlow)
@Test fun `severe thermal level rejects requests with 503 too_hot`()
@Test fun `requests are admitted again when the level drops`()        // Review Focus 2
@Test fun `critical level aborts a running generation`()              // FakeBackend(tokenDelayMs=100)
@Test fun `health reports the thermal level`()
@Test fun `memory source is passed to the engine`()                   // availableMemoryBytes = 1 → 503 insufficient_memory
// OverviewViewModelTest
@Test fun `battery optimisation shows a notice`()
@Test fun `severe thermal level is flagged`()
```

- [ ] **Step 2: Fehlschlag prüfen, umsetzen, Tests und Build** — `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug`

- [ ] **Step 3: Commit** `feat: Thermik, Speicherprüfung und Akku-Ausnahme in der App`

---

### Task 5: WLAN-Sperre und Main-Thread

**Befunde:** `WIFI_MODE_FULL_HIGH_PERF` ist seit Android 14 veraltet; der Dienst liest bei jeder Zustandsänderung Geräteinfo auf dem Main-Thread (Review Stufe 2).

**Files:**
- Modify: `PocketNodeService.kt`, `ModelsViewModel.kt`, `ModelsScreen.kt`

Festlegungen:
- WLAN-Sperre: `WIFI_MODE_FULL_LOW_LATENCY`. Android hält sie nur bei eingeschaltetem Bildschirm und App im Vordergrund aktiv; das steht als Kommentar im Code.
- Benachrichtigung: Adresse wird in `Dispatchers.IO` gelesen und nur bei Änderung neu gesetzt (`distinctUntilChanged` auf den Text).
- `ModelsViewModel.refresh` listet den Ordner in `Dispatchers.IO`; die Namensabfrage im Dateidialog läuft in `Dispatchers.IO`.

- [ ] **Step 1: Umsetzen, Tests und Build** — `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`, Expected: PASS, keine Lint-Fehler

- [ ] **Step 2: Commit** `fix: Low-Latency-WLAN-Sperre, keine Datei- und Netzabfragen auf dem Main-Thread`

---

### Task 6: Autostart und Leerlauf-Entladen

**Files:**
- Create: `core/…/engine/IdleUnloader.kt`, `app/…/service/BootReceiver.kt`
- Modify: `Settings.kt`, `SettingsStore.kt`, `ServerController.kt`, `SettingsViewModel.kt`, `SettingsScreen.kt`, `AndroidManifest.xml`, Strings
- Test: `core/…/engine/IdleUnloaderTest.kt`, `SettingsStoreTest.kt`, `app/…/service/BootDecisionTest.kt`

**Interfaces:**
- Produces:

```kotlin
// core
class IdleUnloader(private val engine: EngineManager, private val timeoutMs: Long, private val scope: CoroutineScope) {
    fun start(): Job   // entlädt, wenn timeoutMs lang weder running noch waiting > 0 und ein Modell geladen ist
}
// Settings: neu
val autostart: Boolean = false, val idleUnloadMinutes: Int = 0   // 0 = aus; erlaubt 0..240
// app
fun shouldStartOnBoot(settings: Settings): Boolean = settings.autostart && settings.serverWanted
```

`BootReceiver` reagiert auf `BOOT_COMPLETED` (nicht `LOCKED_BOOT_COMPLETED`, weil der DataStore erst nach dem Entsperren lesbar ist), liest die Einstellungen mit `goAsync()` und startet bei `shouldStartOnBoot` den Dienst. Ein danach angefordertes Modell lädt der Controller wie bisher aus `selectedModel`. Der Controller startet einen `IdleUnloader`, wenn `idleUnloadMinutes > 0`; das Modell lädt die nächste Anfrage wie bisher automatisch.

- [ ] **Step 1: Tests schreiben**

```kotlin
// IdleUnloaderTest (runTest, virtuelle Zeit, FakeBackend)
@Test fun `unloads after the timeout without activity`()
@Test fun `activity resets the timer`()
@Test fun `does not unload while a request is waiting or running`()   // Review Focus 5
@Test fun `nothing happens without a loaded model`()
// SettingsStoreTest
@Test fun `autostart and idle unload default to off`()
@Test fun `idle unload minutes outside 0 to 240 are rejected`()
// BootDecisionTest
@Test fun `boot starts only with autostart and server wanted`()       // Review Focus 4: vier Kombinationen
```

- [ ] **Step 2: Fehlschlag prüfen, umsetzen, Tests und Build** — `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug`

- [ ] **Step 3: Commit** `feat: Autostart nach dem Booten und Leerlauf-Entladen`

---

### Task 7: Modell-Download und Aufräumen

**Files:**
- Create: `core/…/models/ModelFileNames.kt`, `app/…/models/ModelDownloader.kt`
- Modify: `ModelImporter.kt`, `ModelsViewModel.kt`, `ModelsScreen.kt`, `PocketNodeApp.kt`, Strings
- Test: `core/…/models/ModelFileNamesTest.kt`, `ModelImporterTest.kt`, `ModelsViewModelTest.kt`

**Interfaces:**
- Produces:

```kotlin
// core
/** Nur der letzte Pfadbestandteil; ".." und Zeichen außerhalb [A-Za-z0-9._-] werden zu "_". */
fun sanitizeModelFileName(name: String): String
/** Dateiname aus einer https-URL (ohne Query), oder null, wenn keine https-URL oder kein ".litertlm". */
fun modelFileNameFromUrl(url: String): String?
/** true, wenn nach dem Download noch 1 GiB frei bleibt. Unbekannte Größe (−1) zählt als passend. */
fun hasSpaceFor(downloadBytes: Long, freeBytes: Long): Boolean

// app
class ModelDownloader(context: Context, modelsDir: File) {
    sealed interface Result { data class Started(val id: String) : Result; data class NameTaken(val id: String) : Result
                              data class Rejected(val reason: String) : Result }
    fun start(url: String, hfToken: String?): Result
    val progress: StateFlow<Map<String, DownloadProgress>>   // id → Bytes, Gesamt, Status
}
// ModelImporter: beim Erzeugen werden alte "*.litertlm.part"-Dateien gelöscht
```

Download über `DownloadManager` nach `<modelsDir>/<id>.litertlm.part` (`setDestinationUri`), Header `Authorization: Bearer <hfToken>`, wenn gesetzt; Benachrichtigung des Systems sichtbar. Fertig → Umbenennen in `<id>.litertlm`; existiert der Name inzwischen → Teildatei löschen, Meldung `NameTaken`. Fehlgeschlagen → Teildatei löschen. Der Fortschritt wird abgefragt, solange der Modell-Bildschirm sichtbar ist; der Abschluss wird über `ACTION_DOWNLOAD_COMPLETE` erkannt. Den Hugging-Face-Token speichert die App nicht.

- [ ] **Step 1: Tests schreiben**

```kotlin
// ModelFileNamesTest
@Test fun `sanitizes traversal and odd characters`()          // "../../böse name.litertlm" → "b_se_name.litertlm", "a..b.litertlm" → "a_b.litertlm"
@Test fun `file name from a hugging face resolve url`()       // …/resolve/main/gemma-4-E2B-it.litertlm?download=true → "gemma-4-E2B-it.litertlm"
@Test fun `non https or non litertlm urls are rejected`()     // http://…, …/model.task, "kein link" → null   (Review Focus 3)
@Test fun `space check keeps one gigabyte free`()
// ModelImporterTest
@Test fun `leftover part files are removed on creation`()
@Test fun `names with double dots become loadable`()          // Import "a..b.litertlm" → Katalog-ID "a_b"
// ModelsViewModelTest
@Test fun `rejected download url becomes a message`()
```

- [ ] **Step 2: Fehlschlag prüfen, umsetzen, Tests und Build** — `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug`

- [ ] **Step 3: Commit** `feat: Modell-Download über den DownloadManager, Aufräumen halber Dateien`

---

### Task 8: Diagnose-Tab mit Protokoll

**Files:**
- Create: `app/…/ui/DiagnosisScreen.kt`, `app/…/ui/LogFormat.kt`
- Modify: `MainActivity.kt` (vierter Tab), Strings
- Test: `app/…/ui/LogFormatTest.kt`

**Interfaces:**
- Consumes: `EventLog.entries`, `DeviceInfo.snapshot()`, `ThermalMonitor`
- Produces: `fun formatLog(entries: List<LogEntry>, zone: ZoneId): String` — eine Zeile je Eintrag, `HH:mm:ss LEVEL Nachricht`, Detail in Klammern.

Inhalt: Geräteprofil (SoC, Kerne, empfohlene Threads, RAM, Adressen, Berechtigung lokales Netz, Akku-Ausnahme, Thermik), darunter die letzten 200 Protokolleinträge, Knopf „Kopieren“. Platz für den NPU-Test aus Stufe 4 bleibt frei.

- [ ] **Step 1: Test schreiben, Fehlschlag prüfen, umsetzen**

```kotlin
@Test fun `log lines contain time level message and detail`()
@Test fun `empty log yields an empty string`()
```

- [ ] **Step 2: Tests, Lint, Build** — `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`

- [ ] **Step 3: Commit** `feat: Diagnose-Tab mit Geräteprofil und Protokoll`

---

### Task 9: Fester Debug-Schlüssel und Dokumentation

**Befund:** Jeder CI-Build hatte einen neuen Debug-Schlüssel; Updates erzwangen Deinstallation samt Modellen.

**Files:**
- Create: `app/debug.keystore`
- Modify: `app/build.gradle.kts` (`signingConfigs.debug` zeigt auf `debug.keystore`, Standard-Passwörter `android`), `README.md`, `docs/geraetetest-stufe-2.md`, Spec

- [ ] **Step 1: Schlüssel erzeugen und einbinden**

```bash
keytool -genkeypair -keystore app/debug.keystore -storepass android -keypass android \
  -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=PocketNode Debug"
```

- [ ] **Step 2: Prüfen, dass zwei Builds dieselbe Signatur haben**

Run: `./gradlew :app:assembleDebug` zweimal mit `clean` dazwischen, dann `apksigner verify --print-certs` auf beide
Expected: gleicher SHA-256-Fingerabdruck

- [ ] **Step 3: Doku**

README: Abschnitte zu Thermik, Speicherprüfung, Autostart, Download, Diagnose; Hinweis, dass das Debug-APK mit einem öffentlichen Schlüssel signiert ist und nur für die eigene Nutzung gedacht ist; Hinweis zum WLAN-Stromsparen bei ausgeschaltetem Bildschirm. Checkliste: neue Schritte für Thermik (heiß laufen lassen), Download, Autostart nach Neustart, Update ohne Deinstallation.

- [ ] **Step 4: Gesamtlauf und Commit**

Run: `./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`
Expected: PASS, `BUILD SUCCESSFUL`

`chore: fester Debug-Schlüssel, Doku zu Stufe 3`

---

## Abschluss der Stufe

- [ ] Alle Tests grün, CI grün, APK als Artefakt
- [ ] Ein Update aus der CI lässt sich über die vorige Version installieren (erst ab dem übernächsten Build prüfbar, weil der aktuelle installierte Build noch den alten Schlüssel hat)
- [ ] **Gerätetest durch Jan:** Thermik unter Dauerlast, Download eines echten Modells, Autostart nach Neustart, Verhalten bei ausgeschaltetem Bildschirm
