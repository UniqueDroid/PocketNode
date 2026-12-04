# PocketNode – Stage 9: web admin, several API keys, built-in chat (design)

Date: 2026-12-04 · Status: approved by Jan ("Ja passt so")

Mockups (Design canvas, PocketNode design system): https://claude.ai/artifact/XFVhpEVACYH2y7DHfkwuXK — layout A (side menu) is the chosen one; artboards *A · Seitenleiste – Übersicht*, *API-Schlüssel*, *Chat*, *Anmeldung*. Layout B is not built.

## Intent

Jan wants to run PocketNode from a browser without picking up the phone: sign in, see the status, switch and load models, change settings, start an optimization, read the log. Every client (Open WebUI, Home Assistant, scripts) gets its own API key instead of the one shared key, so a single client can be cut off without touching the others. A simple chat in the web admin lets Jan test models without Open WebUI, and lets someone who runs only the phone — no extra server — use PocketNode on its own. Jan keeps Open WebUI on a VM as his main chat.

Roadmap change agreed with Jan: stage 9 = web admin + keys + chat with text/PDF upload; stage 10 = images (vision in the API and in the chat); stage 11 = web search and tools in the chat (the "may PocketNode go online" decision is made there); stage 12 = embeddings (formerly stage 10).

## Goals

1. **Web admin** served by the existing Ktor server on the same port under `/admin/`, layout A of the mockups, in German and English (browser language, fallback English), usable on a phone browser (side menu stacks on top below ~700 px).
2. **Sign-in with an admin password**, separate from API keys (a key sits in plain text in client configs; whoever copies it must not get admin rights). The password is set in the app; until it is set, the web admin shows only "Set an admin password in the app first".
3. **Several API keys**: named, created, blocked/unblocked, deleted. Each shows its prefix, created date, last used, request count and status. The secret is shown exactly once, at creation (web and app, with copy and QR in the app). Only a hash is stored.
4. **Pages** (agreed list): Overview, Chat, Models, API keys, Settings, Optimization, Log, Sign out. Not in the browser: choosing the model folder (Android picker), permissions and battery optimization, stopping the server (it would cut the browser off). Restarting the server is allowed.
5. **Built-in chat**: list of chats, new/rename/delete; model picker; optional system instruction; streamed answer with Markdown and code blocks; stop button; per answer tokens, speed and whether the conversation was reused. Text, code and PDF files can be attached (their text goes into the message). Chats live in the browser only. Titles come from the first user message — no background request to the model, so the kept conversation (stage 8) is never displaced.
6. **Migration without breaking clients**: the existing key becomes the first entry (name "Bisheriger Schlüssel" / "Previous key"), so Open WebUI keeps working after the update.

## Non-goals (this stage)

- HTTPS / own certificates. Plain HTTP; the docs recommend Tailscale from outside the home network. The sign-in page says the connection is unencrypted.
- Per-key permissions (models, rate limits, admin rights). A key may use all of `/v1`.
- Images, web search, tools in the chat, model download from the browser, several admin users, chats stored on the phone.
- Any change to the OpenAI-compatible `/v1` wire format.

## Anti-goals (would make this a failure even if it works)

- An admin password or session that can be brute-forced quickly, or a page that executes HTML/JS coming from a model answer, a file name, a key name or a log line.
- Breaking existing clients on update, or making the phone app harder to use for people who never open the browser.
- The web admin becoming a second source of truth that disagrees with the app (both must read and write the same settings, keys and state).
- Storing chat contents or key secrets on the phone in readable form.

## Approaches (chosen: A)

- **A – static web app without build tools (chosen by Jan).** Hand-written HTML, CSS and plain JavaScript shipped as resources and served by Ktor under `/admin/`; pages talk to a JSON admin API. Vendored as files (exact versions pinned, licences kept): `marked` (Markdown), `DOMPurify` (sanitizing rendered Markdown), `pdf.js` (PDF text extraction). No Node toolchain in Gradle/CI; the admin API is tested in Kotlin like `/v1`. Cost: the UI itself is verified mainly in the device test.
- B – server-rendered HTML (kotlinx.html + htmx). Logic in Kotlin, but the chat (streaming, browser-side history) needs a lot of JS anyway → two styles side by side. Rejected.
- C – SPA framework (Svelte/Preact + Vite). Most comfortable UI work, but adds Node and a second build to Gradle and CI. Too heavy for seven pages. Rejected.

## Decisions made with Jan

- Keys: name + secret, no rights; last used + request count; prefix shown for recognition; secret shown once; hash stored.
- Admin protected by its own password, not by an API key.
- HTTP only this stage; Tailscale recommended for remote use; short lock-out after repeated failed sign-ins; sessions expire.
- Page list as in Goal 4; layout A; chat entry directly under Overview in the side menu.
- Chat: for testing and phone-only users; browser storage; text/PDF upload now; images, web search, tools later (stages 10/11).

