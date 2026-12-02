# PocketNode – Stage 4: Device profiles and engine optimization

Basis: [main design](2026-11-27-pocketnode-design.md). This document replaces section 9 there ("NPU test") and the line "Stage 4 NPU test" in the roadmap (section 12).

Markers: **[Jan]** = decided by Jan, **[Proposal]** = decision of the design, confirmed by Jan, **[Implementer]** = deliberately left open.

## 1. Purpose

PocketNode should not only run well on the Pixel 7 Pro. Whoever starts the app on another device should get the best setting for the available hardware without manual work. Whoever takes part should be able to make their device known to the project. **[Jan]**

The Pixel 7 Pro (Tensor G2) stays the reference device. There are no other test devices yet. **[Jan]**

Use: Open WebUI uses PocketNode as a local AI agent. What exactly for only shows in operation. That is why this stage builds no embeddings and no side models. **[Jan]**

### Goals

1. **Known device:** The app ships profiles. If one matches the device, it is applied at start. No measurement, no waiting, no heat. **[Jan]**
2. **Unknown device:** The app starts the engine optimization. It determines which compute units are possible on this device with this model, measures only those and stores the result as a profile. After that it is applied on every start. **[Jan]**
3. **Sharing:** A measured profile can be exported as a file in the Diagnosis tab and brought into the repo by pull request. From the next version on, the device is known. **[Jan]**
4. **Measure again:** Any time in the Diagnosis tab, also on known devices (e.g. after an Android update). **[Proposal]**

### Non-goals

- Splitting one model across several compute units. LiteRT-LM does not offer that, and during generation the speed depends on memory bandwidth. **[Proposal]**
- Distributing tasks (chat on the GPU, side model on the NPU). There is only the chat. The profile does store results per task, though, so that a second model can be added later. **[Proposal]**
- The G2's NPU via NNAPI. There is no way there for language models, and there is no side model. Comes back only when embeddings are needed. **[Proposal]**
- Automatic uploading of profiles. Sharing works only through export and pull request. **[Proposal]**

### Anti-goals

- A measurement that costs time and heat on every start. **[Jan]**
- An optimization that measures something impossible (NPU without matching libraries) and loses minutes doing so.
- An exported profile that contains personal data (serial number, IP, API key, model paths).
- A profile that slows a device down: if the optimization yields no result, today's behaviour applies (GPU, otherwise CPU).

## 2. Approaches

| | Option | Trade-off |
|---|---|---|
| A | Measure only: try every compute unit | Reliable everywhere; but also tries the impossible, first measurement takes long |
| B | Fixed rules per chip only | Costs nothing; guesses on unknown devices, gets outdated |
| **C** | **Check first, then measure; result as a profile** | Measures only what is possible, works on unknown devices, profiles make known devices fast immediately |

**Chosen: C**, extended with bundled and exportable profiles. **[Jan]**

## 3. What a profile contains

A JSON file, schema with a version number. **[Proposal]**

**Header (device):** manufacturer, device model (`Build.MODEL`), device identifier (`Build.DEVICE`), SoC manufacturer and model (`Build.SOC_MANUFACTURER`, `Build.SOC_MODEL`), total RAM in MB, Android API, app version, LiteRT-LM version, measurement date (date, without time of day).

**Settings per task** (for now only `chat`): **[Jan]**

- Compute unit (`CPU`, `GPU`, `NPU`)
- CPU threads, if the CPU wins
- Memory factor: measured memory need divided by file size. Replaces the fixed factor 1.2 of the memory check; the buffer of 512 MiB stays.

**Measured values as evidence, per model and candidate:** load time, tokens/s when reading the input (prefill), tokens/s when generating (decode), memory growth on load, error message on failure. The model is named by file name and size, not by path.

**Device default:** From the measured models, the profile derives a default for all other models. A new model on a known device therefore needs no measurement of its own. **[Proposal]** Rules when several models are measured: **[Proposal after review]**

- Compute unit: the one that won for most models; on a tie, the one from the most recent measurement. If a compute unit fails for a model only because of memory, that does not count against it: "not enough memory" says nothing about speed.
- Threads: from the most recent measurement in which the CPU was measured.
- Memory factor: the highest measured value (safe rather than tight).
- A new measurement of a model replaces only its entry; the default is then recalculated from all entries.

