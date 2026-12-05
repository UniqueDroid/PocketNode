# PocketNode – Design

As of: 2026-11-27 · Status: draft for approval by Jan
Basis: `pocketnode_projektdokumentation.md` (template) plus research on the Pixel 7 Pro

Markers in this document:
**[Jan]** = specified or confirmed by Jan · **[Proposal]** = my decision, please check while reading

---

## 1. Intent

PocketNode turns an Android smartphone into an always-on AI server in the home network. Clients such as Open WebUI, Home Assistant, Continue or custom scripts talk to the phone through an OpenAI-compatible HTTP API, on the LAN or via Tailscale. **[Jan]**

The reference device is a **Pixel 7 Pro** (Tensor G2, Mali-G710, 12 GB RAM). **[Jan]**

The project documentation is a template, not a fixed blueprint: work out the ideas, bring in improvements. **[Jan]**

## 2. Goals, non-goals, anti-goals

### Goals

1. OpenAI-compatible API: `/v1/models`, `/v1/chat/completions` (with and without streaming), `/health`.
2. Continuous operation on the charging cable that survives Doze, Wi-Fi power saving and reboots.
3. Chat models compute on the GPU, the CPU is the fallback. **[Jan]**
4. Access only with an API key.
5. The server stays stable: no crash from models that are too large, no overheating, no unprotected parallel access to the engine.
6. A built-in NPU test clarifies whether the device's NPU is reachable without root. If so, it later takes over side tasks such as embeddings. **[Jan]**
7. The backend interface stays open for further engines and for the official NPU support of newer Pixels.

### Non-goals (first version)

- MLC-LLM or llama.cpp backend
- NPU access via root or reverse engineering
- Chat models on the NPU
- Image and audio input, tool calling
- TLS in the app (use Tailscale or a reverse proxy for that)
- Several models in memory at the same time
- Publication in the Play Store (installation by sideload)

### Anti-goals

These things would make PocketNode a failure even if it runs technically:

- The server reports "GPU" but silently computes on the CPU.
- The server is openly reachable in the network without any action by the user.
- The phone overheats in continuous operation or the battery visibly suffers.
- Clients hang without an error message because a request got lost internally.

## 3. Constraints

| Item | Decision |
|---|---|
| Device | Pixel 7 Pro, Tensor G2 (2× Cortex-X1, 2× A78, 4× A55), Mali-G710 MP7, 12 GB RAM |
| ABI | `arm64-v8a` only |
| Package name | `com.pocketnode.server` **[Jan, template]** |
| Language, UI | Kotlin, Jetpack Compose **[Jan, template]** |
| HTTP server | Ktor (CIO) **[Jan, template]** |
| Engine | Google LiteRT-LM, models in `.litertlm` format **[Jan]** |
| minSdk | 31 instead of 29 **[Proposal]**: `Build.SOC_MODEL` and the thermal API are then usable without special cases, and the target device is far above it |
| Model size | realistically 1 to 4 billion parameters, quantized |
| Versions | All dependencies are pinned (version catalog). No `latest.release`. |

### Findings from the research

- **Official NPU support is missing.** The Google Tensor SDK and the NPU models for LiteRT-LM exist only for Tensor G5 and G6. The EdgeTPU system service rejects third-party apps without approval.
- **NNAPI is the only way without root.** The API has been marked deprecated since Android 15, but the driver interface underneath is still supported. Whether a normal app reaches the `google-edgetpu` accelerator on the G2 is not documented and will be measured (section 9).
- **The NPU brings nothing for text generation.** A community project measured on a rooted Pixel 7: one transformer block ran about 15 % slower on the NPU than on the CPU, because text generation is bound by memory bandwidth. The NPU is strong with small, fixed-quantized models (int8, per-tensor quantization).
- **GPU access needs manifest entries:** `libvndksupport.so`, `libOpenCL.so` and, on Pixel devices, `libOpenCL-pixel.so`.

