# Stage 10 – Images Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Vision-capable models (Gemma 4 E2B) receive images through `/v1/chat/completions` and the web chat; image links are downloaded by PocketNode; web-chat code blocks get a copy button.

**Architecture:** The API layer parses OpenAI `image_url` parts and resolves them (decode `data:`, download links, check limits/format/capability) before the request is queued; `ChatMessage` carries image bytes; LiteRT gets `Content.ImageBytes` and a vision backend only for models whose `ModelInfo` reports vision; conversation reuse compares image hashes. App and web admin get an "Internet access" switch; the web chat gets image upload stored in IndexedDB.

**Tech Stack:** Kotlin, Ktor 3.6.2, LiteRT-LM 0.20.0 (`Content.ImageBytes`, `EngineConfig.visionBackend/maxNumImages`, `ModelInfo.inputModalities()`), `HttpURLConnection`, DataStore, Compose, plain ES-module JS.

**Spec:** `docs/superpowers/specs/2026-12-05-pocketnode-images-design.md`

## Global Constraints

- English code, comments, logs, docs, commits, test names; UI strings de + en; `docs/geraetetest-stufe-10.md` German.
- Every JUnit test returns Unit; compare declared vs executed counts.
- Text-only `/v1` behaviour unchanged; images only in user messages.
- Limits: max 4 images per request; max 10 MB per image after decoding/download; JPEG, PNG, WebP, GIF by magic bytes; download timeout 15 s; max 3 redirects; only `http`/`https`; `detail` ignored.
- Error codes (400, existing error shape): `too_many_images`, `image_too_large`, `unsupported_image`, `image_download_failed`, `images_not_supported`, `internet_disabled`, `image_not_allowed_here` (image in a non-user message).
- Setting "Internet access" / „Internetzugriff", default on, DataStore key `internet_access`; off → links rejected with `internet_disabled`, `data:` still works. Home-network links allowed.
- Vision backend only for models with `inputModalities().vision`; same accelerator as the main backend for CPU/GPU, CPU for NPU; `maxNumImages = 4`; vision init failure → text-only load + WARN.
- Images go before the text inside one message.
- `/v1/models` items: extra field `capabilities` (list of strings, `"vision"` when supported; omitted otherwise).
- Web: CSP adds `blob:` to `img-src` only; images resized in the browser to max 1600 px long side; stored in IndexedDB keyed by SHA-256; no image or code inserted as HTML.
- Commit trailer: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` + `Claude-Session: https://claude.ai/code/session_01Sb3gazV7HrUUqob7HbY9rp`.
- Full check: `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` (lint baseline 0 errors / 4 warnings).

## Review Focus

1. A text-only follow-up in an image chat (history contains an earlier image): the image is resent each turn and reuse still hits; a changed image starts fresh. → Task 2 test `reuse compares image hashes`.
2. A link that is slow, huge (no Content-Length, streaming past 10 MB), redirects 4 times, or returns HTML: fails fast with the right code, never blocks other requests. → Task 1 tests.
3. An image request to a model that is not loaded yet (auto switch) and has no vision: refused before loading. → Task 2 test `image request to a text model is refused before any load`.
4. Images in Open WebUI history (it resends earlier images each turn) pushing over 4: counted per request incl. history → `too_many_images` with a message saying how many. → Task 1 test.
5. Web chat on plain HTTP: paste and drop work, IndexedDB unavailable → images still sendable for the session with a notice. → Task 4 manual check + device test.

---

### Task 1: Image parts and resolver (core API)

**Files:**
- Create: `core/src/main/kotlin/com/pocketnode/server/api/ImageResolver.kt`
- Modify: `engine/Types.kt` (`ImageInput`, `ChatMessage.images`), `api/RequestMapper.kt` (parse `image_url` parts), `api/Module.kt` (`ApiDeps.internetAccess: () -> Boolean = { true }`, `ApiDeps.imageFetcher: ImageFetcher = HttpImageFetcher()`, resolve before queueing), `api/Errors.kt` if needed
- Test: `core/src/test/kotlin/com/pocketnode/server/api/ImageResolverTest.kt`, `RequestMapperTest.kt`, `ModuleTest.kt`

