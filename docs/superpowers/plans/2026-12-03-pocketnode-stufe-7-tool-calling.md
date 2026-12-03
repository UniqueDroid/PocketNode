# Stage 7 – Tool Calling and Load Progress Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** OpenAI-compatible tool calling through LiteRT-LM's built-in tool support, a tool round trip in the test chat, and a RAM progress bar while a model loads.

**Architecture:** `:core` gets tool types, request/response mapping and SSE for `tool_calls`; the LiteRT runtime passes tools as `OpenApiTool`s with `automaticToolCalling = false` and returns the model's calls. `:app` adds the test-chat tool round trip and samples RSS for the load bar.

**Tech Stack:** Kotlin, Ktor, kotlinx.serialization, LiteRT-LM 0.20.0, Jetpack Compose, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-03-pocketnode-tool-calling-design.md`

## Global Constraints

- Accept `tools` (type `function`), `tool_choice` (`auto` | `none` | `required` | `{"type":"function","function":{"name":…}}`), ignore `parallel_tool_calls`.
- Tool name must match `^[a-zA-Z0-9_-]{1,64}$`; `parameters` must be a JSON object if present; unknown `tool_choice` function, unknown `tool_call_id` → 400 `invalid_request_error` (codes `invalid_tool`, `invalid_tool_choice`, `invalid_tool_call_id`).
- Non-streaming tool response: `tool_calls[{id, type:"function", function:{name, arguments:"<JSON string>"}}]`, `finish_reason: "tool_calls"`. Streaming: one chunk with `delta.tool_calls` (with `index`), then `finish_reason: "tool_calls"`.
- Tool-call ids: `call_` + 24 random `[A-Za-z0-9]` when none is given.
- Engine rejects tools for a model → one retry without tools, one WARN log line naming the model; no 400.
- PocketNode never executes tools (except the test chat's local sample tool `get_current_time` in the app).
- Load bar: RSS growth since load start / `loadingRequiredBytes`, capped at 100 %, sampled every 250 ms; indeterminate without estimate; text "RAM 2.1 / 4.9 GB" (de "RAM 2,1 / 4,9 GB").
- Existing API wire format and error codes otherwise unchanged. English code/comments/logs/docs; UI strings de + en; `docs/geraetetest-stufe-7.md` German. Every test returns Unit. Commit trailer: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` + `Claude-Session: https://claude.ai/code/session_01Sb3gazV7HrUUqob7HbY9rp`.

## Review Focus

1. Open WebUI's real flow: request with tools → `tool_calls` → second request whose history holds the assistant `tool_calls` message (content null) and the `tool` message → final text answer; both streaming and non-streaming.
2. A model whose template has no tool support: answers as text, no 400, no crash, one WARN.
3. Tool arguments the model produces that are not valid JSON or contain nested objects/arrays/unicode: `arguments` is always a valid JSON string.
4. Requests without `tools` behave exactly as before (same mapping, same output, same performance path).
5. Load bar with a load that fails, is cancelled, or switches model mid-way: the bar disappears, no stale value.

---

### Task 1: Tool types, request mapping and responses (core API)

**Files:** `core/.../engine/Types.kt`, `core/.../api/Dto.kt`, `core/.../api/RequestMapper.kt`, `core/.../api/Module.kt`, `core/.../api/Sse.kt`, `core/.../engine/FakeBackend.kt`; tests `RequestMapperTest`, `DtoTest`, `SseTest`, `ModuleTest`, `FakeBackendTest`.

**Interfaces – Produces:**
```kotlin
enum class Role { SYSTEM, USER, ASSISTANT, TOOL }
data class ToolCall(val id: String, val name: String, val argumentsJson: String)
data class ChatMessage(val role: Role, val text: String, val toolCalls: List<ToolCall> = emptyList(), val toolCallId: String? = null, val toolName: String? = null)
data class ToolSpec(val name: String, val description: String?, val parametersJson: String?)
sealed interface ToolChoiceSpec { data object Auto; data object None; data object Required; data class Function(val name: String) }  // each : ToolChoiceSpec
data class GenerationRequest(…existing…, val tools: List<ToolSpec> = emptyList(), val toolChoice: ToolChoiceSpec = ToolChoiceSpec.Auto)
enum class FinishReason { STOP, LENGTH, TOOL_CALLS }
GenerationEvent.ToolCalls(val calls: List<ToolCall>)   // emitted before Done
fun newToolCallId(random: Random = Random.Default): String
```
- [ ] **Step 1: Failing tests:** RequestMapperTest — `tools are mapped` (name, description, parameters JSON string); `tool choice variants are mapped` (4 forms); `assistant tool calls and tool results are mapped` (assistant with null content + tool_calls, tool message → TOOL with toolCallId and toolName from the matching call); `last message may be a tool result`; `unknown tool call id is rejected` (invalid_tool_call_id); `invalid tool name is rejected` (invalid_tool); `tool choice for an unknown function is rejected` (invalid_tool_choice); `non function tool type is rejected`; `parallel tool calls is ignored`; replace `tools are rejected`. DtoTest — `tool call response serialises` (content null omitted? → serialise as `"content":null` per OpenAI; finish_reason tool_calls). SseTest — `tool calls stream in one chunk with index then finish reason`. ModuleTest — fake model end to end: `use tool get_weather` with tools → tool_calls response (non-stream and stream); follow-up with tool message → `Tool result: …`. FakeBackendTest accordingly.
- [ ] **Step 2: Run** `./gradlew :core:test` — Expected: FAIL/compile errors.
- [ ] **Step 3: Implement.** Keep the old path byte-identical for requests without tools.
- [ ] **Step 4: Run** `.superpowers/runall.sh` — Expected: green.
- [ ] **Step 5: Commit** `feat: OpenAI tool calling in the API layer`