Sources:
- https://ai.google.dev/edge/litert-lm/android
- https://ai.google.dev/edge/litert/next/litert_lm_npu
- https://ai.google.dev/edge/litert/next/tensor-sdk
- https://github.com/google-ai-edge/LiteRT/issues/11251
- https://developer.android.com/ndk/guides/neuralnetworks/migration-guide
- https://github.com/qbnasasn/Google-Tensor-Chips

## 4. Options considered

### Engine

| Option | Description | Assessment |
|---|---|---|
| **A: LiteRT-LM only, built cleanly** | GPU via OpenCL, CPU via XNNPACK, open backend interface | **Chosen [Jan].** Fastest working path on the Mali GPU, least effort. Downside: only `.litertlm` models. |
| B: llama.cpp | Almost all GGUF models | Rejected: on Mali practically CPU only, contradicts the core of the template. |
| C: LiteRT-LM and MLC LLM from the start | Two GPU backends | Rejected for version 1: MLC needs libraries precompiled per model. Stays on the roadmap. |

### NPU

| Option | Assessment |
|---|---|
| Official Tensor SDK | Not available on the G2. |
| **NNAPI test in the app, NPU for side tasks** | **Chosen [Jan].** No root, manageable effort, gives a reliable answer for the device. |
| Root and reverse engineering | Rejected: depends on Frida and a foreign process, slower than the CPU, breaks with updates. |
| AICore / Gemini Nano | Rejected: no custom models. |

## 5. Architecture

```text
Clients (Open WebUI, Home Assistant, Continue, scripts)
        │  HTTP, OpenAI-compatible, bearer token
        ▼
┌──────────────────────────── PocketNode ────────────────────────────┐
│ api        Ktor routes, DTOs, SSE, auth, error format              │
│   │                                                                │
│ engine     EngineManager: queue, model switching, cancellation     │
│   │          └─ InferenceBackend ◄─ LiteRtLmBackend (GPU / CPU)    │
│   │                              ◄─ FakeBackend (tests)            │
│ models     ModelRepository: folder, import, download               │
│ hardware   HardwareProfiler, MemoryGuard, ThermalMonitor, NpuProbe │
│ service    Foreground service, locks, notification, autostart      │
│ settings   DataStore: port, API key, model, accelerator            │
│ ui         Compose: overview, models, settings, diagnosis          │
└────────────────────────────────────────────────────────────────────┘
```

Two Gradle modules **[Proposal]**: `:core` is pure Kotlin without Android classes and contains `api`, the engine contracts including `EngineManager`, and the rules from `hardware` (RAM check, thermal levels). `:app` contains everything that needs Android. This way the tests of `:core` run without the Android SDK, locally as well as in CI.

Addendum stage 2: `LiteRtLmBackend` also lives in `:core`. It is compiled against `litertlm-jvm`, the app brings `litertlm-android`; both have the same public API (checked with 0.20.0). This way the backend also runs on the desktop and can be tested there with a real model. LiteRT-LM 0.20.0 is compiled for Java 25, so the desktop run needs JDK 25.

The state lives in an app-wide container instead of a static variable in the service as in the template. Service and UI read the same `StateFlow` with the server status.

### Backend interface

```kotlin
enum class Accelerator { CPU, GPU, NPU }

data class LoadedModel(val id: String, val accelerator: Accelerator, val contextTokens: Int)

interface InferenceBackend {
    val name: String
    val supported: Set<Accelerator>
    suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int): LoadedModel
    fun generate(request: GenerationRequest): Flow<GenerationEvent>   // token, end, usage
    suspend fun unload()
}
```

- Every generation through the `EngineManager` begins with `GenerationEvent.Started(model)`. The model name of the response comes from it.
- There is only the streaming path. The non-streamed response collects the same flow. This removes the duplicated code of the template.
- `load` returns which accelerator is **actually** active. If the GPU fails, the backend loads on the CPU and reports that. UI, notification and `/health` show the real value.
- `Accelerator.NPU` exists from the start, but `LiteRtLmBackend` does not offer it on the G2.