**Interfaces:**
- Produces:
  - `class ImageInput(val bytes: ByteArray, val sha256: String, val mime: String)` (equals/hashCode by sha256)
  - `ChatMessage(..., val images: List<ImageInput> = emptyList())`
  - `sealed interface ImageSource { data class Inline(val bytes: ByteArray, val declaredMime: String?) ; data class Link(val url: String) }` produced by `RequestMapper` (unresolved), resolved by `ImageResolver`
  - `fun interface ImageFetcher { suspend fun fetch(url: String, maxBytes: Long, timeoutMs: Long, maxRedirects: Int): ByteArray }` + `class HttpImageFetcher : ImageFetcher` (`HttpURLConnection`, manual redirects, stops reading past `maxBytes`)
  - `class ImageResolver(fetcher: ImageFetcher, internetAccess: () -> Boolean)` with `suspend fun resolve(sources: List<ImageSource>): List<ImageInput>`; constants `MAX_IMAGES = 4`, `MAX_IMAGE_BYTES = 10L * 1024 * 1024`, `TIMEOUT_MS = 15_000`, `MAX_REDIRECTS = 3`
  - `fun sniffImageMime(bytes: ByteArray): String?` (jpeg/png/webp/gif magic bytes)
- [ ] **Step 1: Failing tests**: `data url png is decoded with mime and sha256`; `http link is fetched through the fetcher`; `link with internet off is internet_disabled`; `five images over the whole request incl. history are too_many_images`; `image of 10 MB plus one byte is image_too_large` (inline and fetched); `html bytes are unsupported_image`; `webp and gif magic bytes are accepted`; `fetch timeout or 4 redirects is image_download_failed` (fake fetcher + a local Ktor test server for `HttpImageFetcher`: redirect chain, slow body, oversized streaming body without Content-Length); `image in a system or assistant message is image_not_allowed_here`; `text parts are joined as before and images come first`; `a slow download does not block another client's text request` (engine lock not held during resolve).
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*ImageResolverTest' --tests '*RequestMapperTest' --tests '*ModuleTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** — resolve in the chat handler before the request reaches `EngineManager`; `data:` with invalid base64 → `unsupported_image`.
- [ ] **Step 4: Run** `./gradlew :core:test` — Expected: PASS.
- [ ] **Step 5: Commit** `feat: image parts in chat requests with download and limits`

### Task 2: Vision in the engine, capabilities, reuse (core)

**Files:**
- Modify: `engine/InferenceBackend.kt` (`fun capabilities(model: ModelFile): ModelCapabilities = ModelCapabilities()`), `engine/Types.kt` (`data class ModelCapabilities(val vision: Boolean = false)`, `LoadedModel.vision: Boolean = false`), `engine/EngineManager.kt` (capability lookup for the target model; refuse images with `images_not_supported` before any load), `engine/litert/LiteRtLmBackend.kt` + `LiteRtRuntime.kt` (ModelInfo cache by path+size+mtime, vision backend + `maxNumImages = 4`, fallback without vision on init failure with WARN, map LiteRT image decode errors to `unsupported_image`), `engine/litert/LiteRtMapping.kt` (images → `Content.ImageBytes` before text; `LiteRtMessageSpec.imageHashes`), `engine/litert/ConversationReuse.kt` (`sameMessage` compares hashes), `engine/FakeBackend.kt` (`vision` flag; echoes image count and hashes), `api/Dto.kt` + models route (`capabilities`)
- Test: `EngineManagerTest`, `LiteRtTranslationTest`, `ConversationReuseTest`, `ModuleTest`, `LiteRtRealModelTest` (new case, skipped without model)

**Interfaces:**
- Consumes: Task 1 `ImageInput`, `ChatMessage.images`.
- Produces: `ModelCapabilities`, `InferenceBackend.capabilities(model)`, `LoadedModel.vision`, `ModelItem.capabilities: List<String>? = null` (`@SerialName("capabilities")`, omitted when null).
- [ ] **Step 1: Failing tests**: `images map to ImageBytes before the text`; `reuse compares image hashes` (same image reused, different image fresh, text follow-up after an image reused); `image request to a text model is refused before any load`; `image request to the loaded vision model reaches the backend with bytes`; `models list shows vision capability`; `vision init failure loads text only and logs a warning` (fake runtime); real model: `reads the text of a generated screenshot` (Gemma: PNG with "RE-2026-04711" → answer contains it).
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*EngineManagerTest' --tests '*LiteRtTranslationTest' --tests '*ConversationReuseTest' --tests '*ModuleTest'` — Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** `./gradlew :core:test` and once `POCKETNODE_TEST_MODEL=/tmp/models/gemma-4-E2B-it.litertlm ./gradlew :core:test --tests '*LiteRtRealModelTest'` — Expected: PASS (real-model run reported).
- [ ] **Step 5: Commit** `feat: vision models read images`