**Versions:** App, LiteRT-LM and Android version are in the profile as evidence, not for matching. If a profile was measured with a different LiteRT-LM version (major or minor version), the diagnosis shows the hint "The profile comes from an older engine version – measuring again is recommended." There is no automatic re-measurement because of this, and the rank of the profile does not change. **[Proposal after review]**

Not included: serial number, IP addresses, API key, paths, app settings.

## 4. Which profile applies

Order when loading a model: **[Proposal]**

1. Profile measured on the device, entry for exactly this model
2. Profile measured on the device, device default
3. Bundled profile for exactly this device model (manufacturer + `Build.MODEL`)
4. Bundled profile for the same SoC (`SOC_MANUFACTURER` + `SOC_MODEL`)
5. No profile: behaviour as today (GPU, otherwise CPU; threads from the core count; factor 1.2)

For 3 and 4, the overview shows which profile applies and that it is bundled. A profile of another device with less RAM is applied anyway; the memory check protects against models that are too large.

The "Accelerator" setting works as before: "Automatic" follows the profile, "GPU" and "CPU" override it. **[Proposal]**

## 5. Engine optimization

### When it runs

- **Automatically:** on the first load of a model on a device for which steps 1 to 4 find no profile. **[Jan]**
- **By hand:** Diagnosis → "Start optimization", for the selected model. Also on known devices.
- **Not:** on every start, and not automatically for further models once a device profile exists. **[Jan]**

During the optimization, the API answers with 503 `optimizing` and `Retry-After: 30`; the overview shows progress (candidate x of y). **[Proposal]**

**If an automatic optimization yields no profile** (remembered per device and model): **[Proposal after review]**

| Outcome | Next start |
|---|---|
| Cancelled by the user | No more automatic measurement; by hand only |
| "Device too warm" | New automatic attempt, at most 3 attempts in total |
| Process ended in the middle of the measurement (crash, reboot) | Like "too warm": new attempt, at most 3 in total |
| All candidates failed | No more automatic measurement; result stays visible in the diagnosis |

In all cases step 5 from section 4 applies until then. Candidates already measured in an incomplete run are shown in the diagnosis but not used as a profile.

### Checking: which candidates are possible

- **CPU:** always. Thread variants: the recommended number from the core count and the number of all cores except the slowest, at most 8 (duplicate values are dropped).
- **GPU:** if a vendor OpenCL library exists (`libOpenCL.so` or `libOpenCL-pixel.so` in the vendor directories). If it is missing, the GPU is not measured and is listed in the result as "not available".
- **NPU:** if LiteRT-LM has an NPU path for this SoC and the vendor's dispatch library is in the app's `nativeLibraryDir`. Whether the model is built for this NPU only shows when loading is attempted; a failure there is a normal result ("model not built for this NPU").

### Measuring

For each candidate, one after the other, with the same model: **[Proposal]**

1. Note the free memory, load the model **without fallback** to another compute unit, measure load time, measure memory growth.
2. Fixed benchmark prompt with about 256 input tokens, 64 output tokens, `topK = 1`. Prefill tokens/s from input tokens and time to the first token, decode tokens/s from output tokens from the first token on.
3. Two runs, the first does not count (warm-up, kernel caches).
4. Unload.

**Thermals:** Before each candidate the level must be below `MODERATE`; otherwise the optimization waits up to 2 minutes and then aborts with "device too warm". A result under throttling would be wrong. **[Proposal]**

_Addendum (2026-12-02): the optimization additionally waits for the battery to be below 45 °C (`BATTERY_REJECT_C`), see `2026-12-01-pocketnode-server-betrieb-design.md`._

### Winner

- The shortest total time of a typical request wins: reading 1500 tokens (prefill) and writing 300 tokens (decode). **[Jan, after device test 2026-12-01]** Rationale: As an agent behind Open WebUI, system prompt, history and tool descriptions are long; on the Pixel 7 Pro the CPU writes 10 % faster (18.1 versus 16.2 tok/s), but the GPU reads twice as fast (376 versus 183 tok/s) and answers the typical request in 22.5 instead of 24.8 s. If a candidate has no prefill rate, only the writing time counts for all. The diagnosis shows the time of the typical request per candidate.
- The tolerances below apply to the speed of the typical request.
- If the NPU is at most 10 % behind the best, it wins anyway: it needs less power and gets less warm, which matters in continuous operation. **[Proposal]**
- On an otherwise tie (under 3 %), the GPU wins over the CPU, to keep CPU cores free for the server.
- If all candidates fail, no profile is stored and the message is shown in the log and in the diagnosis.

