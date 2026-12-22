# Reference Models Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Gemma 4 E2B and Qwen3.5 2B use the phone's hardware as well as LiteRT-LM allows, and Qwen gets tools and an honest context size.

**Architecture:** The optimizer measures a long prompt and two kinds of answers and tries both speculative modes. `LiteRtLmBackend` runs Open WebUI's side requests in a second, short-lived conversation. Tools for Qwen3.5 are plain text towards the engine; the request plan stays unchanged for reuse and finish reasons.

**Tech Stack:** Kotlin, LiteRT-LM 0.20.1, Compose, plain ES modules.

**Spec:** `docs/superpowers/specs/2026-12-22-pocketnode-reference-models-design.md`

**Execution:** natively in one session (Jan approved design, plan and build in one step on 2026-12-22).

## Global Constraints

- LiteRT-LM exactly `0.20.1`; profile schema version stays 1; new JSON fields are optional.
- Everything in the repo is English; UI strings in de and en; the device test is German.
- The existing 256-token benchmark prompt stays byte-identical.
- An option is kept only if the typical request gets at least 5 % faster.
- Side request marker: `### Task:`. Qwen3.5 context: 4096.
- Tests: `./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` (JDK 25).

## Review Focus

- A model whose context is too small for the long prompt: measured without it, not failed.
- A `<tool_call>` marker split over several chunks: no part of it reaches the client.
- A tool call cut off by `max_tokens`: plain text and one WARN, no broken call.
- A side request while the engine has no room for a second conversation: answered after closing the kept chat.
- A kept chat after a side request, with and without failure of the side request: still reused.

### Task 1: Runtime and measurement

**Files:** `gradle/libs.versions.toml`, `engine/InferenceBackend.kt`, `engine/litert/LiteRtRuntime.kt`, `engine/litert/LiteRtLmBackend.kt` (option text), `profile/{DeviceProfile,ProfileJson,OptimizationRules,EngineOptimizer}.kt`, new `profile/BenchmarkPrompts.kt`, app `ui/ProfileTexts.kt` and strings, web `optimize.js`, `i18n.js`; matching tests.

**Produces:** `EngineOptions.speculativeAdaptive`; `EngineChoice.speculativeAdaptive`, `CandidateResult.{speculativeAdaptive,codeDecodeTps,longPrefillTps}`; `CandidateResult.effectivePrefillTps`, `CandidateResult.effectiveDecodeTps` (harmonic mean of both answers, because times are averaged).

- [ ] Tests: `optionPaysOff` averages prose and code (prose slower, code much faster → kept; the reverse → dropped); long prefill replaces the short one; ADAPTIVE is measured after ON and kept only if 5 % faster than the best so far; `ContextLengthExceeded` on the long prompt leaves `longPrefillTps` null and the candidate OK; old profile JSON still loads; negative new rates are rejected.
- [ ] Run, see them fail, implement, run green, commit.

### Task 2: Side requests

**Files:** `engine/litert/ConversationReuse.kt` (`fun ConversationPlan.isSideRequest(): Boolean`), `LiteRtLmBackend.kt`; `LiteRtLmBackendTest.kt`.

- [ ] Tests: chat, side request, chat → the third request reuses; the side conversation is closed; a side request that fails or is cancelled leaves the chat; a side conversation that cannot start closes the kept one and is retried once; a request with history and the marker is a normal request.
- [ ] Run, see them fail, implement, run green, commit.

### Task 3: Tools as text for Qwen3.5

**Files:** new `engine/litert/QwenToolText.kt`, `LiteRtRuntime.kt` (`LiteRtSession.rendersTools(tool: ToolSpec): Boolean`), `LiteRtLmBackend.kt`; new `QwenToolTextTest.kt`, `LiteRtLmBackendTest.kt`.

**Produces:** `isQwen35(path: String): Boolean`; `ConversationPlan.withToolText(): ConversationPlan`; `LiteRtMessageSpec.toToolText()`; `class QwenToolParser(tools)` with `feed(text): String` and `finish(): Result(text, calls, malformed)`.

Detection: the name starts with `Qwen3.5` and the rendered preface does not contain the tool's name. The Kotlin API has no "function calling" flag, so the template itself is asked.

- [ ] Tests: system text equals Qwen's own template output; values typed by schema; parallel calls; split marker; text before a call; malformed or unknown call returned as text; history calls and results written back; the next turn reuses.
- [ ] Run, see them fail, implement, run green, commit.

### Task 4: True context size

**Files:** `engine/ContextSizes.kt`, `LiteRtRuntime.kt`, `LiteRtLmBackend.kt`, `EngineManager.kt`; tests.

**Produces:** `knownContextLimit(path): Int?`; `engineContextLimit(message): Int?` (reads `5226 >= 4096`).

- [ ] Tests: Qwen3.5 opens without a requested context and reports 4096 fixed even at setting 16384; the engine's smaller limit reaches the error, the state and the room check; a larger number never raises the limit.
- [ ] Run, see them fail, implement, run green, commit.

### Task 5: Real models, docs, device test

- [ ] Run the real-model tests with both files on the CPU; add tests for tools, side requests and context.
- [ ] README, `profiles/README.md`, `docs/geraetetest-referenzmodelle.md`.
- [ ] Full build, review of the whole diff, debug APK.