### Task 3: App – internet switch, vision marker, wiring (app + admin DTOs)

**Files:**
- Modify: `app/.../settings/Settings.kt` + `SettingsStore.kt` (`internetAccess = true`, key `internet_access`), `ui/SettingsScreen.kt` + `SettingsViewModel.kt` (switch, no restart), `service/ServerController.kt` (`ApiDeps.internetAccess`), `admin/AppAdminBackend.kt` + core `admin/AdminDto.kt` (`AdminSettings.internetAccess`, patch field, `AdminModel.vision`), `ui/ModelsScreen.kt` (image marker), strings de/en
- Test: `SettingsStoreTest`, `SettingsViewModelTest`, `AppAdminBackendTest`, `AdminRoutesTest`

**Interfaces:**
- Consumes: Task 1 `ApiDeps.internetAccess`, Task 2 `capabilities(model)`.
- Produces: admin JSON `internet_access` in settings, `vision` in models.
- [ ] **Step 1: Failing tests**: `internet access defaults to on and persists`; `switching internet access does not restart the server`; `admin settings expose and patch internet_access`; `admin models report vision`.
- [ ] **Step 2: Run** the named tests — Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green, lint 0/4.
- [ ] **Step 5: Commit** `feat: internet access setting and vision marker in the app`

### Task 4: Web – chat images, code copy button, settings switch (web)

**Files:**
- Modify/Create under `core/src/main/resources/web/admin/`: `index.html` (CSP `img-src 'self' data: blob:`), `js/pages/chat.js`, new `js/images.js` (pick/drop/paste, resize via canvas to ≤ 1600 px, SHA-256 via `crypto.subtle` with a fallback when unavailable on plain HTTP — check `crypto.subtle` availability on `http://` LAN origins and use a small JS SHA-256 if needed), new `js/imageStore.js` (IndexedDB), `js/markdown.js` (copy button per code block via `el()` after sanitize, `copyText` from `dom.js`), `js/pages/models.js` (vision marker), `js/pages/settings.js` (internet switch), `js/i18n.js`, `css/app.css`
- Test: `core/src/test/kotlin/com/pocketnode/server/admin/WebAssetsTest.kt` (update CSP rule to allow exactly `blob:` in img-src; new i18n keys)

**Interfaces:**
- Consumes: Task 1 request format (`image_url` data URLs), Task 3 admin fields `internet_access`, `vision`.
- Produces: chat storage `pocketnode.chats.v1` messages gain `images: [sha256…]`; IndexedDB db `pocketnode`, store `images` (key sha256 → Blob).
- [ ] **Step 1: Failing tests** in `WebAssetsTest`: `csp allows blob only for images`; `markdown module adds copy buttons without innerHTML outside the sanitizer`; i18n keys present in de and en.
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*WebAssetsTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** — images resent from IndexedDB for every turn of the chat history (exact bytes → reuse); model picker marks vision models; sending images to a non-vision model is blocked with a hint; copy button shows „Kopiert“ / "Copied" for 2 s.
- [ ] **Step 4: Run** `./gradlew :core:test`; manual headless-Chrome check with DevMain (`POCKETNODE_DEV_ECHO=1`, FakeBackend with vision): add by button/drop/paste, thumbnails, reload keeps images, follow-up resends identical image, code copy, internet switch, no CSP violations.
- [ ] **Step 5: Commit** `feat: web chat images and code copy button`

### Task 5: Docs and device test

**Files:** `README.md` (images section: formats, limits, internet switch, Open WebUI "Vision" checkbox, which models can see), roadmap row stage 10 → this spec, `docs/geraetetest-stufe-10.md` (German: Gemma photo/screenshot/diagram via Open WebUI and web chat, image link download, internet off, text model refusal, limits, reuse on follow-up, code copy button, first vision load builds the cache — may take long once; „Bitte zurückmelden“: load time with vision, seconds per image on the Pixel, memory).
- [ ] **Step 1:** Write docs; verify every name against the code.
- [ ] **Step 2: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 3: Commit** `docs: stage 10 – images, device test`
