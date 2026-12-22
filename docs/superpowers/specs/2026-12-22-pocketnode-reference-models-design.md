# PocketNode – Tuning for the two reference models (design)

Date: 2026-12-22 · Status: proposed, waiting for Jan's approval

## Intent

Jan wants PocketNode strongly optimized for phone hardware with two fixed reference models: **Gemma 4 E2B** and
**Qwen3.5 2B**. The phone is a retired device that only serves; it may run at its limits. Reference device: Pixel 7 Pro
(Tensor G2, Mali-G710, 12 GB). A small Qwen4 may replace Qwen3.5 2B once one exists.

## What was checked on 2026-12-22

Linux CPU, LiteRT-LM Python 0.20.1 and 0.21.0, real model files. Nothing here was measured on the Pixel 7 Pro.

| Finding | Evidence |
|---|---|
| Gemma's file was replaced on 2026-12-17 ("artisan GPU … with MTP", 2,481,831,936 bytes). The bundled profile was measured with the 2,588,147,712-byte file. | Hugging Face commit history, `profiles/google-pixel-7-pro.json` |
| Speculative decoding depends on the text: code 23.0 → 32.5 tok/s, German prose 21.2 → 18.3 tok/s (0.20.1, CPU, one run each). | own run |
| The Kotlin API 0.20.0 has a third mode, `ADAPTIVE`, which PocketNode does not try. | class file |
| Qwen has a GPU file since 2026-12-15, `Qwen3.5-2B_int8_gpu_composite_v0200.litertlm` (2,042,986,496 bytes). On a Pixel 8a (Mali-G715): about 460–490 tok/s prefill, 8–14 tok/s decode. The plain int8 file does not fit on that GPU. | model card |
| That Qwen file says "dynamic context", but the engine stops at 4096 tokens even when created with 16384. PocketNode would display 16384. | own run |
| Qwen ignores tools: its template drops them. With Qwen's original template the model calls correctly, but the runtime's parser expects JSON and fails. With the tool text in the system message and no tools passed to the runtime, 3 of 3 tool questions gave a well-formed call; 1 of 2 plain questions also triggered a needless call. | own run |
| Several conversations can be open on one engine without mixing state (Qwen, 0.20.1 and 0.21.0). | own run |

## Goals (typical request = 1500 tokens in, 300 out, on the Pixel 7 Pro)

1. Gemma: at most **18 s** (computed today: 22.5 s from the bundled profile).
2. Qwen: at most **35 s** (Pixel 8a numbers suggest 25–40 s).
3. Open WebUI, third chat round with title/tag generation on: the log says "Conversation reused", and the time to the
   first token is at most a quarter of the time with reuse switched off.
4. Qwen answers a web-search question through a structured tool call.
5. The displayed context is the one the engine really has.

The numbers are targets, not promises. If the device misses one, the result is reported and the target discussed.

## Non-goals

- An own LiteRT-LM build (Jan chose against it for now).
- Splitting one model across GPU and CPU; NPU for chat (already decided).
- Images with Qwen (would need the 3.15 GB file); Gemma covers images.
- Other models getting slower or losing features.
- Speculative `lenience` above 0: it trades answer quality for speed.

## Design

### 1. Runtime and files
LiteRT-LM goes from 0.20.0 to **0.20.1**, the version the Qwen GPU file was tested with. Not 0.21.0: that Qwen file is made
for 0.20. README and device test name the exact file, size and link for both models.

### 2. Optimizer measures what counts
- Prefill is measured with a second fixed prompt of about 1100 tokens, so the large prefill step is used; the existing
  256-token prompt stays and its values remain comparable.
- Refinement tries speculative decoding `ON` and `ADAPTIVE`, each on two fixed answers: German prose and code. The mean of
  the two typical-request times decides; the existing 5 % rule stays.
- New optional profile fields (mode, long-prompt prefill); schema version stays 1 and old files still load.
- Jan's exported profile with both models replaces the bundled Pixel 7 Pro profile.

### 3. Side requests no longer push out the chat
A request without history whose user message starts with Open WebUI's marker `### Task:` runs in its own short-lived
conversation next to the kept one and is closed afterwards. The kept chat stays. If the second conversation cannot be
opened, the kept one is closed and the request is tried once more, as today. All other requests behave as they do now.

### 4. Tools for Qwen3.5
For models that need it, PocketNode writes the tool list into the system message in Qwen's own format, passes no tools to
the runtime, and turns `<tool_call><function=…>` in the answer into `tool_calls`. Values are typed by the tool's schema.
Tool calls and results in the history are written back in the same format. The marker text is never streamed to the
client; a malformed call is returned as plain text with one WARN. Detection: the model file reports no function-calling
support **and** the name starts with `Qwen3.5`.

### 5. True context size
Qwen3.5 files count as fixed at 4096 tokens. For any other model, when the engine names a smaller limit in its
"too long" error, PocketNode shows and uses that limit until the next load. Long web searches will therefore not fit into
Qwen; Gemma remains the model for them.

## Approaches

- **A – tune app and models (chosen by Jan, 2026-12-22).** Removes the brakes found, no engine of our own to maintain.
- B – only measure and ship profiles. Least work, but tools, context and side requests stay as they are.
- C – additionally an own LiteRT-LM build. More room on the GPU, much effort at every update. Possible later.

## Order and checks

Sections 1 and 2, then 3, 4, 5. Each is test-first with fakes; tools, context and parallel conversations also run against
the real files on Linux. Then a German device test, `docs/geraetetest-referenzmodelle.md`, gives the numbers for the goals.

## Risks

- Mali-G710 may behave differently from the Pixel 8a. If Qwen does not start on the GPU, it runs on the CPU and goal 2 fails.
- Two open conversations on the GPU need extra memory; only checked on the CPU so far.
- The needless tool call seen with Qwen is model behaviour; PocketNode cannot fully prevent it.

## Left to the builder

Names of the new fields, wording of the two benchmark prompts, structure of the tool-text parser.
