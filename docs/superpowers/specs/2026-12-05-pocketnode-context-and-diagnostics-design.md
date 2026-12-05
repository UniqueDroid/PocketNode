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

## Goals

- A setting **"Kontextgröße" / "Context size"**: 4096, 8192, 16384 or 32768 tokens; default **8192**.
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

## Non-goals

- Per-model context sizes (Jan chose one setting for all).
- Making fixed-context files larger (impossible without re-exporting the model).
- Automatically trimming long histories.
- Reloading the model automatically when the setting changes.

## Approaches considered

- **One global setting with automatic step-down (chosen).** Simple to use; memory failures heal themselves.
- Per-model setting: more control, more UI; Jan declined.
- Always use the model's maximum: risks failed loads and slow first tokens on large models.

## Decisions left to the builder

- Exact wording of the fallback ChatML template, as long as it handles string and list content, a leading system
  message, assistant history and `add_generation_prompt`.
- How the "no double logging" rule is enforced between the chat handler and `StatusPages`.
