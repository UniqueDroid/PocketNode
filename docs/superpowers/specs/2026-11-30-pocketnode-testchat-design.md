# PocketNode – Test chat in the Diagnosis tab

Short design for a small change. Basis: [main design](2026-11-27-pocketnode-design.md).

## Purpose

Jan wants to check models and the server directly on the Pixel, without a second device, curl or Open WebUI: during the device test, when debugging and for diagnosis. **[Jan]**

- **Goal:** Ask a question, see the answer live, read measured values. If the test chat works but a client on Wi-Fi does not, the problem is in the network and not in the server.
- **Non-goal:** A chat for everyday use. No history, no saved conversations, no formatting (Markdown). The app stays a server. **[Jan]**
- **Anti-goal:** A second path to the engine that behaves differently from the API. The test must show exactly what a real client gets.

## Approaches

| | Option | Trade-off |
|---|---|---|
| A | Directly to the `EngineManager` | Little code, pure model performance; but does not test API key, JSON and streaming |
| **B** | **Through the app's own API on `127.0.0.1`** | Behaves like a real client; a bit more code, server must be running |

**Chosen: B.** **[Jan]** A is dropped because errors in the API layer would go undetected.

## Behaviour

- **Place:** Card "Test model" in the Diagnosis tab, above the log. **[Jan]**
- **Operation:** One input field, "Send", and "Stop" during the answer. The answer appears token by token. Each question stands on its own (no history).
- **Request:** `POST http://127.0.0.1:<port>/v1/chat/completions` with `stream: true`, `stream_options.include_usage: true`, `max_tokens: 512`, without `model` (the server takes the selected or loaded model). Header `Authorization: Bearer <API key>` from the settings, omitted when authentication is turned off.
- **Measured values below the answer:** HTTP status, model (from the response), time to first token, total time, answer tokens (from `usage`), tokens/s for generation (tokens ÷ time from the first token).
- **Stop:** Aborts the connection. The server then ends the generation as it does for any client that hangs up.
- **Errors:**
  - Server not running or no connection → "Server is not running. Start it on the overview."
  - OpenAI error (status ≠ 200 or error event in the stream) → code and message, e.g. `too_hot`, `no_model`, `insufficient_memory`.
- **Log:** Every test writes one line to the log: status, tokens, tokens/s or the error code.

## Fixed by the design (my decisions)

- No new package: `HttpURLConnection` on `Dispatchers.IO`, reading SSE lines ourselves. The core (`:core`) stays unchanged.
- A `TestChatClient` in the app delivers the answer as a `Flow` of events (text, measured values, error). A dedicated `DiagnosisViewModel` holds the state so that a running answer survives a tab switch.
- The client is tested against a real PocketNode server with `FakeBackend` in the JVM test, as in the `ServerController` tests.
- `max_tokens` fixed at 512. Long answers are not needed for a test and would heat the device up unnecessarily.

## Left to the implementer

Layout of the card, texts within the existing strings, name of the event classes.
