# Test-Chat im Diagnose-Tab – Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Eine Karte „Modell testen“ im Diagnose-Tab schickt eine Frage über die eigene API auf `127.0.0.1` und zeigt die Antwort live samt Messwerten.

**Architecture:** Ein `TestChatClient` in `:app` spricht per `HttpURLConnection` und SSE mit dem laufenden Server und liefert einen `Flow<TestChatEvent>`. Ein `DiagnosisViewModel` hält den Zustand (Antworttext, Messwerte, Fehler, läuft/läuft nicht) und schreibt eine Protokollzeile je Test. `:core` bleibt unverändert.

**Tech Stack:** Kotlin, Coroutines/Flow, kotlinx.serialization (vorhanden), Compose, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-11-30-pocketnode-testchat-design.md` (Grundlage: `docs/superpowers/specs/2026-11-27-pocketnode-design.md`)

## Global Constraints

- Kein neues Paket in `gradle/libs.versions.toml`; HTTP über `java.net.HttpURLConnection`.
- `:core` wird nicht geändert.
- Anfrage: `POST http://127.0.0.1:<port>/v1/chat/completions`, Body `{"messages":[{"role":"user","content":<Prompt>}],"stream":true,"stream_options":{"include_usage":true},"max_tokens":512}`, kein `model`-Feld.
- `Authorization: Bearer <apiKey>` nur, wenn `settings.authDisabled == false`.
- Netzwerk nie auf dem Main-Thread.
- Texte deutsch und englisch (`values/strings.xml`, `values-de/strings.xml`).
- Verifikation: `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` → `tests N failed 0`, `exit=0`, Lint `0 errors`.

## Review Focus

1. Server nicht gestartet (Verbindung abgelehnt): Fehler `server_not_running`, kein Absturz, Knopf wieder „Senden“.
2. Fehler mitten im Stream (`data: {"error":…}`): Fehlercode und Meldung erscheinen, bereits empfangener Text bleibt stehen.
3. Stopp während der Antwort: Verbindung wird getrennt, der Server gibt die Engine frei (nichts läuft mehr), Zustand wieder bereit.
4. Leeres oder nur aus Leerzeichen bestehendes Eingabefeld: kein Request.
5. Tab-Wechsel während der Antwort: Antwort läuft im ViewModel weiter.

---

### Task 1: TestChatClient

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/diagnosis/TestChatClient.kt`
- Test: `app/src/test/java/com/pocketnode/server/diagnosis/TestChatClientTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  data class TestChatMetrics(
      val httpStatus: Int, val model: String?, val firstTokenMs: Long?, val totalMs: Long,
      val completionTokens: Int?, val tokensPerSecond: Double?,
  )
  sealed interface TestChatEvent {
      data class Text(val delta: String) : TestChatEvent
      data class Finished(val metrics: TestChatMetrics) : TestChatEvent
      data class Failed(val code: String, val message: String, val httpStatus: Int?) : TestChatEvent
  }
  class TestChatClient(settings: suspend () -> Settings, host: String = "127.0.0.1", nanoTime: () -> Long = System::nanoTime) {
      fun ask(prompt: String): Flow<TestChatEvent>   // flowOn(Dispatchers.IO), endet nach Finished oder Failed
  }
  fun tokensPerSecond(tokens: Int?, firstTokenNs: Long?, endNs: Long): Double?   // null bei fehlenden Werten oder Dauer 0
  ```

- [ ] **Step 1: Write the failing tests** in `TestChatClientTest`, Aufbau wie `ServerControllerTest` (echter `ServerController` mit `FakeBackend`, `host = "127.0.0.1"`, freier Port in den Settings):
  - `streams the answer and reports metrics`: Text-Ereignisse ergeben zusammen `"Hallo von PocketNode."`; letztes Ereignis `Finished` mit `httpStatus == 200`, `model == "m1"`, `completionTokens == 4`, `firstTokenMs != null`.
  - `wrong api key yields invalid_api_key`: Settings-Lambda liefert `apiKey = "falsch"` → einziges Ereignis `Failed(code = "invalid_api_key", httpStatus = 401)`.
  - `auth disabled sends no key`: `authDisabled = true`, Lambda liefert `apiKey = "falsch"` → `Finished` mit 200.
  - `stopped server yields server_not_running`: Port ohne Server → `Failed(code = "server_not_running", httpStatus = null)`.
  - `error inside the stream keeps the text`: `FakeBackend(failAfterTokens = 2)` → zuerst zwei `Text`, dann `Failed` mit einem Code ≠ `server_not_running`.
  - `cancelling stops the generation on the server`: `FakeBackend(tokens = List(50) { "x" }, tokenDelayMs = 100)`, nach dem ersten `Text` den Collector abbrechen; innerhalb von 3 s ist `engine.running == false`.
  - `tokens per second counts from the first token`: `tokensPerSecond(20, 1_000_000_000, 3_000_000_000) == 10.0`; `tokensPerSecond(null, …)`, `tokensPerSecond(5, null, …)` und Dauer 0 → `null`.

- [ ] **Step 2: Run** `.superpowers/runall.sh` — Expected: Compile-Fehler (`TestChatClient` fehlt).

- [ ] **Step 3: Implement `TestChatClient`.** Verbindungsfehler (`ConnectException`) → `server_not_running`. Status ≠ 200 → JSON-Body `{"error":{"code","message"}}` lesen. Bei 200 Zeilen lesen: `data: [DONE]` beendet; `data: {"error":…}` → `Failed`; sonst Chunk mit `choices[0].delta.content` → `Text`, mit `usage.completion_tokens` → Token merken; `model` aus dem ersten Chunk. Zeit des ersten nicht leeren `Text` merken. `awaitClose`/`finally` trennt die Verbindung (`disconnect()`), damit Abbruch den Server erreicht. JSON mit `Json { ignoreUnknownKeys = true }` als `JsonObject` lesen; keine neuen DTOs aus `:core` nötig.

- [ ] **Step 4: Run** `.superpowers/runall.sh` — Expected: `tests N failed 0`.

- [ ] **Step 5: Commit** `feat: TestChatClient spricht die eigene API mit Streaming`

### Task 2: DiagnosisViewModel und Karte „Modell testen“

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/ui/DiagnosisViewModel.kt`
- Modify: `app/src/main/java/com/pocketnode/server/ui/DiagnosisScreen.kt`, `app/src/main/java/com/pocketnode/server/ui/MainActivity.kt` (Factory, Tab), `app/src/main/res/values/strings.xml`, `app/src/main/res/values-de/strings.xml`
- Test: `app/src/test/java/com/pocketnode/server/ui/DiagnosisViewModelTest.kt`

