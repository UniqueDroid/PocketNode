# Stage 8 – Performance Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Reuse the LiteRT-LM conversation across requests so only new messages are read, fix the optimizer's memory measurement, and let the optimizer try speculative decoding and YNNPACK.

**Architecture:** The LiteRT session keeps one conversation plus a pure "content + key" description; a pure function decides reuse vs fresh. The optimizer gets a refinement pass for engine options, stored as optional profile fields and passed through `InferenceBackend.load`.

**Tech Stack:** Kotlin, LiteRT-LM 0.20.0 (Conversation, SpeculativeDecodingConfig, ExperimentalFlags), kotlinx.serialization, Compose, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-04-pocketnode-performance-design.md`

## Global Constraints

- Reuse key: model id + engine options, system instruction, tools, sampler (top-k, top-p, temperature), explicitly requested seed only, max output tokens. Content: history + sent last message + generated reply; match message by message (role; text trimmed; tool calls by name + canonical arguments JSON, ids ignored; tool results by name + value); new last message is user or tool-result group.
- Keep only after a natural end (no cancellation, no PocketNode limit cut, no exception); drop on unload, idle unload, model switch, option change, exclusive/optimization, switch off, and when kept tokens + new message would exceed the context.
- `prompt_tokens` = full prompt (kept + new).
- Setting "Reuse conversation" / „Gespräch weiterverwenden", default on; off = today's behaviour exactly.
- INFO log per request: reused (with saved history tokens) or fresh.
- Memory growth = max(after load, after measured run), never negative.
- Refinement: winner + speculative decoding ON; CPU winner + YNNPACK; keep an option only if the typical request is ≥ 5 % faster; failure → option unavailable, nothing changes. Profile schema stays 1; new optional fields default off.
- English code/comments/logs/docs; UI strings de + en; `docs/geraetetest-stufe-8.md` German. Every test returns Unit. Commit trailer: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` + `Claude-Session: https://claude.ai/code/session_01Sb3gazV7HrUUqob7HbY9rp`.

## Review Focus

1. Open WebUI's real multi-turn flow (it re-sends the full history; assistant text may come back trimmed or altered, reasoning removed): reuse only when truly identical, never a wrong answer from stale KV.
2. A request cancelled mid-answer, cut by max_tokens or a stop sequence, or failing: the kept conversation is discarded, the next request starts fresh and is correct.
3. Two clients alternating (different histories): each request is correct; reuse simply misses; no leaks of the previous conversation (memory stays bounded to one).
4. Engine options that the model/device doesn't support: optimization completes, option recorded as unavailable, serving uses the plain winner.
5. Old profiles (without option fields) and profiles with options: load correctly; a profile chosen with speculative decoding is applied on load.

---

### Task 1: Conversation reuse in the LiteRT session (core)

**Files:** `core/.../engine/litert/LiteRtMapping.kt` (pure key/content/decision), `LiteRtRuntime.kt` (RealSession keeps the conversation), `LiteRtLmBackend.kt` (switch hook, log, usage), `InferenceBackend.kt`/`EngineManager.kt` only if a drop hook is needed; tests `ConversationReuseTest` (pure), `LiteRtLmBackendTest` (fake runtime), `LiteRtRealModelTest` (real model, skipped without env).

