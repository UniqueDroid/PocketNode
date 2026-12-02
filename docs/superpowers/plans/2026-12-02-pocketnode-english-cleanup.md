# English Cleanup Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Everything that lands on GitHub is English (code comments, KDoc, log lines, exception messages, test names, docs), plus the two follow-ups left from stage 5.

**Architecture:** No behaviour change except Task 1. Translation tasks touch comments, strings that are not UI strings, test names and Markdown only.

**Tech Stack:** Kotlin, Gradle, Markdown.

**Spec:** Jan's rule (2026-12-01): "bitte auf Github alles auf Englisch, PRs und alles andere. Außer meine testanweisungen die bitte auch auf deutsch." Stage 5 follow-ups from the final review (server-mode auto-open after granting the battery exemption; dead `thermalAction()`).

## Global Constraints

- Stay German: `docs/geraetetest-*.md`, `app/src/main/res/values-de/strings.xml`, and any quoted German UI label inside English docs (quote it as it appears in the app).
- UI strings stay de + en; do not change `values/strings.xml` texts.
- Do not rename files or directories (links and history depend on them). Old commit messages are not rewritten.
- API wire format is unchanged: error codes, JSON field names and HTTP texts that clients see stay as they are.
- Log lines become English; tests that assert log text are updated to the new English text in the same task.
- Test names (backtick names) become English; declared and executed test counts per touched file must stay equal.
- Every test returns Unit.
- Generated files (`gradlew`, `gradlew.bat`, wrapper) are not touched.

## Review Focus

1. A translated log line or exception message that a test or the UI matches by text: the test is updated, the UI still shows the right thing.
2. A translated string that is actually API-visible (error message body): must not change.
3. A test renamed into a name that already exists in the same class: duplicate method names would not compile or silently shadow.
4. Translation that changes meaning in a spec/plan (numbers, thresholds, units): values must be identical.
5. Server mode auto-open after the exemption dialog: opens once on return to the app, never twice, never while the dialog is visible.

---

### Task 1: Stage 5 follow-ups

**Files:**
- Modify: `app/src/main/java/com/pocketnode/server/ui/MainActivity.kt`, `app/src/main/java/com/pocketnode/server/ui/ServerModeState.kt` (if needed), `core/src/main/kotlin/com/pocketnode/server/hardware/ThermalPolicy.kt`
- Delete: `thermalAction()` and its tests in `core/src/test/kotlin/com/pocketnode/server/hardware/ThermalPolicyTest.kt` (keep the file if other tests remain in it)
- Test: `app/src/test/java/com/pocketnode/server/ui/ServerModeStateTest.kt`

- [ ] **Step 1: Write the failing test** `exempt becomes true while running opens once`: Running, setting on, exempt false → no open; same run, exempt true → open; again → no open. The trigger in MainActivity must re-evaluate when the activity is resumed (the exemption dialog is dialog-themed, so MainActivity is only paused): collect under `repeatOnLifecycle(RESUMED)` or combine with a resume tick. Evaluate `BatteryExemption.isExempt` only while status is Running, the setting is on and the run is not yet opened.
- [ ] **Step 2: Run** — Expected: FAIL.
- [ ] **Step 3: Implement**; remove `thermalAction()` (no callers remain) and its tests; keep `ThermalAction`/`ThermalLevel`.
- [ ] **Step 4: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green.
- [ ] **Step 5: Commit** `fix: open server mode after the battery exemption is granted; remove unused thermalAction`
- [ ] **Step 6:** Update `docs/geraetetest-stufe-5.md` step 8a only if its expectation no longer matches (German).

### Task 2: Translate :core

**Files:** everything under `core/` (main and test, `build.gradle.kts`).

- [ ] **Step 1:** Translate comments, KDoc, log lines, internal exception messages and test names to English. Leave API-visible texts unchanged (check `api/Errors.kt`, `api/Module.kt`, `Dto.kt`).
- [ ] **Step 2: Run** `.superpowers/runall.sh` — Expected: green; per touched test file declared == executed.
- [ ] **Step 3:** `grep` for German leftovers (umlauts, ß, common words) under `core/` — Expected: none except quoted UI labels.
- [ ] **Step 4: Commit** `chore: English comments, logs and test names in core`

### Task 3: Translate :app and build files

**Files:** `app/` (except `values-de`), `scripts/`, `.github/`, `settings.gradle.kts`, root/app gradle files, XML resource comments.

- [ ] **Step 1:** As Task 2 for :app, including log lines in `ServerController`, `ProfileCoordinator`, `PocketNodeApp`, `ModelDownloader` etc.; update tests asserting log text. `scripts/dauerlast.sh` output and comments English.
- [ ] **Step 2: Run** `.superpowers/runall.sh :app:lintDebug :app:assembleDebug` — Expected: green; per touched test file declared == executed.
- [ ] **Step 3:** German-leftover grep under the task's paths — Expected: none except quoted UI labels and `values-de`.
- [ ] **Step 4: Commit** `chore: English comments, logs and test names in app, scripts and build files`

### Task 4: Translate docs

**Files:** `docs/superpowers/specs/*.md`, `docs/superpowers/plans/*.md`, `profiles/README.md`, `README.md` leftovers.

- [ ] **Step 1:** Translate to English, keeping structure, code blocks, numbers and file names identical; German UI labels quoted as in the app. Keep checkbox states.
- [ ] **Step 2:** German-leftover grep — Expected: none except quoted UI labels and German file names.
- [ ] **Step 3: Commit** `docs: translate specs, plans and profile docs to English`