After that the winner is loaded, and the server accepts requests again.

## 6. Bundled profiles and export

- **Location in the repo:** `profiles/<manufacturer>-<model>.json` (lowercase, hyphens). The build copies the folder into the app assets. **[Proposal]**
- **First profile:** Pixel 7 Pro. It comes into being when Jan runs the optimization on the device and exports it; the file goes into the repo by commit. Until then there is no bundled profile and the Pixel measures once on first start. **[Proposal]**
- **Export:** Diagnosis → "Export profile" opens Android's share sheet with the JSON file. **[Proposal]**
- **README:** Section "Contributing a device profile" with the three steps (run the optimization, export, pull request).
- **Validation on reading:** A profile with an unknown schema version or broken JSON is skipped and named in the log, never a crash.

## 7. NPU libraries

The NPU paths of LiteRT-LM need vendor-specific libraries in the app (Qualcomm: dispatch library and QNN runtime; MediaTek: NeuroPilot; Tensor G5: Google Tensor dispatch), plus a model built for exactly this SoC. The LiteRT-LM package does not bring these libraries.

**Decision:** The app does not ship NPU libraries (small app, no redistribution of third-party vendor files, no untested path). Whoever has a device with an NPU adds the libraries **in the app**. **[Jan]**

**Adding libraries (Diagnosis → "NPU libraries"):** **[Proposal]**

- Selection via the file dialog: one ZIP file or several `.so` files.
- The app accepts only ELF files for `arm64-v8a` (check the header), otherwise the message "No suitable library".
- Storage in the app's internal storage (`files/npu/`), not in the model folder: external storage does not allow executing code. After copying, the files are marked read-only (the default from Android 14 for dynamically loaded code).
- The card lists each file with size and SHA-256, plus "Remove all".
- Before the first add, a clear warning: The libraries run with all permissions of the app, including access to the API key. Use only files from a trusted source (the chip vendor's SDK).
- After that the NPU counts as a candidate: `Backend.NPU(nativeLibraryDir = files/npu)`. The optimization does not start automatically; the user starts it by hand.
- If the libraries change, the diagnosis gets the hint "NPU libraries changed – measure again recommended".

**Limit, open until the first device:** Qualcomm's NPU loads part of its code on the signal processor via its own search path (`ADSP_LIBRARY_PATH`). Whether that works from app storage cannot be checked without a device. The implementer sets the path to `files/npu` before loading the engine; if it still fails, that is an honest result ("NPU: loading failed") and not a crash. The README states this explicitly.

**README:** Section "NPU libraries": where they come from (LiteRT NPU runtime or the vendor's SDK), which files are needed per vendor as far as known, and that a model built for the SoC is required.

## 8. Operation

- **Overview:** Line "Profile: Pixel 7 Pro (bundled)", "measured on …" or "none – optimization running" with progress.
- **Diagnosis:** Card "Engine optimization" with a results table (candidate, load time, prefill, decode, memory, error), the winner, buttons "Start optimization", "Cancel" (while it runs) and "Export profile". The text from "Copy" contains the active profile.
- **API:** `/health` reports `profile` (`bundled`, `measured`, `none`, `optimizing`).

## 9. Edge cases

- **Memory:** If the memory is not enough for a candidate, that is a result ("not enough memory"), not an abort of the whole optimization.
- **Server off:** The optimization by hand needs no running server; it uses the same engine lock so that it never runs in parallel with a request.
- **Idle unload and heat protection** stay active; the optimization counts as running work.
- **Memory factor:** A measured factor below 1.0 is raised to 1.0 (mmap does not always count as occupied).

## 10. Left to the implementer

- Detection of the OpenCL and dispatch libraries in detail (paths, names per vendor).
- Exact benchmark prompt (fixed text, German or English), as long as the token counts are roughly right.
- Split into classes; pure rules (matching, winner, factor, JSON) belong in `:core` and are tested there.
- How the optimization gets the engine (own state in the `EngineManager` or own service with the same lock).
- Layout of the cards.

## 11. Open for Jan

Nothing. (Section 7 decided: do not ship, can be added in the app.)
