# Stage 6 – Model Folder and Polish Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Models can be loaded directly from a folder Jan picks on the phone's storage, plus six small fixes from the 2026-12-02 device test.

**Architecture:** `:core` gets a model source marker and a combined catalog (app folder + optional model folder). `:app` stores the folder path in settings, asks for "All files access" (`MANAGE_EXTERNAL_STORAGE`), converts the system folder picker's tree URI to a path and feeds the catalog. Small fixes touch the overview, server mode, test chat, optimization flow and the foreground notification.

**Tech Stack:** Kotlin, Jetpack Compose, DataStore, LiteRT-LM 0.20.0, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-02-pocketnode-model-folder-design.md`

## Global Constraints

- Code, comments, KDoc, log lines, commit messages and docs in English; UI strings in `values` (English) and `values-de` (German); `docs/geraetetest-stufe-6.md` in German.
- minSdk 31, targetSdk 37. Every test returns Unit (JUnit 5 silently skips value-returning tests); declared == executed per touched test file.
- API wire format unchanged, except that folder models appear in `/v1/models`.
- Same model id in app folder and model folder → the app folder's file wins; the duplicate is skipped and logged (WARN) once per change.
- Folder models: no delete in the app; downloads and imports keep going into the app folder.
- Only folders on device storage: tree document id `primary:<rel>` → `<external root>/<rel>`, `<volume>:<rel>` → `/storage/<volume>/<rel>`, anything else rejected.
- Server-mode text 16 sp (was 12 sp). Test chat `max_tokens` 2048 (was 512).
- Profile JSON schema stays 1; old profile files keep parsing.
- Commit trailer: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and `Claude-Session: https://claude.ai/code/session_01Sb3gazV7HrUUqob7HbY9rp`.

## Review Focus

1. Folder set but "All files access" revoked later, or folder deleted/renamed: no crash, folder models vanish, Settings shows why, app-folder models still work, server keeps running.
2. A folder file with the same name as an imported model: exactly one entry, the imported one; no flapping between the two paths.
3. Picker returns a non-local provider (Drive, Downloads provider, `raw:` ids) or a path with odd characters/spaces: rejected or handled, never a wrong path stored.
4. Server stopped from the app and from the notification, quickly in a row with start: the visible notification always matches the real state (no stale "Stop" when stopped, no "Start" while running).
5. Optimization ending in TooWarm/AllFailed/cancel while serving: a model is loaded again afterwards; a reload failure only logs.

---

### Task 1: Model sources and combined catalog (core)

**Files:**
- Modify: `core/src/main/kotlin/com/pocketnode/server/engine/Types.kt`, `core/src/main/kotlin/com/pocketnode/server/engine/DirectoryModelCatalog.kt`
- Create: `core/src/main/kotlin/com/pocketnode/server/engine/CombinedModelCatalog.kt`
- Test: `core/src/test/kotlin/com/pocketnode/server/engine/CombinedModelCatalogTest.kt`, existing `DirectoryModelCatalogTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  enum class ModelSource { APP, FOLDER }
  data class ModelFile(val id: String, val path: String, val sizeBytes: Long, val source: ModelSource = ModelSource.APP)
  class DirectoryModelCatalog(directory: File, source: ModelSource = ModelSource.APP) : ModelCatalog
  /** App folder first; [folder] is read on every list()/find(); null or unreadable → contributes nothing. */
  class CombinedModelCatalog(app: ModelCatalog, folder: () -> File?, onDuplicate: (id: String, skippedPath: String) -> Unit = { _, _ -> }) : ModelCatalog
  ```
- [ ] **Step 1: Write failing tests** (temp dirs): `lists app models before folder models`; `folder models are marked FOLDER`; `duplicate id keeps the app file and reports the folder file once per list call`; `null folder lists only app models`; `missing or unreadable folder lists only app models` (non-existent dir; a regular file instead of a dir); `find rejects traversal ids` (`../x`, `a/b`, empty); `find returns a folder model by id`.
- [ ] **Step 2: Run** `./gradlew :core:test --tests '*ModelCatalog*'` — Expected: compile failure.
- [ ] **Step 3: Implement.** `find` delegates to `list()` (same guard as `DirectoryModelCatalog`). Sorting inside each source as today (by name).
- [ ] **Step 4: Run** the full suite (`.superpowers/runall.sh`) — Expected: green.
- [ ] **Step 5: Commit** `feat: model sources and a combined catalog for an external model folder`