## Architecture

```
Browser ──HTTP──► Ktor (same port)
                   ├── /health                (unchanged, public)
                   ├── /v1/*                  (unchanged; auth now checks the key store)
                   ├── /admin/                (static files: index.html, app.js, styles.css, vendor/…; public, no secrets)
                   └── /admin/api/*           (JSON + SSE, session cookie required except /login, /state)
core: admin package ── AdminBackend (interface) ◄── implemented in :app (settings, ServerController, profiles, EventLog)
```

- **`:core`** gets an `admin` package: Ktor routes for `/admin/api`, session handling, login throttling, password hashing/verification, the key store logic (create, verify, block, delete, usage counting) and the recent-requests ring buffer. Static files live in `core` resources so `DevMain` (JVM, fake or real backend) can serve the full web admin for development.
- **`:app`** implements `AdminBackend` on top of what exists: `SettingsStore` (DataStore), `ServerController` (status, load/unload, restart, optimization start/cancel), `ProfileCoordinator` (results), `EventLog` (200 entries), the model catalog. The app and the web admin share these objects — one source of truth.
- **Auth for `/v1`**: `ApiDeps.apiKey: () -> String?` becomes a key check against the key store (constant-time hash comparison; blocked keys rejected with the existing 401 shape). `authDisabled` keeps its meaning for `/v1` only; the admin always needs the password.
- **In-app test chat** (`TestChatClient`) uses an internal per-process key that the key store accepts but never lists or persists, so it keeps working without a user key.
- **Lifetime of admin state** (builder check, my call): the key store, admin sessions, sign-in throttling, the recent-requests buffer and the day/reuse counters live in one app-wide object created once per app process and handed to every new server via `ApiDeps`/`AdminBackend` (and the same in `DevMain`). A server restart — from the browser's Restart button or from a settings change — keeps the browser signed in and the tables filled; only an app process restart clears sessions and counters (key usage is persisted, see Key store).

## Key store (binding)

- Secret format `pn_` + 32 random lowercase hex characters (128 bit, `SecureRandom`). Stored: id, name (1–40 chars, trimmed, unique case-insensitively), SHA-256 of the secret (hex), prefix (`pn_` + first 4 hex chars) for display, created at, last used at, request count, blocked flag. High-entropy secrets need no salt or slow hash.
- Migration on first start of the new version: if the old `api_key` preference holds a value and the key store is empty, store it as entry "Previous key" (its prefix is its first 7 characters whatever its format), then delete the plain value. Idempotent.
- Usage: count and last-used are updated in memory per authenticated `/v1` request and persisted at most every 60 s and on server stop (no storage write per request).
- At least zero keys is allowed; with zero active keys and auth enabled, `/v1` rejects everything (the Overview and the keys page say so).
- Fresh install (builder check, my call): no key is created automatically. The app's Overview shows a prominent card "Noch kein API-Schlüssel – jetzt anlegen" / "No API key yet – create one" that opens the create dialog (one-time secret + QR). Reason: a secret that can be shown only once must not appear in a dialog the user might dismiss before having a client to paste it into. `SettingsStore.ensureApiKey()` and the plain `api_key` preference are removed (after migration).
- The app's existing "Show API key" dialog is replaced by a keys screen (list, create with one-time display + QR, block/unblock, delete). The old secret can no longer be shown — it is not stored any more. The release notes and README say so.

## Admin sign-in and sessions (binding)

- Password: at least 8 characters, set/changed/removed in the app's settings (removing it disables the web admin). Stored as PBKDF2-HMAC-SHA256, 16-byte random salt, ≥ 120 000 iterations (tuned so one check takes ~100–300 ms on the Pixel), never in plain text.
- Sign-in: `POST /admin/api/login` → on success a random 256-bit session token in a cookie `pn_admin` with `HttpOnly; SameSite=Strict; Path=/admin`. Sessions live in memory in the app-wide admin object (they survive a server restart, not an app restart), expire after 12 h idle and 7 days absolute; sign-out deletes the session.
- Throttling: per client IP, after 5 failures a lock-out of 1 min, doubling per further failure up to 30 min; a successful sign-in resets it. Additionally a global limit (e.g. 30 failures/min) so a distributed attempt cannot bypass it. Failures are logged at WARN with the IP.
- Changing the password in the app ends all sessions.
- CSRF: every state-changing admin request must carry the header `X-PocketNode-Admin: 1` and, if an `Origin` header is present, it must match the request's host; otherwise 403. Admin routes never get CORS headers, even with the CORS setting on.

## Admin API (shape; names are the builder's within this shape)

All JSON, errors in the existing `{error:{type,code,message}}` shape. Live data by polling (`/state` every 2 s while the page is visible) — simple and robust; the chat streams via SSE.

