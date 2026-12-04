# PocketNode – Performance: conversation reuse, memory measurement, engine options (design)

Date: 2026-12-04 · Status: approved by Jan ("Ja passt so")

## Intent

Jan's measurements (Pixel 7 Pro, Qwen3.5 4B) show a typical request (1500 tokens in, 300 out) takes about 120 s, of which roughly 65 s is reading the prompt (prefill ≈ 23 tok/s on CPU, 18.5 on GPU). With Open WebUI and tools the prompts are long (system prompt, tool descriptions, search results) and every turn re-sends the whole history. PocketNode currently creates a fresh LiteRT-LM conversation per request and prefills the full history every time. The phone stays cool, so there is headroom. This stage removes the repeated prefill, fixes the optimizer's memory measurement ("0 MB" on the first CPU candidate) and lets the optimizer try two LiteRT-LM engine options.

## Goals

1. **Conversation reuse.** After a request finishes normally, the backend keeps that LiteRT-LM conversation (its KV cache) plus a description of what it contains. If the next request's history equals that content and only the last message is new, the backend sends just the last message to the kept conversation. Otherwise it closes the kept conversation and works exactly as today.
2. **Settings switch** "Reuse conversation" / „Gespräch weiterverwenden", default on. Off → always a fresh conversation (today's behaviour).
3. **Log line per request** (INFO): reused or fresh, and on reuse the number of history tokens that did not have to be read again.
4. **Memory measurement.** The optimizer measures memory growth after loading and again after the measured run and uses the larger value; values never show as 0 MB because of lazily mapped weights.
5. **Engine options in the optimizer.** After the normal candidate pass, the winner is measured once more with speculative decoding on (`SpeculativeDecodingConfig(ON)`), and, if the winner is CPU, once more with YNNPACK (`ExperimentalFlags.enableYnnpack = true`). An option is kept only if it makes the typical request at least 5 % faster than the plain winner; a failing option (unsupported by the model or device) is recorded as unavailable and changes nothing. The profile stores the chosen options; old profiles without them still load (options off).

## Non-goals

- Several kept conversations (one per client chat) — memory on a 12 GB phone is too tight; one kept conversation serves the active chat.
- Investigating why GPU prefill is slower than CPU for some models (needs device data; the new measurements help).
- Changing the wire format.

## Reuse rules (binding)

- **Key** (must be equal): model id and engine options, system instruction, tools (names, descriptions, parameter JSON), sampler (top-k, top-p, temperature) and an explicitly requested seed (a seed PocketNode picked at random is not part of the key), max output tokens.
- **Content** of a kept conversation: the plan's history + the sent last message + the generated reply (text, tool calls). A new request matches when its history equals that content message by message — role, text compared after trimming surrounding whitespace, tool calls by name and canonical arguments JSON (ids ignored, since clients echo our ids), tool results by name and value — and its last message is a user message or a tool-result group.
- **Kept only after a natural end**: the LiteRT flow completed (no cancellation, no client disconnect, no stop-sequence or max-token cut by PocketNode's limits, no exception). Anything else closes the conversation.
- **Dropped** on unload, idle unload, model switch, engine-option change, optimization (exclusive), settings switch off, and when the kept conversation's token count plus the new message would exceed the context (fresh conversation instead; the existing "too long" handling then applies).
- **Usage**: `prompt_tokens` keeps meaning the full prompt (kept tokens + newly read tokens), not only the new part.
- A reply containing reasoning/channel content that the client will not send back makes the next request a mismatch → fresh (correct, just no speed-up).

## Approaches (reuse)

- **A – one kept conversation, exact prefix match (chosen).** Simple, bounded memory, safe fallback.
- B – several conversations keyed by history hash. More hits with several clients, but multiplies KV memory. Rejected for now.
- C – re-render and compare token sequences. More robust to formatting differences but needs the tokenizer outside LiteRT-LM. Rejected.

## Constraints

English code/logs/docs; UI strings de + en; device test `docs/geraetetest-stufe-8.md` German. Every test returns Unit. Profile schema stays 1 (new optional fields with defaults). Requests behave identically when the switch is off.

## Left to the builder

Where exactly the reuse state lives (inside the LiteRT session is preferred, decision as a pure tested function), how the experimental flags are applied safely (global flag set before engine creation, reset afterwards), the UI text for options in the optimization result.