### Task 2: Model folder setting, permission and catalog wiring (app)

**Files:**
- Create: `app/src/main/java/com/pocketnode/server/models/ModelFolder.kt`
- Modify: `settings/Settings.kt`, `settings/SettingsStore.kt`, `PocketNodeApp.kt`, `AndroidManifest.xml`, `ui/SettingsScreen.kt`, `ui/SettingsViewModel.kt`, `ui/ModelsScreen.kt`, `ui/ModelsViewModel.kt`, strings (`values`, `values-de`)
- Test: `app/src/test/java/com/pocketnode/server/models/ModelFolderTest.kt`, `settings/SettingsStoreTest.kt`, `ManifestTest.kt`, `ui/ModelsViewModelTest.kt`, `ui/SettingsViewModelTest.kt`

**Interfaces:**
- Consumes: Task 1.
- Produces:
  ```kotlin
  // Settings
  val modelFolder: String? = null          // DataStore key "model_folder"; null = none
  // ModelFolder.kt (pure, testable)
  /** Tree document id from ACTION_OPEN_DOCUMENT_TREE → absolute path, or null if not on device storage. */
  fun treeDocumentIdToPath(documentId: String, externalRoot: String): String?
  enum class ModelFolderState { NONE, NO_PERMISSION, UNREADABLE, OK }
  fun modelFolderState(path: String?, hasAllFilesAccess: Boolean, isReadableDir: (String) -> Boolean): ModelFolderState
  // ModelRow gains: val fromFolder: Boolean
  ```
- [ ] **Step 1: Write failing tests:**
  - `ModelFolderTest`: `primary maps to the external root` (`primary:AI-Modelle` with root `/storage/emulated/0` → `/storage/emulated/0/AI-Modelle`); `primary root itself` (`primary:` → `/storage/emulated/0`); `nested and spaces` (`primary:A B/C` → `/storage/emulated/0/A B/C`); `sd card volume` (`1A2B-3C4D:Models` → `/storage/1A2B-3C4D/Models`); `other providers are rejected` (`raw:/storage/x`, `msf:123`, `home:Docs`, `` , `noColon` → null); `traversal is rejected` (`primary:../x` → null); `state` for each enum value.
  - `SettingsStoreTest`: `model folder defaults to null, is saved and can be cleared`.
  - `ManifestTest`: `declares all files access`.
  - `ModelsViewModelTest`: `folder models are marked and cannot be deleted` (delete on a FOLDER row is a no-op with no importer call).
  - `SettingsViewModelTest`: `choosing and clearing the folder updates settings` (pure mapping from a document id; rejected id sets an error message state and saves nothing).
- [ ] **Step 2: Run** — Expected: compile failure.
- [ ] **Step 3: Implement.**
  - Manifest: `<uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE" tools:ignore="ScopedStorage" />`.
  - Container: keep the current folder path in a `@Volatile` field (or `StateFlow`) updated from `settingsStore.settings`; `catalog = CombinedModelCatalog(DirectoryModelCatalog(modelsDir), folder = { path?.takeIf { Environment.isExternalStorageManager() }?.let(::File) }, onDuplicate = { id, p -> eventLog WARN "Model '$id' in the model folder is hidden by the imported model of the same name ($p)" once per id+path })`.
  - Settings screen: card "Model folder" — state line (none / "All files access missing" with button "Grant access" → `Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` with `package:` URI, fallback `ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION`, catch `ActivityNotFoundException` / folder not readable / the path), button "Choose folder" (`ActivityResultContracts.OpenDocumentTree`, convert via `DocumentsContract.getTreeDocumentId` + `treeDocumentIdToPath(…, Environment.getExternalStorageDirectory().absolutePath)`), button "Remove". Re-check permission on resume.
  - Models screen: rows from the folder show "from folder" and no Delete. Empty state adds: "You can also set a model folder in Settings." The list refreshes when the screen is shown (existing) and when `modelFolder` changes.
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green, lint 0 errors.
- [ ] **Step 5: Commit** `feat: load models from a folder on the device storage`

### Task 3: Small fixes – overview, server mode, test chat, optimization