- `GET /state` (no session needed): `{signedIn, passwordSet, version}` for the sign-in page.
- `POST /login`, `POST /logout`.
- `GET /status`: server state (running, port, endpoint URLs for each local address), loaded/loading model with accelerator, profile origin, tokens/s, memory used/free, queue and running, battery °C, thermal level and heat action, conversation-reuse share since start, requests today, active key count.
- `GET /models`; `POST /models/{id}/load`; `POST /unload`. Same rules as the app (memory guard, auto switch, load progress fraction for the bar).
- `GET /keys`; `POST /keys {name}` → returns the secret once; `PATCH /keys/{id} {blocked|name}`; `DELETE /keys/{id}`.
- `GET /requests`: last 50 requests (time, key name or "Web chat"/"App test chat", model, prompt/completion tokens, duration, reused yes/no, outcome). In memory only.
- `GET /settings`, `PATCH /settings`: port, auth on/off, accelerator, auto switch, CORS, autostart, idle unload minutes, conversation reuse. Not editable here: model folder, server-mode screen. Same behaviour as the app (builder check, my call): a change to port, accelerator, auto switch, CORS or idle unload restarts a running server automatically, exactly like `SettingsViewModel.changeAndRestart` in the app. The response is sent before the restart begins (`{restarting: true, port}`); the page shows "Server startet neu …", polls `/state` until it answers again and, after a port change, moves to the new address (same host, new port). `POST /restart` restarts the server on request (never stops it).
- `POST /optimize {modelId}`, `POST /optimize/cancel`, `GET /optimize` (progress, result table as in the app's profile cards).
- `GET /log?after=<seq>`: entries from `EventLog` (time, level, message, detail), newest last.
- `POST /chat/completions`: same body and behaviour as `/v1/chat/completions` (same mapping, limits, streaming), authorised by the admin session instead of a key, counted as "Web chat".

## Web pages

Match the mockups (PocketNode tokens: surfaces `#F6FAF7`/`#E6EFEA`, ink `#0F1F1A`, brand `#0B8A4E`/`#2BD67B`, accent amber `#FFB020`, danger `#B3261E`; Inter, JetBrains Mono for addresses and logs; radius 14 px cards, 6 px inputs). Fonts are bundled or fall back to system fonts — the page must never load anything from the internet. Light theme required; dark theme optional (builder's call).

- **Overview**: status badge, endpoint with copy, loaded model card with memory bar and model switch (select + Load/Unload), four figures (queue, battery, requests today, reuse share), recent requests table.
- **Chat**: as goal 5. Attachments: `.txt .md .csv .json .log` and common code extensions read as UTF-8 text; `.pdf` via pdf.js text extraction (no OCR). Each attachment shows its name and estimated token count; if message + attachments would clearly exceed the loaded model's context, warn before sending. The attachment text is placed into the user message as a fenced block with the file name. Chats in `localStorage` (try/catch; if unavailable the chat works for the session only and says so). Answers rendered with marked → DOMPurify; raw HTML in answers is never executed. Each answer shows tokens, tokens/s and "conversation reused" from the server's usage/log data.
- **Models**: list (name, size, source imported/folder, profile state), load/unload, load progress bar.
- **API keys**: as mockup; create dialog → one-time secret with copy; block/unblock; delete with confirmation; empty-state text.
- **Settings**: the fields of `PATCH /settings` with the same texts as the app; restart hint and button.
- **Optimization**: pick model, start, progress, cancel, result table (candidates, refinement rows, winner) with the app's wording; warning that serving pauses during the run.
- **Log**: list with level filter and copy-all; follows new entries while scrolled to the bottom.
- **Sign-in**: as mockup, plus lock-out message with remaining time.

All dynamic text (model names, key names, file names, log lines) is inserted as text (`textContent`), never as HTML.

## App changes

- Settings: "Admin-Passwort" (set/change/remove) and a line with the web-admin address (`http://<ip>:<port>/admin/`) with copy and QR.
- Keys screen replacing the single-key dialog (see Key store).
- Overview: the key hint becomes "N API keys active" linking to the keys screen.

## Constraints

- English code, comments, logs, docs, commit messages; UI strings de + en (app resources and the web's dictionary); device test `docs/geraetetest-stufe-9.md` in German.
- Every JUnit test returns Unit. `/v1` behaviour unchanged except for the key check. No network access from the phone; vendored libraries only.
- Works on the Pixel 7 Pro in Chrome/Firefox desktop and mobile; no browser older than two years needs support.

## What is left to the builder

Exact file split of the web app, how routing between pages works (hash routes are fine), polling vs. SSE for status beyond the rules above, dark theme, the PBKDF2 iteration count within the bound, the DataStore/file format for keys and password hash, exact wording of texts not given here (German and English, matching the app's tone: short, technical, friendly).
