<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="branding/pocketnode-logo-dark.svg">
    <img alt="PocketNode" src="branding/pocketnode-logo.svg" height="96">
  </picture>
</h1>

<p align="center"><b>Your AI server, running locally on Android.</b></p>

**PocketNode** turns an Android smartphone into a local, hardware-aware LLM inference server with an OpenAI-compatible HTTP API, foreground service persistence, and GPU acceleration.

Reference device: Pixel 7 Pro (Tensor G2, Mali-G710, 12 GB RAM).

## Status

**Reference models: tuned for Gemma 4 E2B and Qwen3.5 2B, see [Reference models](#reference-models). Before that, stage 10: image input for vision models (Gemma 4 E2B) in the API and in the web chat, on top of the stage 9 web admin at `/admin/`, named API keys and the built-in chat.**

GPU inference on the Pixel 7 Pro works (about 10–12 tokens/s with `gemma-4-E2B-it`). The remaining device checks are in [docs/geraetetest-stufe-2.md](docs/geraetetest-stufe-2.md), [docs/geraetetest-stufe-3.md](docs/geraetetest-stufe-3.md), [docs/geraetetest-stufe-4.md](docs/geraetetest-stufe-4.md), [docs/geraetetest-stufe-5.md](docs/geraetetest-stufe-5.md), [docs/geraetetest-stufe-6.md](docs/geraetetest-stufe-6.md), [docs/geraetetest-stufe-7.md](docs/geraetetest-stufe-7.md), [docs/geraetetest-stufe-8.md](docs/geraetetest-stufe-8.md), [docs/geraetetest-stufe-9.md](docs/geraetetest-stufe-9.md), [docs/geraetetest-stufe-10.md](docs/geraetetest-stufe-10.md) and [docs/geraetetest-referenzmodelle.md](docs/geraetetest-referenzmodelle.md).

| Stage | Content | State |
|---|---|---|
| 1 Foundation | OpenAI-compatible API, auth, queue, streaming, tests, CI | done |
| 2 Engine | LiteRT-LM backend (GPU / CPU), model folder, foreground service, dashboard | done, GPU verified on device |
| 3 Robustness | RAM guard, thermal handling, autostart, idle unload, model download, diagnostics | done, device test open |
| 4 Device profiles | Device profiles, engine optimization (GPU / CPU threads / NPU), export, NPU libraries | done, device test open |
| 5 Server operation | Server mode screen, heat limits with battery temperature, CPU variant with all cores, charge-limit hint | done, device test open |
| 6 Model folder and polish | Model folder on the device storage, reload after a failed optimization, token count for `too_few_tokens`, larger server-mode text, test chat 2048 tokens, notification offers "Start" when stopped | done, device test open |
| 7 Tool calling and load progress | `tools` / `tool_choice` / `tool_calls` in the chat API, test chat tool switch, RAM progress bar while a model loads | done, device test open |
| 8 Performance | Conversation reuse (KV cache) across requests, memory measurement fix, optimizer tries speculative decoding and YNNPACK | done, device test open |
| 9 Web admin | Web admin at `/admin/`, several named API keys, built-in chat with text and PDF attachments | done, device test open |
| 10 Images | Image input (vision) in the API and in the web chat, internet access switch for image links | done, device test open |
| Reference models | LiteRT-LM 0.20.1, optimizer measures code answers and long prompts, side requests keep the chat, tools for Qwen3.5, true context size | done, device test open |
| 11 Web search and tools | Web search and tools in the web chat; decides whether PocketNode may go online | open |
| 12 Embeddings | `/v1/embeddings`, evaluate the LiteRT-LM embedding engine | open |

Design and plans:

- [Design](docs/superpowers/specs/2026-11-27-pocketnode-design.md)
- [Plan for stage 1](docs/superpowers/plans/2026-11-27-pocketnode-stufe-1-fundament.md)
- [Plan for stage 2](docs/superpowers/plans/2026-11-27-pocketnode-stufe-2-engine.md)
- [Plan for stage 3](docs/superpowers/plans/2026-11-29-pocketnode-stufe-3-robustheit.md)
- [Design for stage 4: device profiles](docs/superpowers/specs/2026-11-30-pocketnode-geraeteprofile-design.md)
- [Design for stage 5: dedicated server operation](docs/superpowers/specs/2026-12-01-pocketnode-server-betrieb-design.md)
- [Design for stage 6: model folder and polish](docs/superpowers/specs/2026-12-02-pocketnode-model-folder-design.md)
- [Design for stage 7: tool calling and load progress](docs/superpowers/specs/2026-12-03-pocketnode-tool-calling-design.md)
- [Design for stage 8: performance](docs/superpowers/specs/2026-12-04-pocketnode-performance-design.md)
- [Design for stage 9: web admin, API keys, chat](docs/superpowers/specs/2026-12-04-pocketnode-web-admin-design.md)
- [Design for stage 10: images](docs/superpowers/specs/2026-12-05-pocketnode-images-design.md)
- [Design for the two reference models](docs/superpowers/specs/2026-12-22-pocketnode-reference-models-design.md)

## Reference models

PocketNode is tuned for two models. Take exactly these files; other files of the same model can be slower or fail on the GPU.

| Model | File | Size | Good for |
|---|---|---|---|
| Gemma 4 E2B | [`gemma-4-E2B-it.litertlm`](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm) (version of 2026-12-17) | 2,481,831,936 bytes | long chats, web search, images, tools; ships a drafter for speculative decoding |
| Qwen3.5 2B | [`Qwen3.5-2B_int8_gpu_composite_v0200.litertlm`](https://huggingface.co/litert-community/Qwen3.5-2B/resolve/main/Qwen3.5-2B_int8_gpu_composite_v0200.litertlm) | 2,042,986,496 bytes | short chats and tools; 4096 tokens of context at most, no images |

An older `gemma-4-E2B-it.litertlm` (2,588,147,712 bytes) has the same name: download it again, and measure again afterwards, because profiles belong to a file of a certain size.

## Modules

| Module | Content |
|---|---|
| `:core` | Pure Kotlin/JVM: engine contracts, `EngineManager` (queue, model switching), HTTP API (Ktor CIO), `LiteRtLmBackend`, model folder, `FakeBackend`. No Android classes, so its tests run without the Android SDK. |
| `:app` | Android app: settings, foreground service, overview, models and settings screens. Only built when an Android SDK is present (`ANDROID_HOME` or `local.properties`). |

## On the phone

1. Install the debug APK from the latest CI run (artifact `pocketnode-debug-apk`) on an `arm64-v8a` device with Android 12 or newer.
2. Under **Models**, tap **Download** and paste an `https` link to a `.litertlm` file (a Hugging Face token is only needed for gated models and is not stored). Alternatively copy a model into the app's model folder or import it from a file:
   ```bash
   adb push model.litertlm /sdcard/Android/data/com.pocketnode.server/files/models/
   ```
3. Allow **Nearby devices** when the app asks. On Android 17 this grants local network access; without it, devices on the same network cannot reach the server (connections time out), while clients from routed networks still work.
4. Tap **Start server**, then load a model under **Models**. The overview shows the address, the active accelerator (GPU or CPU) and how many API keys are active. On a fresh install there is no key yet: the overview shows the card "No API key yet – create one", which opens the dialog that creates the first key (see [Web admin and API keys](#web-admin-and-api-keys)).
5. Allow unrestricted battery use when the app asks on the first server start (the overview keeps a reminder while it is missing), and keep the phone on a charger with a charge limit (e.g. 80 %).

The debug APK is signed with a fixed key that is checked into this repository (`app/debug.keystore`). Updates therefore install over the previous version without losing the downloaded models. Because the key is public, anyone could sign an APK that replaces yours: install only builds from this repository, for your own use.

### Model folder

Instead of importing a model (which copies it into the app's folder), you can point PocketNode at a folder on the device storage, for example `/storage/emulated/0/AI-Modelle`. Every `.litertlm` file in it appears on the **Models** screen marked "from folder" and is read in place, without a copy.

1. In **Settings**, under "Model folder", tap "Grant access". This opens the system screen "All files access" for the app. PocketNode needs that permission (`MANAGE_EXTERNAL_STORAGE`) to hand LiteRT-LM a normal file path. It uses it only to list and read `.litertlm` files in the chosen folder. Back in the app, the state updates without a restart.
2. Tap "Choose folder" and pick the folder in the system picker. Only folders on the device storage are accepted: the internal storage (`primary:<folder>` becomes `<external storage>/<folder>`) and SD cards or other volumes (`<volume>:<folder>` becomes `/storage/<volume>/<folder>`). Cloud providers, the Downloads provider and anything else are rejected with a message, and nothing is stored. Only the resulting path is stored, one folder at a time.
3. "Remove" forgets the folder; its models disappear from the list without a server restart.

Rules:

- **Duplicates:** If a file in the model folder has the same model id (file name without the extension) as a model in the app's folder, the app folder's file wins, the folder file is skipped, and the log shows one WARN line per change.
- **No delete:** The app never deletes files in the model folder; the "Delete" button is hidden for folder models. Downloads and imports still go into the app's folder.
- **Folder gone or access revoked:** If the folder is missing, unreadable or the "All files access" permission is revoked, the folder contributes no models and Settings shows the reason. No crash, models in the app's folder keep working and the server keeps running. A model loaded from the folder stays loaded even if its file is deleted or the folder vanishes; it disappears from the list and from `/v1/models`, and a request naming it after another model was loaded gets `404 model_not_found`. Nothing crashes.
- **Everything else works the same:** folder models are selectable, loadable, optimizable (profiles are keyed by file name and size) and listed by `/v1/models`.
- When the Models screen has no model at all, its hint also mentions that a model folder can be set in Settings.

### Web admin and API keys

Since stage 9 the server also serves a web admin on the same port, at `http://<phone-ip>:8080/admin/`. It works in desktop and phone browsers, in German or English (browser language, fallback English).

**Setting up**

1. In the app, open **Settings**, section "Web interface" (German: "Weboberfläche"), and set an **admin password** (at least 8 characters). Without a password the web admin stays off and the sign-in page only says to set one in the app. The same section shows the web admin address with copy and a QR code.
2. Open the address in a browser and sign in. The admin password is separate from API keys: a key sits in plain text in client configs, so whoever copies it does not get admin rights.
3. Changing the password in the app signs out every browser; removing it switches the web admin off.

**Pages:** Overview (status, endpoint, loaded model and model switch, queue, battery, requests today, share of reused conversations, recent requests), Chat, Models (load, unload), API keys, Settings (port, accelerator, context size, model switching on request, CORS, autostart, idle unload, conversation reuse, authentication on or off, restart), Optimization (start, progress, cancel, result table) and Log. Not in the browser: the model folder, the server-mode screen, the admin password, permissions and stopping the server (it would cut the browser off).

**Settings from the browser** behave like the app: a change to the port, accelerator, model switching, CORS or idle unload restarts a running server. The answer goes out first, then the page shows "Server restarting …", waits until the server answers again and, after a port change, moves to the new port on the same host once the old address has been down for about 8 seconds; the browser stays signed in. A port that another program holds is refused before anything is saved: the server does not restart and the page says "Port … is in use – setting not applied." (German: „Port … ist belegt – Einstellung nicht übernommen.“). If another program takes the port in the moment between that check and the restart, the server goes back to the old port (and saves it again), and the page stays there and says "Could not switch to port …" (German: „Port … konnte nicht übernommen werden“). After a port change the chat page starts empty, see **Storage** below.

**API keys**

- Every client gets its own named key (1 to 40 characters, unique ignoring case). A key has the form `pn_` plus 32 hex characters. The list shows name, prefix (`pn_` plus 4 characters), last use, request count and status; a key can be renamed, blocked, unblocked and deleted. A blocked or deleted key gets `401 invalid_api_key` from its next request on; an answer that is already streaming finishes.
- The secret is shown **once**, when the key is created (web page, or the app's keys screen with copy button and QR code). PocketNode stores only a SHA-256 fingerprint and the prefix, never the secret.
- Create and manage keys under **API keys** in the web admin or in the app (Settings, "Manage API keys", or the card on the overview). The app's own test chat uses an internal key that is never listed or stored, so it keeps working with zero keys.
- With zero active keys and authentication on, `/v1` rejects every request. The setting "Disable authentication" still exists and applies to `/v1` only; the web admin always needs the password.
- If the stored key list cannot be read (damaged app data), keys cannot be created or changed; the app and the web admin say so when you try. If that stays after restarting the app, only clearing the app data helps: it resets the keys, but also removes the admin password, the settings and the imported models.

**Upgrading from stage 8:** the old single key becomes the first entry, named "Previous key" (German: „Bisheriger Schlüssel“, in the phone's language at the update; it can be renamed), so Open WebUI and other clients keep working without changes. The plain value is deleted afterwards, so **the old key can no longer be shown** in the app. Copy it from the client that uses it before updating if you still need it, or create a new key for each client and delete "Previous key" when nobody uses it any more.

**Chat:** the **Chat** page tests models without Open WebUI and lets a phone-only setup be used on its own. It offers a chat list (new, rename, delete), model picker, optional system instruction per chat, streamed answers rendered as Markdown with code blocks, a stop button, and per answer the token count, speed and "Conversation reused" when the engine did not read the history again (stage 8).

- **Attachments:** `.txt`, `.md`, `.csv`, `.json`, `.log`, common code files (read as UTF-8) and `.pdf` (text layer through pdf.js, no OCR). Up to 5 files per message, 2 MB each. The text goes into the message as a fenced block with the file name. If the message and attachments clearly exceed the model's context, the page warns before sending.
- **Storage:** chats live only in the browser (`localStorage`), nothing is stored on the phone. If the browser blocks storage, the chat works for the session only and says so. The browser keeps them per address (host and port): after a port change, or when the page is opened under another address (IP instead of Tailscale name), the chat list is empty; the chats are still there under the old address.
- **Titles** come from the first message; the page sends no background requests, so the kept conversation of stage 8 is not displaced.
- If a request fails or the connection breaks, the message stays in the chat marked "not answered" with a button to send it again.
- Requests from the chat appear as "Web chat" in the request list. Images are described under [Images](#images); web search and tools are not part of the chat yet.

**Security**

- **HTTP only.** The connection is not encrypted, so the password and the session cookie cross the network in clear text. At home that is the same trust level as the API itself; from outside the home network open the web admin (and the API) only through [Tailscale](https://tailscale.com/) or a similar VPN. The sign-in page says so.
- **Sign-in:** the password is stored as PBKDF2-HMAC-SHA256 with a random salt. A session is a random 256-bit token in the cookie `pn_admin` (`HttpOnly`, `SameSite=Strict`, path `/admin`), valid 12 hours idle and 7 days at most; it survives a server restart but not an app restart. A session belongs to the password it was created with, so a password change ends every session, including a sign-in that was still being checked at that moment. After 5 wrong passwords from one address that address is locked for 1 minute, doubling with every further failure up to 30 minutes; a correct password does not help during a lock-out, and a success resets the count. More than 30 failures within a minute lock every address until the window passes. Failures are logged as WARN with the address.
- **Requests that change something** need the header `X-PocketNode-Admin: 1`, and an `Origin` header, if present, must match the host; otherwise `403`. Admin routes never get CORS headers, even with the CORS setting on.
- **Response headers:** every `/admin` response carries `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY` and `Referrer-Policy: no-referrer`; answers of `/admin/api` also `Cache-Control: no-store`.
- **Strict content security policy:** the page loads only its own files (`default-src 'self'`, no inline script or style, no external host). Everything from outside (model answers, key names, file names, log lines) is inserted as text; rendered Markdown passes DOMPurify first. The page loads nothing from the internet, and the vendored libraries (marked, DOMPurify, pdf.js) are pinned in `core/src/main/resources/web/admin/vendor/VERSIONS.md` with their licences.

### Continuous operation

- **Heat limits:** The system thermal status and the battery temperature are evaluated together. New requests get `503 too_hot` with `Retry-After: 30` from thermal status `CRITICAL` **or** a battery at 45 °C or more; a running generation finishes. The running generation is aborted from `EMERGENCY` **or** 50 °C. After rejecting, requests are admitted again only when the status is below `CRITICAL` **and** the battery is at 42 °C or less (3 °C gap against flapping); if the battery temperature is unknown, only the status counts. The overview shows the thermal status, the battery temperature and a warning while requests are rejected, also when the server is stopped. The engine optimization also waits (up to 2 minutes) until the status is below `MODERATE` **and** the battery is below 45 °C (an unknown battery temperature does not hold it back). The limits are constants in `core/.../hardware/HeatGuard.kt`.
- **Server mode:** For a phone that only serves, the overview has a "Server mode" button (or the setting "Open server mode when the server runs" opens it once per server run while the app is visible; the boot start itself never opens it, but bringing the app to the foreground while the server runs can open it once). The screen stays on at minimal brightness, shows only a few grey status lines (address, model and accelerator, queue, speed, thermal status and battery temperature) on black, hides the system bars and moves the lines every minute against burn-in (16 sp text, grey). A tap shows "Double-tap to exit" for 5 s; a double tap or back leaves it, and the server keeps running. Because the app is in the foreground with the screen on, the low-latency Wi-Fi lock applies.
- **Charge limit:** While charging at 90 % or more, the overview suggests limiting the charge to 80 % in the system battery settings (button "Battery settings", "Hide" hides the hint for good). Android normally does not let apps read whether a charge limit is already active, so the hint may show even if it is.
- **Notification:** While the server starts or runs, the notification offers "Stop". When the server is stopped (from the app or the notification), the notification says "Stopped" and offers "Start"; tapping it starts the server again, and the notification then shows the real status. After a failed start (for example the port is taken) it offers "Start" (retry) and "Stop", because a failed server still holds the foreground service. The stopped notification can be swiped away.
- **Memory:** Before loading, the app checks that free RAM covers 1.2 × the model file plus 512 MB. Otherwise the request fails with `503 insufficient_memory`, naming both numbers.
- **Autostart:** In **Settings**, "Start after reboot (if it was running)" restarts the server after the phone booted, but only if it was running before. It starts once the phone has been unlocked for the first time.
- **Idle unload:** Optionally frees the model's memory after 15 to 120 minutes without requests. The next request loads it again, which takes a few seconds.
- **Diagnosis:** The fourth tab shows the device profile and the last 200 log entries, with a button to copy both into a bug report. Its "Test model" card sends a question through the app's own API on `127.0.0.1` (API key, streaming; up to 2048 output tokens) and shows the answer live with time to first token and tokens/s. If it works there but not from another device, the problem is the network, not the server.
- **GPU fallback:** The overview shows a clear notice when the GPU was requested but the model runs on the CPU. The reason is in logcat under the tag `PocketNode`.
- **Wi-Fi with the screen off:** The app holds a low-latency Wi-Fi lock, but Android only honours it while the screen is on and the app is in the foreground. With the screen off, Wi-Fi power saving adds a few hundred milliseconds to the first response. For the lowest latency, run the phone with the screen on, ideally in server mode.

### Troubleshooting: clients on the same network time out

Android 17 blocks local network traffic, including incoming connections, for apps targeting API 37 unless the app holds `ACCESS_LOCAL_NETWORK` (permission group "Nearby devices"). The symptom is very specific: `ping` works and clients in other subnets get answers, but clients in the phone's own subnet time out without even a TCP ACK. The overview shows a warning while the permission is missing. For a quick check without the permission:

```bash
adb shell am compat disable RESTRICT_LOCAL_NETWORK com.pocketnode.server
```

Then restart the app.

### Context size and loading anyway

- **Context size** (German: „Kontextgröße“, app Settings and web admin Settings): 4096, 8192, 16384 (default), 32768, 65536 or 131072 tokens. It applies the next time a model is loaded, not to a model that is already loaded. More context needs more memory and makes the first answer slower on long chats. If a model does not start with the chosen size on the chosen accelerator, PocketNode tries the next smaller size and logs a WARN for each step; the line "Model '…' loaded on …" names the size that was reached. The web admin overview shows the size of the loaded model; the app shows it only in the log line.
- **Known limit, fixed context:** Some model files fix their context when they are built (for example `ekv4096` in the file name). The setting cannot change them; the overview shows e.g. "4096 · fixed by the model" (German: „fest im Modell“). A longer chat gets `400 context_length_exceeded`. Use a model file with a dynamic context, or a larger `ekv` variant, if you need more. Qwen3.5 files claim a dynamic context but stop at 4096 tokens, so PocketNode treats them as fixed. If another model turns out to take less than it was started with, PocketNode shows and uses the smaller size after the first request that was too long.
- **Chat template fallback:** If a model's own chat template is rejected by the runtime (e.g. Qwen2.5-Coder), PocketNode logs one WARN and uses a built-in ChatML template until the model is unloaded.
- **Load anyway:** The memory check refuses a model that does not fit into free memory (`503 insufficient_memory`; the message names the needed and the free MB). The Models screen then offers **Load anyway** (German: „Trotzdem laden“), in the app and in the web admin; it skips the check once and can fail if memory really runs out. PocketNode remembers the memory a model took per context size (DataStore key `measured_memory`), so the next check uses the measured value and the button is usually not needed.
- **Failed requests:** Every failed chat request writes one log line, "Request failed at <path>: <code> (model …)", at WARN for 4xx and ERROR for 5xx. The log details show the full cause chain, and "Recent requests" shows the code (`error · context_length_exceeded`).

## Device profiles

A device profile tells PocketNode which compute unit (CPU, GPU or NPU), how many CPU threads and which memory factor work best on a device. The overview shows which profile applies ("bundled", "measured on …", "none", or the progress of a running optimization).

**Which profile applies**, in this order:

1. Measured on this device, entry for exactly this model.
2. Measured on this device, device default (derived from all measured models).
3. Bundled profile for this device model (manufacturer + `Build.MODEL`).
4. Bundled profile for the same SoC.
5. No profile: GPU, CPU as fallback; threads from the core count; memory factor 1.2.

The setting **Accelerator** in the settings keeps working: "Automatic" follows the profile, "GPU" and "CPU" override the compute unit but keep the profile's threads and memory factor.

**Engine optimization** measures what is possible on the device (CPU thread variants: the recommended count, the fast cores and all cores, each at most 8 and without duplicates, so 4 and 8 on the Pixel 7 Pro; GPU if an OpenCL library exists, NPU if its libraries were added), one candidate after the other, with fixed prompts: about 256 tokens with a prose answer, a code answer, and a prompt of about 1100 tokens for the reading speed. The winner is the setting that answers a typical agent request fastest: reading 1500 prompt tokens plus writing 300 answer tokens (prefill and decode both count, and prose and code count half each; Open WebUI sends long system prompts, history and tool descriptions). An NPU within 10 % of the best wins anyway because it draws less power and stays cooler. The Diagnosis tab shows the typical-request time per candidate. A candidate that fails because the run produced too few tokens shows how many it produced, e.g. "too few tokens for a measurement (produced: 1)". The result is stored as the measured profile and applied on every later start.

- **Automatic:** On a device without any profile, the optimization runs the first time the server starts with a model installed (for the selected or first model), or the first time you tap "Load" on a model in the app. A model loaded implicitly by an API request does not start it. Until it finishes, the API answers `503 optimizing` with `Retry-After: 30`, and `/health` reports `status: unavailable`. Afterwards the winner is loaded. If a run that was started with "load the winner" ends without a winner (the device got too warm, the run was cancelled or every candidate failed), the model is loaded again with its normal profile or default settings instead of leaving the server without a model; if that reload fails, it is only logged.
- **Retries:** If the device got too warm or the app was killed mid-measurement, the next start tries again, at most 3 attempts in total. After a cancel by the user or when every candidate failed, nothing runs automatically any more; start it by hand. A restart or stop caused by the app itself does not count.
- **By hand:** Diagnosis, card "Engine optimization": start, cancel, results table. "Export profile" opens the Android share sheet with the JSON file (only with a measured profile). The server may be stopped meanwhile; starting the server then waits and happens by itself once the run ends. With the server stopped, stay in the app while it measures: if the app goes to the background, the run is cancelled without saving anything (without the server's foreground service Android could freeze it mid-measurement).
- **Engine options (refinement):** after the winner is known, the optimizer measures it again with **speculative decoding**, always on and in adaptive mode (only works with a model that ships an MTP drafter; otherwise one row shows "not available") and, if the winner is a CPU candidate, with **YNNPACK**. An option is kept only if the typical request gets at least 5 % faster. The Diagnosis table lists these runs as extra rows (for example "CPU · threads: 8 + speculative decoding") and the result line names the kept options ("Speculative decoding on", "YNNPACK on"). The kept options are stored in the profile and applied whenever the model loads. If an option fails or is unsupported, nothing changes: the model keeps loading with the plain winner. If the device stays too warm for the extra runs, the refinement is skipped and the card says "Engine options not tested – device too warm"; measure again later. If the model was measured with another LiteRT-LM version than the one running, its stored options are not applied (one WARN in the log) until you measure again.
- **Memory column:** the memory shown per candidate is the growth of the app's memory against a settled reading taken before the load, as the larger of the value after loading and after the measured run. It is never negative (earlier versions could show "0 MB" for CPU candidates).
- **Re-measure hint:** The card suggests measuring again when the profile was measured with another LiteRT-LM version, or when the NPU libraries changed since the last successful measurement.

The profile contains no serial number, IP address, API key or file paths.

### Contributing a device profile

1. In the app, open **Diagnosis** and run the optimization ("Start optimization") until it is done.
2. Tap "Export profile" and save the file.
3. Put it into [`profiles/`](profiles/) as `<manufacturer>-<model>.json` (lowercase, hyphens) and open a pull request.

Details and the file format are in [profiles/README.md](profiles/README.md). The next version then knows your device from the first start.

### NPU libraries

The NPU paths of LiteRT-LM need vendor libraries (for example Qualcomm's dispatch library and QNN runtime, MediaTek NeuroPilot, Google's Tensor dispatch library for the Tensor G5), plus a model compiled for exactly that SoC. PocketNode does not ship them. You get them from the chip vendor's SDK or the LiteRT NPU runtime.

In **Diagnosis**, card "NPU libraries", add `.so` files or a ZIP. Only `arm64-v8a` ELF files are accepted, and a ZIP with unsafe paths (such as `../`) is rejected as a whole. The files are copied into the app's private storage (`files/npu/`); the card lists each with size and SHA-256 and offers "Remove all". The libraries apply from the next server start. Adding libraries never starts a measurement; run the optimization by hand afterwards.

**Security:** NPU libraries run with all permissions of the app, including access to the API key. Use only files from the chip vendor's SDK. The app shows this warning once before the first add.

**Known limit:** Qualcomm's NPU loads part of its code on the signal processor via its own search path (`ADSP_LIBRARY_PATH`). Whether that works from app storage is untested. PocketNode points the path to `files/npu`; if it still fails, the result is an honest "failed" (or "not available") in the NPU candidate's row of the results table, not a crash.

## Try it on a desktop

Requires JDK 17 or newer for the fake backend, JDK 25 for a real model.

```bash
POCKETNODE_API_KEY=dev ./gradlew :core:run
```

`POCKETNODE_PORT` changes the port (default 8080). Without `POCKETNODE_API_KEY` a random key is generated and printed (with the variable, that key is stored as "Dev"). Without `POCKETNODE_MODELS_DIR` the server uses the fake backend. The web admin runs too, at `http://127.0.0.1:8080/admin/`: sign in with `POCKETNODE_ADMIN_PASSWORD`, or with the random password that is printed at start. Keys and settings live in memory only. With `POCKETNODE_DEV_ECHO=1` the fake engine answers with the last user message instead of a fixed text, which helps to try Markdown and HTML in the web chat.

```bash
curl -s localhost:8080/health

curl -s localhost:8080/v1/models -H "Authorization: Bearer dev"

curl -sN localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer dev" \
  -H "Content-Type: application/json" \
  -d '{"model":"fake-small","stream":true,"messages":[{"role":"user","content":"Hi"}]}'
```

The fake backend always answers `Hello from PocketNode.` It exists to verify clients such as Open WebUI against the API before a real model is involved.

## Run a real model on a desktop

The desktop run can also use the real LiteRT-LM engine on the CPU. LiteRT-LM 0.20.1 is compiled for Java 25, so this needs **JDK 25**.

```bash
mkdir -p ~/pocketnode-models
# Any .litertlm model, e.g. from https://huggingface.co/litert-community
curl -L -o ~/pocketnode-models/granite-350m.litertlm \
  https://huggingface.co/litert-community/granite-4.0-350m-litert-lm/resolve/main/granite-4.0-350m_q8_ekv1280.litertlm

POCKETNODE_MODELS_DIR=~/pocketnode-models POCKETNODE_API_KEY=dev ./gradlew :core:run
```

Every non-empty `.litertlm` file in the folder is a model; its id is the file name without the extension. Files added or removed while the server runs show up on the next request. The desktop run binds to `127.0.0.1` unless `POCKETNODE_HOST` is set.

Tests against a real model run when `POCKETNODE_TEST_MODEL` points at a `.litertlm` file:

```bash
POCKETNODE_TEST_MODEL=~/pocketnode-models/granite-350m.litertlm ./gradlew :core:test
```

## API

| Endpoint | Auth | Behaviour |
|---|---|---|
| `GET /health` | no | Status (`ok`, `loading`, `no_model`, `unavailable`), loaded model, active accelerator, queue length, `thermal` level, `battery_c` (battery temperature in °C, omitted when unknown), `heat` (`admit`, `reject_new`, `abort_running`: what the heat guard currently does with requests), `profile` (`bundled`, `measured`, `none`, `optimizing`) |
| `GET /v1/models` | Bearer | All installed models; models that can read images carry the extra field `capabilities: ["vision"]` (omitted for the others) |
| `POST /v1/chat/completions` | Bearer | JSON response, or an SSE stream with `"stream": true` |

Supported request fields: `model`, `messages` (roles `system`/`developer`, `user`, `assistant`, `tool`; text, plus images in `user` messages, see [Images](#images); the last message must be from `user` or `tool`), `stream`, `max_tokens`, `max_completion_tokens`, `temperature`, `top_p`, `top_k`, `stop`, `stream_options.include_usage`, `tools`, `tool_choice`, `parallel_tool_calls`. Unknown fields are ignored.

One generation runs at a time, up to four more wait in a queue. A request for another installed model switches the model. When a streaming client disconnects, the generation stops.

### Tool calling

`tools` (type `function`: `name`, `description`, `parameters` as a JSON schema object) and `tool_choice` (`auto`, `none`, `required`, or `{"type":"function","function":{"name":"…"}}`) are accepted. `parallel_tool_calls` is accepted and ignored. PocketNode never executes tools and never goes online: the model decides, PocketNode returns the calls, the client runs them and sends the results back.

- **Calls:** when the model calls tools, the answer has `message.tool_calls` (`id` of the form `call_` plus 24 letters and digits, `type` `function`, `function.name`, `function.arguments` as a JSON string holding an object) and `finish_reason` `tool_calls`. `content` is `null` unless the model wrote text before the calls. With `"stream": true` the calls come in one chunk with `delta.tool_calls` (each with `index`), followed by a chunk with `finish_reason` `tool_calls`.
- **Results:** send the assistant message with its `tool_calls` (content may be `null`) and one `tool` message per call (`tool_call_id`, `content`). Consecutive tool messages are handled as one set of results. A `tool_call_id` must match a call in an earlier assistant message.
- **`tool_choice`:** `none` sends no tools to the model, so it answers in text. A named function must be listed in `tools`.
- **Qwen3.5:** its model files ignore tools, so PocketNode describes them in the system message in Qwen's own format and turns the calls in the answer into `tool_calls`. A call that is incomplete or names an unknown tool is passed on as text with one WARN. `required` and a named function are only asked for in words. The model sometimes calls a tool although it does not need one.
- **Models without tool support:** if the engine rejects the tools, the request is answered as text, with one WARN line in the log naming the model, and no error. Some chat templates silently ignore tools instead; then there is no WARN and the model simply answers in text. With `tool_choice` `required` or a named function, the answer also falls back to plain text if the engine rejects the tools. If a tool call breaks after text was already streamed, the answer ends gracefully with a WARN. Some small models (for example `granite-350m`) write tool calls as plain text instead; that is the model's behaviour, not a PocketNode error.

```bash
curl -s http://<IP>:8080/v1/chat/completions \
  -H "Authorization: Bearer <API-KEY>" -H 'Content-Type: application/json' \
  -d '{"model":"<model-id>","messages":[{"role":"user","content":"What is the weather in Berlin?"}],
       "tools":[{"type":"function","function":{"name":"get_weather","description":"Current weather for a city",
       "parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}}]}'
```

**Open WebUI:** the default function-calling mode "Native" now works with tool-capable models (for example Gemma 4 E2B/E4B, Qwen3.5 and Qwen3 4B Instruct), including web search. Open WebUI runs the search and sends the result back; PocketNode itself stays offline. The "Legacy" mode (Open WebUI injects the results into the prompt) still works too.

**Test chat:** in the Diagnosis tab the switch "Test tool" offers the model one sample tool, `get_current_time`. If the model calls it, the app answers with the device time (one round trip at most) and shows "Tool called: get_current_time" above the final answer.

**Load progress:** while a model loads, the Models screen (row of that model) and the overview show a bar with "RAM 2.1 / 4.9 GB": the growth of the app's memory since the load started against the expected requirement. It is not shown for the candidate loads of an engine optimization.

### Images

Since stage 10 models that can read images (for example `gemma-4-E2B-it`) accept them in the API and in the web chat: describe a photo, read the text of a screenshot, explain a diagram.

**In the API:** a `user` message may contain OpenAI content parts `{"type":"image_url","image_url":{"url":"…"}}` next to `{"type":"text",…}` parts. `url` is either a `data:image/…;base64,…` URL or an `http(s)` link that PocketNode downloads. `detail` is accepted and ignored. Images in `system`, `assistant` or `tool` messages are refused (`image_not_allowed_here`). The images of a message go to the model before its text.

```bash
curl -s localhost:8080/v1/chat/completions -H "Authorization: Bearer dev" -H "Content-Type: application/json" -d '{
  "model":"gemma-4-E2B-it",
  "messages":[{"role":"user","content":[
    {"type":"text","text":"What is in this picture?"},
    {"type":"image_url","image_url":{"url":"https://example.com/photo.jpg"}}]}]}'
```

**Limits** (a request that breaks one gets `400` in the usual error format):

| Limit | Value | Code |
|---|---|---|
| Images per request, **earlier messages included** | 4 | `too_many_images` (the message says how many there were) |
| Size per image after base64 decoding or download | 10 MB | `image_too_large` |
| Formats, recognised by the first bytes, not by the declared type | JPEG, PNG, WebP, GIF (first frame) | `unsupported_image` |
| Download time per request | 15 s in total | `image_download_failed` |
| Redirects | 3, only to `http`/`https` | `image_download_failed` |
| Request body of `/v1/chat/completions` (and the web chat) | 56 MiB (other routes: 4 MiB) | `413 request_too_large` |

At most 2 requests download images at the same time and at most 2 large chat bodies are read at the same time; further ones wait their turn. Other clients are never held up by a slow download, because the images are fetched before the request enters the queue. PocketNode does not resize images for the model: LiteRT-LM scales them itself (about 280 tokens per image).

**Internet access:** image links are downloaded by PocketNode, so the setting **Internet access** (German: „Internetzugriff“, app Settings and web admin Settings, default **on**) applies. Switched off, links get `400 internet_disabled` and only `data:` images work. The change takes effect on the next request, without a restart. Links into the home network are allowed, and plain `http://` links work too (for example `http://192.168.1.20/cam.jpg`). PocketNode downloads only what a request names and never returns downloaded content other than as the image the model reads. Web search (stage 11) will use the same switch.

**Which models can see:** the capability is read from the model file. The vision backend is started only for models that have a vision encoder, with the same accelerator as the model (CPU or GPU; CPU when the model runs on the NPU). Models without one (`Qwen`, `DeepSeek`, `granite`) answer an image request with `400 images_not_supported` ("This model cannot read images") before anything is downloaded or loaded. The app (Models screen, only while the server runs) and the web admin (Models page, chat model picker) mark such models "Images" (German: „Bilder“). If the vision backend cannot start, the model loads text-only and logs a WARN; if vision fails while running, the model counts as text-only until it is loaded again. The very first load of a vision model builds an engine cache and can take long once (100 s on a development PC); later loads are quick. On the development PC the first image mapped about 1 GB more memory, and the manifest sets `android:largeHeap` because a request with four large images is big.

**Open WebUI:** enable "Vision" for the model in the model's settings in Open WebUI; then it offers image upload. Open WebUI sends the earlier images again with every turn, so the limit of 4 counts them: when it is reached, start a new chat. The kept conversation (stage 8) still applies when the images in the history are unchanged.

**Web chat:** add images with the image button, by drag and drop or by pasting (only a clipboard that holds nothing but an image; a copied web page pastes as text). Chips show the images before sending, the history shows thumbnails. Every image is scaled in the browser to at most 1600 px on the long side and encoded again, which applies the camera's EXIF orientation and removes metadata such as the location. The pictures are stored in the browser's IndexedDB (per browser and per address, like the chats; the chat keeps only a SHA-256 hash), so the history is resent byte for byte. If IndexedDB is not available (for example over plain HTTP in some browsers), images can still be sent in that session, with a notice. A dialog appears when a message would exceed 4 images including the history. With a text-only model selected the chat shows a hint and does not send images. Every code block in an answer has a "Copy" button that copies the plain text of the block.

### Conversation reuse

Chat clients such as Open WebUI re-send the whole history with every message. By default PocketNode keeps the LiteRT-LM conversation of the last request in memory (one at most, plus one for a running side request, see Open WebUI below) and, when the next request continues it, sends only the new message: the history is not read again, so the time to the first token no longer grows with the length of the chat. `usage.prompt_tokens` still counts the full prompt (kept history plus new message).

- **When it applies:** the request must use the same model and engine options, system instruction, tools, sampling settings (`top_k`, `top_p`, `temperature`), seed (only if one was requested explicitly) and output limit, and its history must equal what the model last produced, message by message (same roles; text compared after trimming; tool calls by name and arguments, ids ignored; tool results by name and value). The new last message must be a user message or a group of tool results. Anything else starts a fresh conversation, which is always correct, only slower.
- **When nothing is kept:** after a cancelled request, an answer cut by `max_tokens` or a stop sequence, or an error, the conversation is discarded, so the next request starts fresh. The same applies to an answer whose reasoning the engine put into a separate channel (a chat template that thinks by default): the client never receives that part and cannot send it back, so the kept conversation would hold more than the history says. It is also dropped on model unload (including idle unload), model switch, option change, an engine optimization and when the kept history plus the new message plus the request's output limit would not fit into the context.
- **Output limit and context:** the context check reserves room for the whole answer, so a large `max_tokens` (close to the context size) makes every follow-up start fresh as `context full`, even with a short chat. The log line shows the numbers (`context full: 900 kept + ~20 new + 3500 max output tokens > 4096 context tokens`); a smaller `max_tokens`, or none, keeps the reuse.
- **Setting:** Settings, "Reuse conversation" (default on). Switching it off takes effect for the next request without restarting the server and gives the old behaviour (a fresh conversation per request).
- **Log:** every request writes one INFO line: `Conversation reused: N history tokens not read again`, or `Conversation started fresh (reason)` with the reason (`first request`, `reuse switched off`, `settings differ`, `history differs`, `context full: …` with the numbers, `token count unknown`, `previous request did not finish`, `previous answer had hidden reasoning`, `reuse not supported by this model`, `kept conversation closed for a side request`). Side requests write `Conversation started separately (side request)`.
- **Engine refuses reuse:** if the engine refuses to continue a kept conversation before any output (seen with `granite-350m`, whose prefill needs 1024 free context entries), PocketNode writes one WARN (`conversation reuse refused by the engine … reading the full history again`) and answers from a fresh conversation, so the client sees no error. It then keeps no conversations for that model until it is loaded again; later requests start fresh right away with the reason `reuse not supported by this model`, without a second attempt or WARN.
- **Open WebUI:** after each answer it sends background requests (chat title, tags, follow-up suggestions) to the same model. PocketNode recognises them (one user message starting with `### Task:`) and answers them in a conversation of their own, so the chat stays kept. If the engine has no memory for a second conversation, the chat is closed, one WARN is logged and the next turn starts fresh; then switch off title, tag and follow-up generation (Admin Panel, Settings, Interface). **Do not pick a second PocketNode model as the task model:** PocketNode holds one model at a time, so every turn would switch models twice (two loads per turn) and the kept conversation would be dropped anyway.
- **Reasoning as plain text:** models that write their reasoning as `<think>…</think>` into the answer text (for example Qwen) get it back from Open WebUI without that block, which Open WebUI shows separately and leaves out of the history. The history then differs from what the model produced, so every turn starts fresh (`history differs`). That is expected: reuse only happens when the history is exactly what the model produced.

### Errors

All errors use the OpenAI format `{"error": {"message", "type", "code"}}`.

| Status | `code` | Meaning |
|---|---|---|
| 400 | `invalid_json`, `messages_required`, `last_message_must_be_user`, `unsupported_role`, `unsupported_content`, `unsupported_parameter`, `invalid_max_tokens`, `invalid_stop`, `invalid_sampling`, `model_not_loaded`, `context_length_exceeded` | Invalid request |
| 400 | `invalid_tool`, `invalid_tool_choice`, `invalid_tool_call_id`, `invalid_tool_call` | Invalid `tools` entry (type, name, `parameters`), unknown function in `tool_choice`, `tool` message without a matching call, or tool-call `arguments` that are not a JSON object |
| 401 | `invalid_api_key` | API key missing, wrong, blocked or deleted |
| 404 | `model_not_found`, `not_found` | Model not installed, or unknown endpoint |
| 405 | `method_not_allowed` | Wrong HTTP method |
| 400 | `too_many_images`, `image_too_large`, `unsupported_image`, `image_download_failed`, `images_not_supported`, `internet_disabled`, `image_not_allowed_here` | Image problems, see [Images](#images) |
| 413 | `request_too_large` | Body larger than 4 MiB (chat completions: 56 MiB) |
| 429 | `queue_full` | Queue is full, see `Retry-After` |
| 500 | `internal_error` | Unexpected error, details only in the log |
| 503 | `no_model`, `model_load_failed`, `unavailable` | No model, loading failed, or the device refuses requests (see `Retry-After`) |
| 503 | `too_hot` | The device is too hot, retry after `Retry-After` seconds |
| 503 | `insufficient_memory` | Not enough free RAM to load the model |
| 503 | `optimizing` | An engine optimization is running, retry after `Retry-After` seconds (30) |

When a stop sequence cuts the output, `usage` is omitted. A failure after a stream has started is sent as an event `data: {"error": …}`; the stream then ends without `[DONE]`.

## Build and test

```bash
./gradlew :core:test                 # no Android SDK needed
./gradlew :app:testDebugUnitTest     # needs the Android SDK (API 37)
./gradlew :app:assembleDebug
```

CI runs the tests, lint and the APK build on every push to `main` and on pull requests, and stores the debug APK as an artifact.

## NPU on the Tensor G2

Google's official NPU path (Tensor SDK, LiteRT-LM NPU models) only covers Tensor G5 and G6. On the Pixel 7 Pro, chat models therefore run on the GPU with the CPU as fallback. Stage 4 replaces the originally planned NPU probe: the app measures what the device can do and stores it as a profile; devices with an NPU can add the vendor libraries themselves (see [NPU libraries](#npu-libraries)). Design: [device profiles](docs/superpowers/specs/2026-11-30-pocketnode-geraeteprofile-design.md).

## License

MIT