### Improvements over the template

| Template | Design |
|---|---|
| Messages are glued into `USER: …` text | System prompt, history and last message are passed to LiteRT-LM separately so that the model's chat template applies |
| `max_tokens` is ignored | is enforced, `finish_reason` is then `length` |
| No queue | One generation at a time, bounded queue |
| No cancellation | If the client disconnects, the generation stops |
| Open on `0.0.0.0` | Bearer token mandatory |
| Model path and port come via intent | Configuration lives in the DataStore. A service restarted by the system finds it again. |
| IP from the first network interface | IP of the active Wi-Fi via `ConnectivityManager`, plus the Tailscale address |
| Threads flat by core count | Fast cores are detected via the maximum frequency in `/sys` |
| No subtype for `specialUse` | Manifest property for the service subtype added |
| Notification permission missing at runtime | is requested on first start |
| `latest.release`, old Compose configuration | pinned versions, Compose compiler plugin for Kotlin 2.x |

## 6. API

### Endpoints

| Endpoint | Auth | Behaviour |
|---|---|---|
| `GET /health` | no | JSON: status, loaded model, active accelerator, thermal level, queue length |
| `GET /v1/models` | yes | All installed models |
| `POST /v1/chat/completions` | yes | Response as JSON or as SSE stream |

### Chat completions

- **Supported:** `model`, `messages` (roles `system`, `user`, `assistant`), `stream`, `max_tokens` and `max_completion_tokens`, `temperature`, `top_p`, `stop`, `stream_options.include_usage`. Additionally `top_k` as an extension.
- **Ignored:** unknown fields, so clients do not fail.
- **Rejected with 400:** `n > 1`, `tools`, content that is not text.
- **Streaming:** The first chunk contains `delta.role`, then text deltas follow, then a chunk with `finish_reason` (`stop` or `length`), at the end `data: [DONE]`. All chunks are produced through serialization, not as an assembled string.
- **`usage`:** Token counts from the engine, as far as it provides them.
- **Errors** have the OpenAI format `{"error": {"message", "type", "code"}}`.

| Situation | Response |
|---|---|
| Token missing or wrong | 401 |
| Model not installed | 404 `model_not_found` |
| Queue full | 429 with `Retry-After` |
| Device too hot | 503 with `Retry-After` |
| No model loaded, loading fails | 503 with reason |
| Input longer than the context window | 400 `context_length_exceeded` |

### Model selection

`/v1/models` lists all installed models. If a request names an installed model other than the loaded one, the server switches the model. The switch goes through the same queue. If `model` is missing, the loaded model answers. **[Proposal]** The automatic switch can be turned off in the settings, because depending on the model it takes many seconds.

### Queue

Exactly one generation runs. Up to four more requests wait **[Proposal]**, after that 429 is returned. Waiting and running requests end immediately when the client disconnects.

### Access protection

- On first start the app generates a random API key. The UI shows it for copying and as a QR code.
- The comparison runs in constant time.
- The key can be regenerated. Turning it off is only possible through a deliberately set switch with a warning.
- CORS is off and can be turned on for browser clients.

## 7. Continuous operation

- **Foreground service** of type `specialUse` with subtype property, `START_STICKY`. After a restart by the system, the service reads its configuration from the DataStore.
- **Locks:** `PARTIAL_WAKE_LOCK` and Wi-Fi lock while the server runs. Addendum stage 3: `WIFI_MODE_FULL_HIGH_PERF` has had no effect since Android 14; the app uses `WIFI_MODE_FULL_LOW_LATENCY`, which Android only honours while the screen is on and the app is in the foreground. With the screen off, Wi-Fi power saving stays active. A "dock mode" with a permanently on, dimmed screen depends on the device test.
- **Signature:** Debug builds (local and CI) carry a fixed key that lives in the repo, so updates work without uninstalling and without losing the models. The key is public; the app is intended for your own use only.
- **Battery optimization:** The app requests the exemption on first start and shows in the overview whether it is set.
- **Autostart after boot** as an option, off by default. **[Proposal]**
- **Notification:** address, model, real accelerator, thermal level, "Stop" action.
- **Hint in the UI:** charge limit of 80 % for continuous operation on the cable.