**Interfaces – Produces:**
```kotlin
data class ReuseKey(...)                        // from ConversationPlan (+ model/options)
data class KeptContent(val key: ReuseKey, val messages: List<LiteRtMessageSpec>)
sealed interface ReuseDecision { data object Fresh; data class Reuse(val newMessage: LastMessage) }  // : ReuseDecision
fun decideReuse(kept: KeptContent?, plan: ConversationPlan, enabled: Boolean): ReuseDecision
```
- [ ] **Step 1: Failing tests:** pure — `identical history and new user message reuses`; `trimmed whitespace still reuses`; `changed assistant text is fresh`; `tool calls match by name and arguments, ids ignored`; `tool result group as new message reuses`; `different system prompt, tools, sampler or explicit seed is fresh`; `random seed is not part of the key`; `two new messages is fresh`; `switch off is fresh`. Backend (fake runtime) — `second request sends only the new message`; `cancelled request drops the kept conversation`; `limit-cut request drops it`; `failure drops it`; `unload drops it`; `prompt tokens count kept plus new`; `log line says reused or fresh`. Real model (if env) — two-turn chat reuses and answers using turn-1 facts; token count grows instead of restarting.
- [ ] **Step 2: Run** — Expected: FAIL.
- [ ] **Step 3: Implement.** Use `Conversation.getTokenCount()` for kept tokens and the context check; close the kept conversation on every drop path; never two conversations alive at once.
- [ ] **Step 4: Run** `.superpowers/runall.sh` — Expected: green.
- [ ] **Step 5: Commit** `feat: reuse the LiteRT conversation when the history matches`

### Task 2: Settings switch (app)

**Files:** `settings/Settings.kt`, `settings/SettingsStore.kt`, `ui/SettingsScreen.kt`, `ui/SettingsViewModel.kt`, `PocketNodeApp.kt` (wire to the backend hook), strings; tests `SettingsStoreTest`, `SettingsViewModelTest`.
- [ ] **Step 1: Failing tests:** `conversation reuse defaults to on and can be switched off`; switching does not restart the server; backend hook reads the current value.
- [ ] **Step 2–4:** implement; full suite with lint/assemble.
- [ ] **Step 5: Commit** `feat: setting to switch conversation reuse off`

### Task 3: Optimizer memory measurement (core)

**Files:** `core/.../profile/EngineOptimizer.kt`; test `EngineOptimizerTest`.
- [ ] **Step 1: Failing tests:** `memory growth uses the larger of after load and after the measured run`; `growth never negative`; `first candidate after an unload is not 0 when memory grows during the run`.
- [ ] **Step 2–4:** implement; full suite.
- [ ] **Step 5: Commit** `fix: optimizer measures memory after the run as well`

### Task 4: Engine options (speculative decoding, YNNPACK)

**Files:** `core/.../engine/InferenceBackend.kt` (+ `EngineOptions(speculativeDecoding: Boolean = false, ynnpack: Boolean = false)` on load), `litert/LiteRtRuntime.kt`, `LiteRtLmBackend.kt`, `FakeBackend.kt`, `profile/DeviceProfile.kt` (`EngineChoice` + `CandidateResult` optional option fields), `profile/ProfileJson.kt`, `profile/OptimizationRules.kt`, `profile/EngineOptimizer.kt` (refinement pass), `engine/EngineManager.kt` (apply profile options on load); `app/.../ui/ProfileCards.kt`, `ProfileTexts.kt`, strings; tests accordingly.
- [ ] **Step 1: Failing tests:** `refinement measures winner with speculative decoding`; `cpu winner is also measured with ynnpack`; `option kept only if 5 percent faster`; `failing option is unavailable and winner unchanged`; `profile json without option fields still parses (options off)`; `profile json round trips options`; `engine manager loads with the profile's options`; `ynnpack flag is set only for that engine creation and reset afterwards` (pure helper / fake runtime); UI text shows the options of the winner and the refinement rows.
- [ ] **Step 2–4:** implement; full suite with lint/assemble.
- [ ] **Step 5: Commit** `feat: optimizer tries speculative decoding and YNNPACK`

### Task 5: Docs and device test

**Files:** `README.md`, roadmap in `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (8 Performance → link this spec), `profiles/README.md` (new optional fields), `docs/geraetetest-stufe-8.md` (German).
- [ ] **Step 1:** Device test: multi-turn in Open WebUI and the test chat with log lines "reused … tokens saved", timing turn 1 vs turn 2 with a long prompt; switch off → always fresh; cancel mid-answer then continue → fresh and correct; two clients alternating; optimization with a model → memory values non-zero, refinement rows for speculative decoding / YNNPACK, winner options; curl comparison of time to first token with and without reuse.
- [ ] **Step 2: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 3: Commit** `docs: stage 8 – performance, device test`
