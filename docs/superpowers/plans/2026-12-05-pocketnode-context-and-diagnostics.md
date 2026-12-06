# Context size and error diagnostics Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Larger context for models that allow it, a working Qwen2.5-Coder, an error code plus root cause for every failed request, and a memory check that does not block models that fit.

**Architecture:** A new setting `context_tokens` flows from the app's DataStore (and the web admin) into `LiteRtLmBackend` as a lambda read at load time; `RealLiteRtRuntime.open` passes it as `EngineConfig.maxNumTokens` only for dynamic-context files and steps down on failure. A template failure on send becomes a typed exception that the backend answers by reopening the conversation with a built-in ChatML template. The chat handler records an error code in `RequestRecord` and writes exactly one log line per failed request.

**Tech Stack:** Kotlin, Ktor 3.6.2 (CIO), LiteRT-LM 0.20.0, Jetpack Compose + DataStore, plain ES modules for the web admin.

**Spec:** `docs/superpowers/specs/2026-12-05-pocketnode-context-and-diagnostics-design.md`

## Global Constraints

- Everything in the repo is English (code, comments, commits, docs, logs, tests); UI strings exist in de and en; the device-test checklist `docs/geraetetest-kontext.md` is German.
- Context sizes: exactly `4096, 8192, 16384, 32768, 65536, 131072`; default `16384` (changed by Jan on 2026-12-06); JSON field `context_tokens`; DataStore key `context_tokens`.
- UI label: de "Kontextgröße", en "Context size"; hint de "Gilt ab dem nächsten Laden eines Modells. Mehr Kontext braucht mehr Speicher. Modelle mit fester Größe behalten ihren Wert.", en "Takes effect the next time a model is loaded. More context needs more memory. Models with a fixed size keep theirs."
- Overview suffix when the size is fixed: de "fest im Modell", en "fixed by the model".
- `RequestRecord.errorCode` → JSON `error_code`, null unless `outcome == "error"`. Table text: `Fehler · <code>` / `error · <code>`.
- Template error marker: the engine message contains `Failed to apply template`.
- Log levels for failed chat requests: WARN when the HTTP status is 4xx, ERROR when 5xx. Exactly one line per failed request.
- JUnit 5 tests return Unit. Full check: `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 .superpowers/runall.sh :app:lintDebug :app:assembleDebug`; lint stays at 0 errors / 4 warnings.
- Commit trailer: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and `Claude-Session: https://claude.ai/code/session_01Sb3gazV7HrUUqob7HbY9rp`.

## Review Focus

- A stream that already sent tokens and then fails: the record gets the code, one log line, no second line from `StatusPages`.
- A model whose engine fails on GPU at 8192 but works at 4096: it must load on GPU at 4096 (step-down before the next tier), not fall to CPU.
- Template fallback with a reused conversation and with tools in the request: the retry must not loop and must not send twice to the client.
- Settings saved from an old app version (no `context_tokens` key) read as 16384; a value outside the list (e.g. 12000 via API) is rejected with 400 `invalid_request_error`.
- A forced load that really runs out of memory: the error is shown with its cause, nothing is recorded as a measurement, the app stays alive.
- Cause chain in log details: repeated identical messages appear once; a chain of depth > 8 does not hang.

---

### Task 1: Cause chain in log details

**Files:**
- Modify: `app/src/main/java/com/pocketnode/server/EventLog.kt`
- Create: `core/src/main/kotlin/com/pocketnode/server/api/CauseChain.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/api/CauseChainTest.kt`

**Interfaces:**
- Produces: `fun Throwable.causeChainText(maxDepth: Int = 8): String` — `"<SimpleName>: <message>"` for the outer throwable, then `" ← <SimpleName>: <message>"` for each cause whose message differs from every earlier one; stops at `maxDepth` or a cycle.