### Task 2: LiteRT-LM tool mapping

**Files:** `core/.../engine/litert/LiteRtMapping.kt`, `LiteRtRuntime.kt`, `LiteRtLmBackend.kt`; tests `LiteRtMappingTest`, `LiteRtLmBackendTest` (fake runtime).

**Interfaces – Consumes:** Task 1 types. **Produces:** `ConversationPlan` gains `tools: List<ToolSpec>`, `toolChoice`, and the last message as `LastMessage.User(text)` | `LastMessage.ToolResult(name, content)`; history entries keep toolCalls / tool results; `LiteRtSession.generate` reports tool calls (e.g. `onToolCalls(List<ToolCall>)` or a richer event flow).
- [ ] **Step 1: Failing tests:** `plan keeps tools and choice`; `history maps assistant tool calls and tool results`; `last tool result becomes the new message`; `OpenAI tool schema becomes the OpenApiTool description` (`{"name","description","parameters"}` JSON); `tool call arguments map becomes a JSON string` (nested map/list/number/unicode → valid JSON); `engine rejecting tools retries once without tools and warns` (fake runtime throws the rejection on the first call).
- [ ] **Step 2: Run** — Expected: FAIL.
- [ ] **Step 3: Implement.** Real session: `ConversationConfig(tools = specs.map { tool(OpenApiTool…) }, automaticToolCalling = false, …)`, `sendMessageAsync(lastMessage, …, toolChoice = …)`; collect `message.toolCalls` from streamed messages; convert `ToolCall.arguments` (Map) to JSON via kotlinx.serialization (no Gson dependency in our code). Narrow detection of "tools not supported" from the LiteRtLmJniException message; log the original message.
- [ ] **Step 4: Run** `.superpowers/runall.sh` — Expected: green.
- [ ] **Step 5: Commit** `feat: pass tools to LiteRT-LM and return the model's tool calls`

### Task 3: Test chat tool round trip (app)

**Files:** `app/.../diagnosis/TestChatClient.kt`, `app/.../ui/DiagnosisViewModel.kt`, `ui/DiagnosisScreen.kt`, strings; tests `TestChatClientTest`, `DiagnosisViewModelTest`.
- [ ] **Step 1: Failing tests:** `tool switch sends the sample tool`; `tool call is answered locally and the final answer is shown` (fake server returns tool_calls then text; client sends second request with assistant tool_calls + tool message containing the device time); `model without tool call just answers`.
- [ ] **Step 2–4:** implement (switch "Test tool" / „Werkzeug testen“, line "Tool called: get_current_time" / „Werkzeug aufgerufen: get_current_time“), run full suite with lint/assemble.
- [ ] **Step 5: Commit** `feat: tool round trip in the test chat`

### Task 4: Load progress bar

**Files:** `core/.../engine/EngineManager.kt` (state `loadingRequiredBytes`), `app/.../hardware/` (RSS reader), `ui/OverviewViewModel.kt`, `ui/OverviewScreen.kt`, `ui/ModelsViewModel.kt`, `ui/ModelsScreen.kt`, strings; tests `EngineManagerTest`, `LoadProgressTest` (pure), ViewModel tests.

**Interfaces – Produces:** `EngineState.loadingRequiredBytes: Long?`; `fun parseVmRssBytes(status: String): Long?`; `data class LoadProgress(val usedBytes: Long, val requiredBytes: Long?) { val fraction: Float? }`.
- [ ] **Step 1: Failing tests:** `loading state carries the required bytes and clears after load, failure and cancel`; `parse VmRSS` (kB → bytes, missing → null); `progress fraction is capped and null without estimate`; ViewModels expose progress while loading and null otherwise (fake RSS source).
- [ ] **Step 2–4:** implement; sampling only while loading and while the screen is visible; run full suite with lint/assemble.
- [ ] **Step 5: Commit** `feat: RAM progress bar while a model loads`

### Task 5: Docs and device test

**Files:** `README.md` (API section: tool calling, Open WebUI note: Native mode now works; test chat switch; load bar), `docs/superpowers/specs/2026-11-27-pocketnode-design.md` roadmap (7 Tool calling and load progress, 8 Performance (incl. evaluating speculative decoding), 9 Web admin with several API keys, 10 `/v1/embeddings` (evaluate the LiteRT-LM embedding engine)), `docs/geraetetest-stufe-7.md` (German).
- [ ] **Step 1:** Device test: Open WebUI with web search in Native mode against a tool-capable model (Qwen3 4B Instruct, Gemma 4 E2B/E4B) → search happens, answer uses results; curl non-stream and stream examples with a tool; model without tool support answers text + WARN in the log; test chat switch round trip; load bar on Models and overview with a large model, failed load, switching models.
- [ ] **Step 2: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 3: Commit** `docs: stage 7 – tool calling, load progress, device test`
