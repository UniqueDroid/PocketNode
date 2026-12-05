# PocketNode – Stage 10: images (short design)

Date: 2026-12-05 · Status: approved by Jan ("Ja passt"), with the code copy button added

## Intent

Models that can see (Gemma 4 E2B has a vision encoder) should get images from Open WebUI and from the built-in web chat: describe photos, read text from screenshots and cut-outs, explain diagrams. Phone-only users get this through the web chat; Jan's Open WebUI works without changes. Jan decided that PocketNode may go online: image links are downloaded by PocketNode (web search follows in stage 11 on the same switch).

## Findings from the spike (Gemma 4 E2B, CPU, dev VM)

- LiteRT-LM 0.20.0 resizes every image itself to ≈ 1000×620 (max 2520 patches) → ≈ 280 tokens per image; a 4000×2500 screenshot was read as well as 1280×800. PocketNode must not resize for the model.
- Screenshot text was read verbatim; a bar chart was explained correctly (values ±5–10 %); two images in one message worked.
- Vision encoder ≈ 3 s per image on 2 CPU threads; time to first token 1–1.5 s after warm-up.
- Enabling the vision backend costs nothing for text-only use; the first image maps ≈ 0.9 GB more. The very first load with vision builds an XNNPACK cache (100 s on the VM), later loads < 1 s.
- `ModelInfo.from(path).inputModalities()` reports `vision=true/false` (granite: no vision encoder → `createConversation` fails with `NOT_FOUND: tf_lite_vision_encoder` if vision is enabled; without a vision backend an image fails with `INVALID_ARGUMENT: Vision executor should not be null`).
- `java.awt`/ImageIO does not exist on Android: no server-side decoding; formats are recognised by magic bytes, decoding is LiteRT's (stb).

## Goals

1. `/v1/chat/completions` (and the web chat endpoint) accept OpenAI content parts `{"type":"image_url","image_url":{"url":…}}` in **user** messages, with `url` either `data:image/…;base64,…` or `http(s)://…`. `detail` is accepted and ignored.
2. Limits: max **4 images per request**, max **10 MB per image** (after base64 decoding / download), formats **JPEG, PNG, WebP, GIF** (first frame) by magic bytes; download timeout **15 s**, max **3 redirects**, only `http`/`https`. Anything else → 400 with a clear code (`too_many_images`, `image_too_large`, `unsupported_image`, `image_download_failed`, `images_not_supported`, `internet_disabled`).
3. New setting **Internetzugriff / Internet access**, default **on**, in the app and the web admin settings. Off → only `data:` images; links → 400 `internet_disabled`. Links into the home network are allowed (decided).
4. Vision capability per model from `ModelInfo.inputModalities()` (cached per file path + size + modified time). The vision backend is started only for models with vision. A model without vision answers an image request with 400 `images_not_supported` ("This model cannot read images" / „Dieses Modell kann keine Bilder lesen.“). The capability is shown: `/v1/models` items get an extra field `capabilities: ["vision"]` (non-standard, ignored by clients that do not know it), the app's model list and the web admin models page and chat model picker show an image marker.
5. Web chat: add images by button, drag & drop and paste from the clipboard; preview chips before sending; thumbnails in the history; switching to a model without vision shows a hint and blocks sending images. Images are downscaled in the browser to max 1600 px on the long side (JPEG q≈0.9, PNG kept for screenshots up to the limit) before sending and storing. Images are stored in the browser in **IndexedDB** keyed by SHA-256 (localStorage is too small); chats reference them by hash so resending the history sends identical bytes.
7. Web chat code blocks (added by Jan): every code block in an answer gets a „Kopieren“/"Copy" button that copies the block's plain text (without the language label); it uses the existing copy helper that also works over plain HTTP, shows „Kopiert“/"Copied" briefly, and is built with `el()` after sanitizing (never as HTML from the model).
6. Conversation reuse (stage 8) stays correct: kept content records each image's SHA-256 in order; the same images in the same places may be reused, any difference starts fresh.

## Non-goals

Audio and video (Gemma has an audio encoder — a later stage), a document mode (tiling full pages), OCR for PDFs, images in system/assistant/tool messages, image output, web search (stage 11).

## Anti-goals

- A slow image download blocking the model for other clients.
- PocketNode fetching anything other than an image the client asked for, or returning fetched content to the client.
- Breaking text-only requests, Open WebUI, or conversation reuse for text chats.

## Approaches (chosen: A)

- **A – resolve images before the queue (chosen).** The HTTP layer parses parts, decodes `data:` URLs, downloads links, checks count/size/format and the model's vision capability, then queues the request with the image bytes. Downloads never hold the engine; errors return fast.
- B – resolve inside the backend at generation time. Less wiring, but a 15 s download holds the engine lock and every other client waits. Rejected.

## Design

- `ChatMessage` gets `images: List<ImageInput> = emptyList()` with `ImageInput(bytes: ByteArray, sha256: String, mime: String)`; text parts are joined as today. Order of images relative to text within one message: images first, then text (Gemma's template places `<image>` before text; mixed interleaving is not preserved).
- `ImageResolver` in `:core` (API layer): parses parts, enforces limits, fetches links with an injectable fetcher (default: `HttpURLConnection`-based, works on JVM and Android; no new dependency), honours the internet switch. Runs before the request is queued.
- `LiteRtMapping` maps images to `Content.ImageBytes` before the text. `LiteRtRuntime.open` sets `visionBackend` (same accelerator as the main backend for CPU/GPU, CPU for NPU) and `maxNumImages = 4` only when the model has vision; if the vision backend fails to initialise, the model loads text-only and logs a WARN (images then → `images_not_supported`).
- LiteRT errors about images (decode failure) map to 400 `unsupported_image`.
- `ConversationReuse`: `LiteRtMessageSpec` carries image hashes; `sameMessage` compares them.
- Engine/test seams: `FakeBackend` gains an option to accept images and echo their count/hashes so API tests run without a model; one real-model test (skipped without `POCKETNODE_TEST_MODEL`) sends a generated screenshot and checks the read text.
- Web chat: CSP gains `img-src 'self' data: blob:`; image chips/thumbnails built with `el()`; images never inserted as HTML.

## Constraints

English code/docs, de+en UI strings, German device test `docs/geraetetest-stufe-10.md`; every JUnit test returns Unit; `/v1` text behaviour unchanged; Open WebUI note: enable "Vision" for the model in Open WebUI's model settings so it offers image upload.

## Left to the builder

Exact class/file split, the fetcher implementation details within the limits, IndexedDB schema, thumbnail size, wording of messages beyond the codes above.
