# PocketNode – Context size and error diagnostics (short design)

Status: approved by Jan on 2026-12-05 ("dein Vorschlag ist okay").

## Why

Jan's stage 10 device test in Open WebUI showed four problems:

1. **Context too small.** Requests fail with "The input is longer than the context window of 4096 tokens"
   (Qwen3.5-4B, Qwen3-4B). Open WebUI sends the whole history, and its side requests (title, tags, follow-ups) do too.
   PocketNode never sets `EngineConfig.maxNumTokens`, so LiteRT-LM uses its default of 4096 even for models whose
   context can grow. Checked here: `gemma-4-E2B-it` reports `isDynamicContext() == true` and answered a ~10,000-token
   prompt correctly with `maxNumTokens = 12288`. Files exported with a fixed KV cache (`…_ekv4096`, `Qwen2.5_Coder_3B_It`)
   report `isDynamicContext() == false` and keep their size.
2. **Qwen2.5-Coder-3B never answers.** The Kotlin API always sends message content as a list of parts; line 23 of the
   model's own Jinja template does `'<|im_start|>' + message.role + '\n' + message.content`, which fails with
   "tried to use + operator on unsupported types string and sequence". Reproduced here with the real file. A ChatML
   template passed through `ConversationConfig.chatTemplate` that accepts both strings and part lists works (checked
   with system instruction, history and a new message).
3. **Errors without a reason.** Only `internal_error` and `model_load_failed` reach the log. Rejections such as
   `context_length_exceeded` or `model_not_loaded`, and errors written into a running stream, leave no trace. The
   "Letzte Anfragen" table only says "Fehler".
4. **Load failures without the real cause.** The log line keeps only the outer exception
   ("Model 'gemma-4-E4B-it' could not be loaded"); why the last tier (CPU) failed is lost.

5. **Memory check too strict.** Jan cannot load `Qwen3.5-9B_mixed_int4_gpu_composite_v0200` (6.03 GB) with 7.3–7.4 GB
   free, and `qwen3_8b_mixed_int4` mostly fails the same way. The refusal comes from PocketNode's own pre-check
   (file size × 1.2 + 512 MiB ≈ 7.75 GB), not from Android. Measured factors exist only for models the optimizer ran.
   Android's "available" memory also excludes background apps it would end for a foreground service.

## Goals

- A setting **"Kontextgröße" / "Context size"**: 4096, 8192, 16384, 32768, 65536 or 131072 tokens; default **16384** (widened by Jan on 2026-12-06: "Die Contex größe, muss größer sein"). Long inputs take long to read on the phone; the step-down keeps loads from failing.
  - Applies to models with a dynamic context. Models with a fixed context keep the size from their file.
  - Takes effect the next time a model is loaded (hint text says so).
  - If the engine cannot be created with the chosen size on an accelerator, PocketNode retries on the same accelerator
    with the next smaller size (down to 4096) before moving on to the next tier, and writes a WARN line for each step down.
  - The size actually in use is shown as today (overview, chat, `/v1/models` is unchanged); the overview additionally
    says when the size is fixed by the model file.
- **Template fallback:** when sending fails with a template error ("Failed to apply template"), PocketNode retries the
  same request once with a built-in ChatML template and keeps using that template for this model until it is unloaded.
  One WARN line says so.
- **Every failed chat request leaves one log line** with its error code and the root cause: WARN for 4xx codes,
  ERROR for 5xx codes. No request is logged twice.
- **`RequestRecord.errorCode`** (`error_code` in JSON, null unless the outcome is `error`); the "Letzte Anfragen" table
  shows the code next to "Fehler", e.g. "Fehler · context_length_exceeded".
- **Log details carry the cause chain**: the detail of a log entry lists each distinct message in the cause chain, not
  only the outer one.

- **"Load anyway" / „Trotzdem laden“** (added 2026-12-06, approved by Jan): when a load is refused with
  `insufficient_memory`, the app and the web admin offer a button that loads once without the memory pre-check and
  writes a WARN line. Requests through `/v1` never skip the check.
- **Remember measured memory per model** (added 2026-12-06): after every successful load PocketNode measures how much
  memory the model really took and stores it per model file (id, size and context size). Later checks for that model
  use the measured value instead of the default factor; the optimizer's measured factor still wins when a profile has one.
- **The refusal always names both numbers** (needed and free, in MB) wherever it is shown.

## Non-goals

- Per-model context sizes (Jan chose one setting for all).
- Making fixed-context files larger (impossible without re-exporting the model).
- Automatically trimming long histories.
- Reloading the model automatically when the setting changes.
- A "free RAM" button: Android does not let an app end other apps, and PocketNode already frees its own memory on unload.

## Approaches considered

- **One global setting with automatic step-down (chosen).** Simple to use; memory failures heal themselves.
- Per-model setting: more control, more UI; Jan declined.
- Always use the model's maximum: risks failed loads and slow first tokens on large models.

## Decisions left to the builder

- Exact wording of the fallback ChatML template, as long as it handles string and list content, a leading system
  message, assistant history and `add_generation_prompt`.
- How the "no double logging" rule is enforced between the chat handler and `StatusPages`.