### Local network from Android 17

Addendum after the device test: From Android 17, the system blocks all traffic with the local network for apps with targetSdk 37, including incoming TCP connections, as long as the runtime permission `ACCESS_LOCAL_NETWORK` (group "Nearby devices") is missing. Clients from routed networks are not affected. PocketNode declares the permission, requests it on first start and shows a hint in the overview as long as it is missing.

## 8. Stability

### RAM check

Before loading, `MemoryGuard` compares the model's file size (with a margin for context and runtime) with the free memory. If it is not enough, the app does not load and names the numbers. Implemented in stage 3: 1.2 × file size + 512 MiB is required; the memory of a model that is currently loaded counts as free, because it is unloaded before the switch. Error: 503 `insufficient_memory`. If Android reports memory pressure, it becomes visible in the log and in `/health`.

### Thermals

The template wanted to shorten `max_tokens` when hot. That hardly cools and distorts answers. Instead **[Proposal]**:

| Level (`PowerManager`) | Behaviour |
|---|---|
| up to `MODERATE` | normal |
| `SEVERE` | The running generation ends regularly, new requests get 503 with `Retry-After` until the level drops again |
| from `CRITICAL` | In addition, the running generation is aborted |

The battery temperature is shown as well. Implemented in stage 3 with 503 `too_hot` and `Retry-After: 30`.

**Stage 5:** The limits in the table above are superseded. Since stage 5 the system level and the battery temperature are evaluated together (reject from `CRITICAL` or 45 °C, abort from `EMERGENCY` or 50 °C, admit again below `CRITICAL` and at 42 °C or less). See [section 3 of the stage 5 design](2026-12-01-pocketnode-server-betrieb-design.md).

### Idle

Optionally the app unloads the model after a configurable time without requests and reloads it on the next request. Off by default. Implemented in stage 3 with the steps 15, 30, 60 and 120 minutes; while a request is running or waiting, nothing is ever unloaded.

### GPU start

The first load on the GPU takes longer because shaders are compiled. The engine gets a cache directory so that later starts are faster.

## 9. NPU test

Replaced by [Stage 4: Device profiles and engine optimization](2026-11-30-pocketnode-geraeteprofile-design.md). Instead of an NNAPI test on the G2, the app measures which compute units (CPU, GPU, NPU) are possible and fastest on the device with the model, and stores that as a profile. The user adds NPU libraries themselves.

## 10. Models

- **Location:** `Android/data/com.pocketnode.server/files/models/`. Files there appear in the app automatically, also after `adb push`.
- **Import:** Selecting a `.litertlm` file through the file dialog, the app copies it into the model folder.
- **Download:** Entering a URL (Hugging Face), with resume after interruption, a check of the free storage space and an optional Hugging Face token for gated models such as Gemma. **[Proposal]** Implemented in stage 3 via the system `DownloadManager` (which resumes by itself after network interruptions) into `<id>.litertlm.part`, renamed only after completion; only `https` links to `.litertlm`. After the download at least 1 GiB must remain free. The token is not stored. A download does not survive a restart of the app process.
- **Recommendation for the start:** a Gemma model of the 1B or E2B class from the LiteRT community. Which files run on the Mali GPU is checked in the first device test and recorded in the README.

## 11. User interface

Four screens, texts in German and English **[Proposal]**:

```text
┌ Overview ─────────────────────────┐
│ ● Server running                  │
│ http://192.168.x.x:8080           │
│ Tailscale: 100.x.x.x              │
│ Model: gemma-3n-e2b   GPU         │
│ 14.2 tokens/s · queue 0           │
│ Thermal: normal · Battery 31 °C   │
│ RAM free: 5.1 / 11.4 GB           │
│ [ Stop ]   [ Show API key ]       │
└───────────────────────────────────┘
```

- **Models:** list, import, download, load, delete
- **Settings:** port, API key, accelerator (automatic, GPU, CPU), autostart, idle unload, automatic model switching, CORS
- **Diagnosis:** hardware profile, NPU test, log of the latest events

## 12. Tests

- **JVM tests** for the API with the Ktor test environment and `FakeBackend`: SSE format, auth, error format, queue, cancellation, model switching.
- **JVM tests** for the rules: message mapping, RAM check, thermal levels, detection of the fast cores.
- **Device test as a checklist** on the Pixel 7 Pro: `curl` with and without streaming, Open WebUI, cancellation in the middle of a response, 24-hour endurance run, device reboot.
- **CI:** GitHub Actions builds, runs the JVM tests and stores a debug APK.

## 13. Stages

| Stage | Content | Result |
|---|---|---|
| 1 Foundation | Project skeleton, API with `FakeBackend`, auth, error format, tests, CI | API behaves correctly, verifiable without a device |
| 2 Engine | `LiteRtLmBackend` (GPU, CPU), model folder and import, service, overview | First real chat from the Pixel |
| 3 Robustness | RAM check, thermals, battery exemption, autostart, download, log | Continuous operation |
| 4 Device profiles | Bundled and measured profiles, engine optimization, export, NPU libraries (see [design](2026-11-30-pocketnode-geraeteprofile-design.md)) | Best setting per device |
| 5 Server operation | Server mode with the screen on, heat limits for continuous operation, more CPU variants, charge-limit hint (see [design](2026-12-01-pocketnode-server-betrieb-design.md)) | Full performance on a dedicated server phone |
| 6 Model folder and polish | Model folder on the device storage, fixes from the device test (see [design](2026-12-02-pocketnode-model-folder-design.md)) | Large models without a second copy |
| 7 Tool calling and load progress | `tools` / `tool_choice` / `tool_calls`, test chat tool switch, RAM progress bar while loading (see [design](2026-12-03-pocketnode-tool-calling-design.md)) | Open WebUI Native mode and web search work |
| 8 Performance | Conversation reuse, memory measurement fix, optimizer tries speculative decoding and YNNPACK (see [design](2026-12-04-pocketnode-performance-design.md)) | Higher throughput, faster follow-up messages |
| 9 Web admin | Web admin at `/admin/`, several named API keys, built-in chat with text and PDF attachments (see [design](2026-12-04-pocketnode-web-admin-design.md)) | Manage and try the server from a browser; one key per client |
| 10 Images | Image input (vision) in the API and in the web chat | Pictures in chats |
| 11 Web search and tools | Web search and tools in the web chat; decides whether PocketNode may go online | Chat with search without Open WebUI |
| 12 depending on result | `/v1/embeddings`, evaluate the LiteRT-LM embedding engine (formerly stage 10) | Embeddings, side tasks on the NPU |

Stage 4 builds on the engine (stage 2) and the thermal and memory checks (stage 3).

**Later:** MLC-LLM or llama.cpp backend, tool calling, image input, `/metrics`, mDNS announcement on the LAN.

## 14. Left to the implementer

- Exact versions of all dependencies at the time of implementation
- Exact calls of the LiteRT-LM API in the pinned version: passing system prompt and history, sampler values, cancellation, token counts. If the API does not offer something, the gap is named in the code and in the README instead of papered over.
- Technique of the NPU test: LiteRT's NNAPI delegate or the NDK API directly, depending on what the current library still offers
- Way of managing dependencies in the code, fine layout of the screens
- Margin factor of the RAM check, after measurement on the device