- [ ] **Step 1: Write failing tests** `outerOnly`, `chainListsEachDistinctMessage` (ModelLoadFailed → BackendLoadException → RuntimeException("Failed to create engine: x") gives three parts joined by `" ← "`), `duplicateMessagesAppearOnce`, `cycleStops` (a throwable whose cause is itself via `initCause` on a custom class).
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*CauseChainTest'` → FAIL (unresolved reference).
- [ ] **Step 3: Implement** `causeChainText` in `CauseChain.kt`; in `EventLog.log` set `detail = error?.causeChainText()`.
- [ ] **Step 4: Run** the test → PASS; `./gradlew :app:testDebugUnitTest` → PASS.
- [ ] **Step 5: Commit** `feat: show the cause chain in log details`.

### Task 2: Error code per request and one log line per failure

**Files:**
- Modify: `core/src/main/kotlin/com/pocketnode/server/admin/RequestLog.kt` (add field)
- Modify: `core/src/main/kotlin/com/pocketnode/server/api/Module.kt` (`handleChatCompletion`, `ChatProgress`, `StatusPages`)
- Modify: `core/src/main/kotlin/com/pocketnode/server/api/Sse.kt` (in-stream errors: no own log line for chat requests any more; the handler logs)
- Modify: `core/src/main/resources/web/admin/js/pages/overview.js:173`, `core/src/main/resources/web/admin/js/i18n.js`
- Test: `core/src/test/kotlin/com/pocketnode/server/api/RequestErrorLoggingTest.kt`, extend the existing RequestLog/admin JSON test that builds `RequestRecord(`

**Interfaces:**
- Produces: `RequestRecord.errorCode: String?` (`@SerialName("error_code")`, default `null`, placed after `outcome`).
- Consumes: `Throwable.causeChainText()` from Task 1 for the log message; `Throwable.toApiError()` (existing) for code and status.