**Interfaces:**
- Consumes: `TestChatClient.ask`, `TestChatEvent`, `TestChatMetrics` (Task 1); `ServerLog`
- Produces:
  ```kotlin
  data class TestChatUiState(
      val prompt: String = "", val answer: String = "", val running: Boolean = false,
      val metrics: TestChatMetrics? = null, val error: TestChatEvent.Failed? = null,
  )
  class DiagnosisViewModel(ask: (String) -> Flow<TestChatEvent>, log: ServerLog) : ViewModel() {
      val testChat: StateFlow<TestChatUiState>
      fun setPrompt(text: String); fun send(); fun stop()
  }
  ```

- [ ] **Step 1: Write the failing tests** (Main-Dispatcher wie in `ModelsViewModelTest`, `ask` als Fake-Flow):
  - `answer text accumulates and metrics appear`: Fake sendet `Text("a")`, `Text("b")`, `Finished(m)` → `answer == "ab"`, `metrics == m`, `running == false`.
  - `failure keeps text and shows the error`: `Text("a")`, `Failed("too_hot", "heiß", 503)` → `answer == "a"`, `error.code == "too_hot"`, `running == false`.
  - `blank prompt sends nothing`: Prompt `"   "` → `send()` ruft `ask` nicht auf.
  - `new question clears the previous answer`: zweites `send()` setzt `answer`, `metrics`, `error` zurück.
  - `stop cancels the running answer`: Fake-Flow hängt nach `Text("a")` (`awaitCancellation`) → nach `stop()` ist `running == false`, `answer == "a"`, und der Fake-Flow wurde abgebrochen.
  - `each test writes one log line`: nach `Finished` eine INFO-Zeile mit Token und Token/s; nach `Failed` eine WARN-Zeile mit dem Code.

- [ ] **Step 2: Run** `.superpowers/runall.sh` — Expected: Compile-Fehler (`DiagnosisViewModel` fehlt).

- [ ] **Step 3: Implement** `DiagnosisViewModel`; `DiagnosisScreen(viewModel, modifier)` bekommt die Karte „Modell testen“ über dem Protokoll: Textfeld (mehrzeilig), Knopf „Senden“ bzw. während `running` „Stopp“, Antworttext in `SelectionContainer`, darunter Messwerte (HTTP, Modell, erstes Token in ms, Gesamtzeit in s, Token, Token/s) oder der Fehler in Fehlerfarbe. Factory in `MainActivity` erzeugt `DiagnosisViewModel(TestChatClient({ app.settingsStore.current() })::ask, app.eventLog)`. Neue Strings `diag_test_*`.

- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: `tests N failed 0`, `exit=0`, Lint `0 errors`.

- [ ] **Step 5: Commit** `feat: Test-Chat im Diagnose-Tab`; README-Abschnitt „Continuous operation“ um einen Satz zum Test-Chat ergänzen und `docs/geraetetest-stufe-3.md` um einen Schritt „Diagnose → Modell testen“ (Erwartet: Antwort läuft mit, Token/s ≈ Wert aus Schritt 6).