**Files:**
- Modify: `ui/OverviewScreen.kt`, `ui/ServerModeActivity.kt`, `diagnosis/TestChatClient.kt`, `service/ServerController.kt`, `core/.../profile/EngineOptimizer.kt`, `core/.../profile/DeviceProfile.kt` (KDoc only), `ui/ProfileTexts.kt`, strings
- Test: `core/.../profile/EngineOptimizerTest.kt`, `app/.../ui/ProfileTextsTest.kt`, `app/.../service/ServerControllerTest.kt`, `app/.../diagnosis/TestChatClientTest.kt`

**Interfaces:**
- Produces: error text `"too_few_tokens: <n> tokens"` in `CandidateResult.error` (same pattern as `insufficient_memory: …`; plain `too_few_tokens` from old profiles still maps). Ruling vs. spec: an error-text detail instead of a new optional field — keeps the profile schema untouched, same effect.
- [ ] **Step 1: Write failing tests:**
  - `EngineOptimizerTest`: `too few tokens reports the produced count` (fake backend emits 1 token → error `too_few_tokens: 1 tokens`; 0 tokens → `too_few_tokens: 0 tokens`).
  - `ProfileTextsTest`: `too few tokens with a count maps to the counted text` (args `[1]`); `plain too few tokens still maps` (old profiles).
  - `ServerControllerTest`: `a failed optimization while serving loads the model again` (all candidates fail → afterwards `engine.state.loaded?.id == model`); `a too warm optimization loads the model again`; `a reload failure is only logged`.
  - `TestChatClientTest`: `request asks for up to 2048 tokens`.
- [ ] **Step 2: Run** — Expected: FAIL.
- [ ] **Step 3: Implement.** In `runOptimization`, when `loadWinner` and the result is not `Done`, call the normal `target.load(file.id)` and log failures as WARN. New strings `opt_error_too_few_tokens_count` ("too few tokens for a measurement (%1$d tokens)" / "zu wenige Token für eine Messung (%1$d Token)"). Server-mode text `fontSize = 16.sp`. Overview buttons: wrap with `FlowRow` (or two rows) so no button text wraps inside a button at 1080 px width in de/en; keep order Start/Stop, API key, Server mode.
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 5: Commit** `fix: reload after a failed optimization, token count for too few tokens, larger server-mode text, test chat 2048 tokens`

### Task 4: Notification shows "Start" when the server is stopped

**Files:**
- Modify: `service/PocketNodeService.kt`, `service/Notifications.kt`, strings
- Test: `app/src/test/java/com/pocketnode/server/service/NotificationsTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  enum class NotificationAction { START, STOP }
  fun notificationAction(status: ServerStatus): NotificationAction   // Stopped/Failed → START; Starting/Running/BlockedByOptimization → STOP
  ```
- [ ] **Step 1: Write failing tests:** `stopped and failed offer start`; `starting running and blocked offer stop`.
- [ ] **Step 2: Run** — Expected: compile failure.
- [ ] **Step 3: Implement.** The service builds the notification from `(text, action)`; START uses `PendingIntent.getForegroundService(… ACTION_START …)`, STOP as today. Stopping (app or notification): cancel the status collector before the final notification is posted, so nothing re-posts afterwards; then post one final "Server stopped" notification with "Start" (not ongoing, dismissable) and stop the service. Starting from that notification re-enters `onStartCommand(ACTION_START)` and sets `serverWanted = true` like the app's start. String `action_start_short` ("Start" / "Starten") if `action_start` ("Start server") is too long for a notification action.
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 5: Commit** `fix: notification offers start when the server is stopped`

### Task 5: Docs and device test

**Files:**
- Modify: `README.md`, `docs/superpowers/specs/2026-11-27-pocketnode-design.md` (roadmap: insert "6 Model folder and polish", renumber: 7 performance, 8 web admin with several API keys, 9 `/v1/embeddings`)
- Create: `docs/geraetetest-stufe-6.md` (German, format of `docs/geraetetest-stufe-5.md`)

- [ ] **Step 1:** README: model folder section (permission, picker, duplicates, no delete), test chat 2048, notification start. Device test steps: grant all-files access; pick `AI-Modelle`; models appear with "aus Ordner"; load and chat with one; same-name duplicate behaviour; revoke access in system settings → models vanish and Settings shows the reason, server keeps running; remove folder; empty-state hint; server-mode text size; overview buttons no wrap; optimization of DeepSeek-R1 7B shows the token count; after a failed optimization a model is loaded again; test chat long answer not cut at 512; stop from app and from notification → notification shows „Starten“, tap starts the server; repeat quickly.
- [ ] **Step 2: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 3: Commit** `docs: stage 6 – model folder, device test`