- [ ] **Step 1: Write failing tests** (FakeBackend + test server, as existing api tests do):
  - `contextTooLongRecordsCodeAndLogsWarn`: backend throws `EngineException.ContextLengthExceeded(4096)` → record `outcome == "error"`, `errorCode == "context_length_exceeded"`; exactly one log line, level WARN, message contains `context_length_exceeded`.
  - `internalErrorLogsErrorOnce`: backend throws `RuntimeException("boom")` → one ERROR line, contains `internal_error` and `boom`.
  - `streamErrorAfterTokensRecordsCode`: stream emits text then fails with an internal error → record code `internal_error`, exactly one log line.
  - `okAndCancelledHaveNoCode`: outcome `ok` and `cancelled` → `errorCode == null`.
  - `adminChatRouteLogsOnce`: same as the first test on `/admin/api/chat/completions` → one line.
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*RequestErrorLoggingTest'` → FAIL.
- [ ] **Step 3: Implement.** `ChatProgress` stores the failing throwable (from `onCompletion` cause or the handler's catch); the handler's `finally` derives `errorCode` via `toApiError().code` and writes one line: `"Request failed at <path>: <code> (model <model or ->)"` with the throwable, level by status. Mark the call (call attribute) so `StatusPages` and the SSE writer skip their own line for chat requests; other routes keep today's `StatusPages` logging.
- [ ] **Step 4: Web table.** Error badge text becomes `outcomeText(r.outcome) + (r.error_code ? ' · ' + r.error_code : '')`.
- [ ] **Step 5: Run** the new tests and `./gradlew :core:test` → PASS.
- [ ] **Step 6: Commit** `feat: record the error code of failed requests and log every failure once`.

### Task 3: Context size setting

**Files:**
- Modify: `core/src/main/kotlin/com/pocketnode/server/engine/Types.kt` (`LoadedModel` gets `contextFixed: Boolean = false`)
- Modify: `core/src/main/kotlin/com/pocketnode/server/engine/litert/LiteRtRuntime.kt` (`open`, `LiteRtSession`)
- Modify: `core/src/main/kotlin/com/pocketnode/server/engine/litert/LiteRtLmBackend.kt` (replace unused `maxTokens` ctor param with `contextTokens: () -> Int = { DEFAULT_CONTEXT_TOKENS }`; step-down in `loadTiers`)
- Create: `core/src/main/kotlin/com/pocketnode/server/engine/ContextSizes.kt`
- Modify: `core/src/main/kotlin/com/pocketnode/server/admin/AdminDto.kt` (`AdminSettings.contextTokens`, `AdminSettingsPatch.contextTokens`, `AdminStatus.contextFixed` → `context_fixed`), admin settings validation, `DevAdminBackend.kt`
- Modify: `app/src/main/java/com/pocketnode/server/settings/Settings.kt`, `SettingsStore.kt`, `admin/AppAdminBackend.kt`, `PocketNodeApp.kt:252`, `ui/SettingsScreen.kt`, `ui/SettingsViewModel.kt`, `res/values/strings.xml`, `res/values-de/strings.xml`
- Modify: `core/src/main/resources/web/admin/js/pages/settings.js`, `pages/overview.js:118`, `i18n.js`
- Test: `LiteRtLmBackendTest.kt` (fake runtime), `ContextSizesTest.kt`, the admin settings route test, `SettingsStoreTest` (or the existing app settings test)

**Interfaces:**
- Produces in `ContextSizes.kt`: `val CONTEXT_SIZES = listOf(4096, 8192, 16384, 32768, 65536, 131072)`, `const val DEFAULT_CONTEXT_TOKENS = 16384`, `fun stepDown(size: Int): Int?` (next smaller entry, null below 4096).
- `LiteRtRuntime.open(..., maxTokens: Int?, ...)` keeps its signature; `maxTokens` now means "context to request". Add `fun isDynamicContext(modelPath: String): Boolean = true` to `LiteRtRuntime` (real impl: `ModelInfo.from(path).use { it.isDynamicContext() }`, false if unreadable).
- `LiteRtSession.contextFixed: Boolean` (default false in the interface).

- [ ] **Step 1: Write failing tests.**
  - `ContextSizesTest`: `stepDown(131072) == 65536`, `stepDown(32768) == 16384`, `stepDown(4096) == null`.
  - `LiteRtLmBackendTest.dynamicModelGetsSetting`: fake runtime reports dynamic; setting 65536 → `open` called with `maxTokens = 65536`.
  - `fixedModelGetsNull`: fake runtime reports not dynamic → `open` called with `maxTokens = null`, `LoadedModel.contextFixed == true`.
  - `stepsDownOnSameAcceleratorBeforeNextTier`: fake GPU open throws for maxTokens > 4096 → calls are GPU 16384, GPU 8192, GPU 4096; loaded on GPU with 4096; one WARN per step containing `context`.
  - `fallsToNextTierWhenEvenSmallestFails`: GPU always throws → GPU 16384, GPU 8192, GPU 4096, CPU 16384.
  - Admin settings route: PATCH `{"context_tokens":16384}` stored; `{"context_tokens":12000}` → 400 `invalid_request_error`.
  - App settings store: missing key reads 16384; round-trip 131072.
- [ ] **Step 2: Run** the new tests → FAIL.
- [ ] **Step 3: Implement core.** In `loadTiers`, per accelerator: if dynamic, try the setting then each `stepDown` until 4096 (log WARN `"Model '<id>' did not start on <acc> with a context of <n> tokens; trying <m>"`), then move to the next tier; if not dynamic, one attempt with `null`. `RealLiteRtRuntime.open` passes `maxNumTokens = maxTokens` (unchanged line) and the existing `context` computation stays.
- [ ] **Step 4: Implement app + web.** Settings field `contextTokens: Int = DEFAULT_CONTEXT_TOKENS` (values outside `CONTEXT_SIZES` read as default); a choice row like "idle unload" in the app; a `<select>` in the web settings page with the hint text; overview shows `overview.context` plus ` · fest im Modell` / ` · fixed by the model` when `context_fixed`.
- [ ] **Step 5: Run** the new tests and the full check → PASS, lint 0/4.
- [ ] **Step 6: Commit** `feat: context size setting with automatic step-down`.

### Task 4: ChatML fallback for templates the engine cannot apply

**Files:**
- Create: `core/src/main/resources/templates/chatml-fallback.jinja`
- Modify: `core/src/main/kotlin/com/pocketnode/server/engine/litert/LiteRtRuntime.kt` (`TemplateRejectedException`, `ConversationPlan.chatTemplate: String?`, pass it to `ConversationConfig.chatTemplate`; map the send-time and create-time `LiteRtLmJniException` whose message contains `Failed to apply template`)
- Modify: `core/src/main/kotlin/com/pocketnode/server/engine/litert/LiteRtLmBackend.kt` (retry pattern next to the `ToolsRejectedException` handling at lines 269–284)
- Test: `LiteRtLmBackendTest.kt`, `LiteRtRealModelTest.kt` (real model, skipped when the file is missing)

**Interfaces:**
- Produces: `class TemplateRejectedException(message: String, cause: Throwable) : RuntimeException(message, cause)`; `fun chatMlFallbackTemplate(): String` (loads the resource once).

The template must render string content and lists of `{type: "text", text}` parts, a leading system message, user/assistant history and `add_generation_prompt`. A version that worked with the real `Qwen2.5_Coder_3B_It.litertlm` on 2026-12-05:

```jinja
{%- macro text(c) -%}{%- if c is string -%}{{ c }}{%- else -%}{%- for p in c -%}{%- if p.type == 'text' -%}{{ p.text }}{%- endif -%}{%- endfor -%}{%- endif -%}{%- endmacro -%}
{%- if messages[0].role == 'system' -%}{{ '<|im_start|>system\n' }}{{ text(messages[0].content) }}{{ '<|im_end|>\n' }}{%- endif -%}
{%- for message in messages -%}{%- if not (loop.first and message.role == 'system') -%}{{ '<|im_start|>' + message.role + '\n' }}{{ text(message.content) }}{{ '<|im_end|>\n' }}{%- endif -%}{%- endfor -%}
{%- if add_generation_prompt -%}{{ '<|im_start|>assistant\n' }}{%- endif -%}
```

- [ ] **Step 1: Write failing tests.**
  - `templateRejectionRetriesWithFallbackOnce`: fake conversation throws `TemplateRejectedException` on the first send when `plan.chatTemplate == null` → second conversation opened with `chatTemplate == chatMlFallbackTemplate()`; client gets the answer; one WARN containing `template`.
  - `fallbackIsKeptForLaterRequests`: the next request opens with the fallback directly, no WARN.
  - `fallbackFailingToo_surfacesError`: both attempts throw → the request fails with `internal_error`, no third attempt.
  - `newLoadForgetsFallback`: after unload/load the first request uses `null` again.
  - Real model (`LiteRtRealModelTest`, skipped without `/tmp/models/Qwen2.5_Coder_3B_It.litertlm`): system + one history pair + question → non-empty answer through the backend.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement.** Map the JNI message to `TemplateRejectedException` in `openConversation` and `send`; in the backend catch it before any output, set a per-session flag, log WARN `"Model '<id>': its chat template does not work with this runtime; using the built-in ChatML template until it is unloaded"`, and rerun with a fresh conversation (no reuse). Output already sent → rethrow.
- [ ] **Step 4: Run** the tests (stop Gradle/Kotlin daemons before the real-model test) → PASS.
- [ ] **Step 5: Commit** `fix: fall back to a ChatML template when a model's own template fails`.

### Task 5: Load anyway and measured memory per model

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/engine/MemoryMeasurements.kt`
- Modify: `core/src/main/kotlin/com/pocketnode/server/engine/EngineManager.kt` (`load`, `loadLocked`, `checkMemory`, `requiredFor`)
- Modify: `core/src/main/kotlin/com/pocketnode/server/admin/AdminBackend.kt`, `AdminRoutes.kt` (`POST /models/{id}/load`), `DevAdminBackend.kt`
- Modify: `app/src/main/java/com/pocketnode/server/admin/AppAdminBackend.kt`, `PocketNodeApp.kt`, the model list UI and its ViewModel, `ui/EngineErrorTexts.kt`, strings (de/en)
- Create: `app/src/main/java/com/pocketnode/server/settings/MemoryMeasurementStore.kt` (DataStore, key `measured_memory`)
- Modify: web `js/pages/models.js` (or the page that loads models), `js/i18n.js`
- Test: `EngineManagerTest.kt`, `MemoryMeasurementsTest.kt`, the admin routes test, an app store test

**Interfaces:**
- Produces: `interface MemoryMeasurements { fun factorFor(key: MeasurementKey): Double?; fun record(key: MeasurementKey, factor: Double) }`, `data class MeasurementKey(val modelId: String, val sizeBytes: Long, val contextTokens: Int)`, `class InMemoryMeasurements : MemoryMeasurements` (default for core and tests).
- Produces: `EngineManager.load(modelId: String, skipMemoryCheck: Boolean = false)`; `AdminBackend.load(modelId: String, force: Boolean = false)`; route body `{"force": true}` (empty body = false).
- Consumes: `memoryFactor(growthBytes, sizeBytes)` from `profile/OptimizationRules.kt` (clamps to the allowed range); `LoadedModel.contextTokens`.

Factor precedence in `requiredFor`: profile factor → measured factor → `DEFAULT_MEMORY_FACTOR`. Growth after a successful load = max(drop of `availableMemoryBytes`, growth of `processMemoryBytes`) between just before `backend.load` and just after; skip recording when neither value is known. GPU memory does not always show in the process RSS, hence the system-wide drop.

- [ ] **Step 1: Write failing tests.**
  - `skipMemoryCheckLoadsDespiteShortage`: free 7.3 GB, file 6.03 GB, no profile → `load(id)` throws `InsufficientMemory`; `load(id, skipMemoryCheck = true)` loads; one WARN containing `memory check skipped`.
  - `successfulLoadRecordsMeasuredFactor`: available drops by 4.8 GB during a load of a 6.03 GB file → `record(key, memoryFactor(4.8 GB, 6.03 GB))`.
  - `measuredFactorIsUsedNextTime`: with that record, `load(id)` with 7.3 GB free passes the check.
  - `profileFactorWinsOverMeasured`.
  - `differentContextIsDifferentKey`: a record at 16384 does not apply at 65536.
  - Admin route: `POST /models/x/load` with `{"force":true}` calls `load("x", true)`; `/v1/chat/completions` auto-switch never skips.
  - App store: round-trip of two keys; unreadable data reads as empty.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement core** as above; `/v1` paths keep `skipMemoryCheck = false`.
- [ ] **Step 4: Implement app + web.** Where a load fails with `insufficient_memory`, the message shows needed and free MB (de: „Nicht genug freier Speicher für „%1$s“: %2$d MB nötig, %3$d MB frei“, existing string) and a button de „Trotzdem laden“ / en "Load anyway" that repeats the load with force. A short line under it: de „Kann fehlschlagen, wenn der Speicher wirklich nicht reicht.“ / en "May fail if memory really runs out."
- [ ] **Step 5: Run** the new tests and the full check → PASS, lint 0/4.
- [ ] **Step 6: Commit** `feat: load anyway and remember measured memory per model`.

### Task 6: Docs and device test

**Files:**
- Create: `docs/geraetetest-kontext.md` (German, numbered steps)
- Modify: `README.md` (settings list: context size; known limits: fixed-context models)

- [ ] **Step 1:** Device test covers: default 16384 shown after loading Gemma-4-E2B; switch to 32768, reload, overview shows 32768; DeepSeek-1.5B (`ekv4096`) shows "4096 · fest im Modell"; long Open WebUI chat no longer fails at 4096 with Qwen3.5-4B (if its file is dynamic); Qwen2.5-Coder-3B answers, log shows the template WARN once; the 9B/8B with too little free memory shows both numbers and „Trotzdem laden“, loads with it, and loads without the button the next time; a provoked error (context too long at 4096) shows `Fehler · context_length_exceeded` in the table and one WARN in the log; Gemma-4-E4B failure shows the CPU cause in the log detail.
- [ ] **Step 2:** Full check passes.
- [ ] **Step 3: Commit** `docs: device test for context size and diagnostics`.
