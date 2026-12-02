# Test Chat in the Diagnosis Tab – Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A "Test model" card in the diagnosis tab sends a question through the app's own API on `127.0.0.1` and shows the answer live together with measurements.

**Architecture:** A `TestChatClient` in `:app` talks to the running server via `HttpURLConnection` and SSE and returns a `Flow<TestChatEvent>`. A `DiagnosisViewModel` holds the state (answer text, measurements, error, running/not running) and writes one log line per test. `:core` stays unchanged.

**Tech Stack:** Kotlin, Coroutines/Flow, kotlinx.serialization (existing), Compose, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-11-30-pocketnode-testchat-design.md` (based on `docs/superpowers/specs/2026-11-27-pocketnode-design.md`)

## Global Constraints

- No new package in `gradle/libs.versions.toml`; HTTP via `java.net.HttpURLConnection`.
- `:core` is not changed.
- Request: `POST http://127.0.0.1:<port>/v1/chat/completions`, body `{"messages":[{"role":"user","content":<prompt>}],"stream":true,"stream_options":{"include_usage":true},"max_tokens":512}`, no `model` field.
- `Authorization: Bearer <apiKey>` only if `settings.authDisabled == false`.
- Network never on the main thread.
- Texts in German and English (`values/strings.xml`, `values-de/strings.xml`).
- Verification: `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` → `tests N failed 0`, `exit=0`, lint `0 errors`.

## Review Focus

1. Server not started (connection refused): error `server_not_running`, no crash, button back to "Send".
2. Error in the middle of the stream (`data: {"error":…}`): error code and message appear, text already received stays.
3. Stop during the answer: the connection is closed, the server frees the engine (nothing runs anymore), state back to ready.
4. Empty input field or one containing only whitespace: no request.
5. Tab switch during the answer: the answer keeps running in the ViewModel.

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
      fun ask(prompt: String): Flow<TestChatEvent>   // flowOn(Dispatchers.IO), ends after Finished or Failed
  }
  fun tokensPerSecond(tokens: Int?, firstTokenNs: Long?, endNs: Long): Double?   // null on missing values or duration 0
  ```

- [ ] **Step 1: Write the failing tests** in `TestChatClientTest`, set up like `ServerControllerTest` (real `ServerController` with `FakeBackend`, `host = "127.0.0.1"`, free port in the settings):
  - `streams the answer and reports metrics`: text events together give `"Hello from PocketNode."`; last event `Finished` with `httpStatus == 200`, `model == "m1"`, `completionTokens == 4`, `firstTokenMs != null`.
  - `wrong api key yields invalid_api_key`: settings lambda returns `apiKey = "falsch"` → single event `Failed(code = "invalid_api_key", httpStatus = 401)`.
  - `auth disabled sends no key`: `authDisabled = true`, lambda returns `apiKey = "falsch"` → `Finished` with 200.
  - `stopped server yields server_not_running`: port without a server → `Failed(code = "server_not_running", httpStatus = null)`.
  - `error inside the stream keeps the text`: `FakeBackend(failAfterTokens = 2)` → first two `Text`, then `Failed` with a code ≠ `server_not_running`.
  - `cancelling stops the generation on the server`: `FakeBackend(tokens = List(50) { "x" }, tokenDelayMs = 100)`, cancel the collector after the first `Text`; within 3 s `engine.running == false`.
  - `tokens per second counts from the first token`: `tokensPerSecond(20, 1_000_000_000, 3_000_000_000) == 10.0`; `tokensPerSecond(null, …)`, `tokensPerSecond(5, null, …)` and duration 0 → `null`.

- [ ] **Step 2: Run** `.superpowers/runall.sh` — Expected: compile error (`TestChatClient` missing).

- [ ] **Step 3: Implement `TestChatClient`.** Connection errors (`ConnectException`) → `server_not_running`. Status ≠ 200 → read the JSON body `{"error":{"code","message"}}`. On 200 read lines: `data: [DONE]` ends; `data: {"error":…}` → `Failed`; otherwise chunk with `choices[0].delta.content` → `Text`, with `usage.completion_tokens` → remember the tokens; `model` from the first chunk. Remember the time of the first non-empty `Text`. `awaitClose`/`finally` closes the connection (`disconnect()`) so that cancellation reaches the server. Read JSON with `Json { ignoreUnknownKeys = true }` as `JsonObject`; no new DTOs from `:core` needed.

- [ ] **Step 4: Run** `.superpowers/runall.sh` — Expected: `tests N failed 0`.

- [ ] **Step 5: Commit** `feat: TestChatClient talks to the own API with streaming`

### Task 2: DiagnosisViewModel and "Test model" card

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/ui/DiagnosisViewModel.kt`
- Modify: `app/src/main/java/com/pocketnode/server/ui/DiagnosisScreen.kt`, `app/src/main/java/com/pocketnode/server/ui/MainActivity.kt` (factory, tab), `app/src/main/res/values/strings.xml`, `app/src/main/res/values-de/strings.xml`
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

- [ ] **Step 1: Write the failing tests** (main dispatcher as in `ModelsViewModelTest`, `ask` as a fake flow):
  - `answer text accumulates and metrics appear`: fake sends `Text("a")`, `Text("b")`, `Finished(m)` → `answer == "ab"`, `metrics == m`, `running == false`.
  - `failure keeps text and shows the error`: `Text("a")`, `Failed("too_hot", "hot", 503)` → `answer == "a"`, `error.code == "too_hot"`, `running == false`.
  - `blank prompt sends nothing`: prompt `"   "` → `send()` does not call `ask`.
  - `new question clears the previous answer`: a second `send()` resets `answer`, `metrics`, `error`.
  - `stop cancels the running answer`: fake flow hangs after `Text("a")` (`awaitCancellation`) → after `stop()` `running == false`, `answer == "a"`, and the fake flow was cancelled.
  - `each test writes one log line`: after `Finished` one INFO line with tokens and tokens/s; after `Failed` one WARN line with the code.

- [ ] **Step 2: Run** `.superpowers/runall.sh` — Expected: compile error (`DiagnosisViewModel` missing).

- [ ] **Step 3: Implement** `DiagnosisViewModel`; `DiagnosisScreen(viewModel, modifier)` gets the "Test model" card above the log: text field (multi-line), button "Send" or, while `running`, "Stop", answer text in `SelectionContainer`, below it the measurements (HTTP, model, first token in ms, total time in s, tokens, tokens/s) or the error in the error color. The factory in `MainActivity` creates `DiagnosisViewModel(TestChatClient({ app.settingsStore.current() })::ask, app.eventLog)`. New strings `diag_test_*`.

- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: `tests N failed 0`, `exit=0`, lint `0 errors`.

- [ ] **Step 5: Commit** `feat: test chat in the diagnosis tab`; add one sentence about the test chat to the README section "Continuous operation" and a step "Diagnosis → Test model" to `docs/geraetetest-stufe-3.md` (expected: the answer streams in, tokens/s ≈ value from step 6).
