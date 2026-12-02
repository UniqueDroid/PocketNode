# PocketNode – Model folder and polish (design)

Date: 2026-12-02 · Status: approved approach (Jan chose "A"), details proposed

## Intent

Jan keeps large `.litertlm` files in a folder of his own on the phone's internal storage (e.g. `/storage/emulated/0/AI-Modelle`). Today every model must be imported (copied into the app's folder) or downloaded into it, which doubles storage for files he already has and hits storage limits with large models. PocketNode should read models directly from a folder he picks. Alongside, a set of small fixes from Jan's device test on 2026-12-02.

## Goals

1. **Model folder.** In Settings, a "Model folder" entry with a button that opens the system folder picker. The chosen folder is shown as a path. All `.litertlm` files in it appear on the Models screen next to imported/downloaded models and can be loaded, selected, optimized and served like them. A button removes the folder again.
2. **Hint.** When the Models screen has no model at all, it says that a model folder can be set in Settings (in addition to the existing import/download hint).
3. **Server mode text** a little larger (12 sp → 16 sp), still dim grey on black.
4. **Overview button "Server mode"** must not wrap into three lines ("Serv / erm / odus"); buttons get a layout that fits on a 1080 px phone in German and English.
5. **Model after a failed optimization.** When an optimization that was started with "load the winner" ends without a winner (all failed, too warm, cancelled), the server loads the model again with its normal (profile/default) configuration instead of staying at "no model loaded".
6. **Diagnosable "too few tokens".** A candidate that fails with `too_few_tokens` shows how many tokens it produced (e.g. "too few tokens for a measurement (1 token)"), so the DeepSeek-R1 case can be understood on the next test.
7. **Test chat** allows up to 2048 output tokens (was 512).
8. **Notification when stopped.** When the server is stopped (from the app or the notification), the notification says "Server stopped" with the action "Start"; tapping it starts the server again. While starting/running it shows "Stop" as today. No stale notification with "Stop" after stopping.

## Non-goals

- Downloads keep going into the app's own folder (my call: the folder is Jan's space, PocketNode doesn't write into it). Import stays as is.
- No deleting of files in the model folder from the app (the delete button is hidden for folder models; Jan manages that folder himself).
- No watching the folder in the background; the list refreshes when the Models screen is shown, when the folder changes, and on server start, like today.
- No support for several folders (one folder; can grow later).
- Performance work (stage plan item 3) and the web UI (item 4) are separate stages.

## Approaches (model folder)

- **A – "All files access" (chosen by Jan).** The app asks once for `MANAGE_EXTERNAL_STORAGE` via the system screen "All files access". With it, `java.io.File` can read the chosen folder and LiteRT-LM gets a normal file path (mmap, no copies). Broad permission, but PocketNode is sideloaded on a dedicated phone; the app uses it only to list and read `.litertlm` files in the chosen folder.
- B – folder-only access via the Storage Access Framework, passing `/proc/self/fd/N` to LiteRT-LM. Narrow permission, but unverified whether LiteRT-LM loads from such a path. Rejected for now.
- C – copy on load into app storage. Defeats the purpose. Rejected.

## Design (A)

- **Permission.** Manifest declares `MANAGE_EXTERNAL_STORAGE`. Settings shows the permission state; if missing, the folder entry offers "Grant access", which opens `Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` for the app. `Environment.isExternalStorageManager()` is the check, re-read when the app resumes.
- **Picking.** `ACTION_OPEN_DOCUMENT_TREE` (system picker). The returned tree URI's document id is converted to a path: `primary:<rel>` → `Environment.getExternalStorageDirectory()/<rel>`; `<volume-id>:<rel>` → `/storage/<volume-id>/<rel>`; anything else (cloud providers, downloads provider) is rejected with a message ("This folder is not on the device's storage"). The conversion is a pure, tested function. Only the resulting path is stored (DataStore setting `modelFolder: String?`); no persisted URI permission is needed with all-files access.
- **Catalog.** A combined catalog: app folder first, then the model folder. Same model id in both → the app folder's file wins, the duplicate is skipped and a WARN log line names it once per change. `find(id)` keeps its path-traversal guard. Folder missing, unreadable or permission revoked → the folder contributes nothing; Settings shows the state ("Folder not readable – grant access"). `ModelFile` gains a source marker (`APP` / `FOLDER`) so the Models screen can show "from folder" and hide Delete for folder models.
- **Existing behaviour that must keep working:** selected model that disappears (folder removed/revoked) → existing fallback (first model / none) on next start; profiles keyed by file name and size work unchanged; memory check, optimization and `/v1/models` list folder models like others.
- **Settings change** of the folder triggers the same refresh as an import (no server restart needed unless the loaded model vanished; then it stays loaded until unload, like a deleted file today).

## Small fixes – details

- Notification: stopped → text "Server stopped", action "Start" (`PendingIntent.getForegroundService` with `ACTION_START`); running/starting → "Stop". The stale-notification race (status collector re-posting after `stopForeground(REMOVE)`) must be impossible: either the service keeps the notification and switches it, or it removes it after the collector is cancelled — the builder picks, a test pins the visible result via the pure `notificationText`/action mapping.
- Failed optimization reload: applies only to runs with `loadWinner = true` (manual "Start optimization" while serving, and automatic first-load optimization); reload uses the normal load path (`target.load(id)`); a reload failure is logged as WARN, not thrown.
- Token count for `too_few_tokens`: stored in the candidate result as an optional field, backwards compatible with existing profile files (old files without it still parse; schema stays 1).

## Constraints

- Code, comments, logs, docs in English; UI strings de + en; device test `docs/geraetetest-stufe-6.md` in German.
- minSdk 31, targetSdk 37. Every test returns Unit.
- No change to the API wire format except that folder models appear in `/v1/models`.

## Left to the builder

Layout of the overview buttons; exact wording of new strings (natural German/English, consistent with existing ones); how the notification fix is structured.
