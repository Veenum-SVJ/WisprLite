# Pending Dictation Recovery Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Preserve failed dictation audio for up to seven days, retry it safely, and deliver delayed results through Home, clipboard, and a notification.

**Architecture:** Add a transactional SQLite-backed pending queue whose repository owns private WAV files, then route immediate and WorkManager retries through one coordinator. Home renders pending state beside normal transcript history; successful retry reuses the existing history/cleanup path and performs clipboard/notification delivery without delayed text injection.

**Tech Stack:** Kotlin, Android SDK API 30+, SQLiteOpenHelper, WorkManager 2.9.1, OkHttp, Material/AppCompat views, JUnit, AndroidX instrumentation.

**Spec:** `docs/superpowers/specs/2026-11-21-pending-dictation-recovery-design.md`

**Implementation checkpoint (2026-11-28):** Debug build and JVM tests passed. Ten Pixel instrumentation tests passed across queue lifecycle, history, and migration. Background clipboard delivery is attempted and the notification points to Home if copying cannot be verified. Live network recovery and optimized release delivery require separate verification.

## Global Constraints

- Pending audio is app-private and expires after exactly seven days.
- Delete and successful transcription remove pending audio immediately.
- Never store credentials in SQLite, files, logs, WorkManager input, notifications, or tests.
- Delayed results go to Home and clipboard only; never inject them into the current app.
- Local mode never falls back to cloud and is not added to the pending queue in this release.
- Retry work must be unique per pending item and network-constrained only when cloud transcription requires it.
- Existing optional audio retention remains independent.

---

### Task 1: Typed failure classification

**Files:**
- Modify: `app/src/main/kotlin/com/edib/openwhispr/TranscriberClient.kt`
- Create: `app/src/main/kotlin/com/edib/openwhispr/TranscriptionFailure.kt`
- Create: `app/src/test/kotlin/com/edib/openwhispr/TranscriptionFailureTest.kt`
- Modify: `app/src/test/kotlin/com/edib/openwhispr/TranscriberClientTest.kt`

**Interfaces:**
- Produces: `TranscriptionFailure(category: Category, retryAutomatically: Boolean, userMessage: String)` and `TranscriberClient.Result(text: String?, failure: TranscriptionFailure?)`.
- Consumes: HTTP status and `IOException` classes from the existing OkHttp callback.

- [ ] **Step 1: Write failing tests for failure categories**

Cover connectivity/timeout, HTTP 408/425/429/500, HTTP 400/401/403/404, invalid response, and empty success. Assert only connectivity and transient HTTP categories set `retryAutomatically=true`; assert messages never contain response bodies, URLs, keys, or exception text.

- [ ] **Step 2: Run the focused unit tests and verify they fail**

Run: `./gradlew.bat testDebugUnitTest --tests "com.edib.openwhispr.TranscriptionFailureTest" --tests "com.edib.openwhispr.TranscriberClientTest" --no-daemon`

Expected: FAIL because typed failure categories do not exist.

- [ ] **Step 3: Add the typed result and deterministic classifier**

Implement `Category.NETWORK`, `TRANSIENT_PROVIDER`, `CONFIGURATION`, and `INVALID_RESPONSE`. Map HTTP codes without retaining provider bodies. Preserve the existing successful text parser and update callers/tests to use `failure?.userMessage` rather than a free-form error string.

- [ ] **Step 4: Run focused tests**

Run the command from Step 2.

Expected: PASS.

- [ ] **Step 5: Commit the failure model**

Commit message: `Classify retryable transcription failures`

---

### Task 2: Persistent pending queue and private audio lifecycle

**Files:**
- Modify: `app/src/main/kotlin/com/edib/openwhispr/HistoryDatabase.kt`
- Create: `app/src/main/kotlin/com/edib/openwhispr/PendingDictation.kt`
- Create: `app/src/main/kotlin/com/edib/openwhispr/PendingDictationRepository.kt`
- Create: `app/src/test/kotlin/com/edib/openwhispr/PendingDictationPolicyTest.kt`
- Create: `app/src/androidTest/kotlin/com/edib/openwhispr/PendingDictationRepositoryTest.kt`

**Interfaces:**
- Produces: `PendingDictation`, `PendingState`, and repository methods `enqueue(wav, metadata)`, `list()`, `get(id)`, `claim(id, token, now, leaseUntil)`, `markFailed(id, token, failure, now)`, `complete(id, token, record)`, `delete(id)`, and `expire(now)`.
- Consumes: `DictationRecord`, `HistoryRepository`, and `RetentionPolicy.DAY_MILLIS`.

- [ ] **Step 1: Write migration and lifecycle tests**

Assert database v1→v3 and v2→v3 preserve transcripts/snippets, create `pending_dictations`, enqueue produces an opaque private WAV plus row, disk-full/interrupted insertion leaves no committed orphan, a live claim rejects a second claimant, an expired lease can be reclaimed, token mismatch cannot complete, completion atomically produces one history/event and removes the pending row, Delete makes a late completion harmless, and expiry removes items at or beyond seven days.

- [ ] **Step 2: Run focused tests and verify failure**

Run: `./gradlew.bat testDebugUnitTest --tests "com.edib.openwhispr.PendingDictationPolicyTest" --no-daemon`

Then build the instrumentation test APK and run `PendingDictationRepositoryTest` on the connected device.

Expected: FAIL because the queue/table/repository do not exist.

- [ ] **Step 3: Implement schema v3 and repository**

Create columns for ID, created time, duration, opaque filename, cleanup requested, language profile, tone, state, safe failure category/message, attempt count, last attempt time, claim token, and claim expiry. Implement ordered 1→2→3 migration steps. Write WAV via `.part`, sync/close, rename, then insert. Put transcript/event insertion and pending-row removal in one transaction owned by the same database helper; file deletion follows commit, with orphan sweep as repair. Reject paths outside the dedicated canonical pending directory.

- [ ] **Step 4: Run repository tests**

Run the commands from Step 2.

Expected: PASS with no credential/audio content logged.

- [ ] **Step 5: Commit persistence**

Commit message: `Persist recoverable pending dictations`

---

### Task 3: Shared retry coordinator and WorkManager execution

**Files:**
- Create: `app/src/main/kotlin/com/edib/openwhispr/PendingDictationCoordinator.kt`
- Create: `app/src/main/kotlin/com/edib/openwhispr/PendingDictationWorker.kt`
- Modify: `app/src/main/kotlin/com/edib/openwhispr/RetentionWorker.kt`
- Modify: `app/src/main/kotlin/com/edib/openwhispr/WhisperAccessibilityService.kt`
- Create: `app/src/test/kotlin/com/edib/openwhispr/PendingRetryPolicyTest.kt`
- Create: `app/src/androidTest/kotlin/com/edib/openwhispr/PendingRetryIntegrationTest.kt`

**Interfaces:**
- Produces: `PendingDictationCoordinator.retry(id, Trigger, callback)`, `PendingDictationWorker.schedule(context, id, automatic)`, `cancel(context, id)`, and `scheduleAllRecoverable(context)`.
- Consumes: the Task 1 failure model and Task 2 queue methods.

- [ ] **Step 1: Write failing retry state-machine tests**

Use only synthetic WAV/provider fixtures. Assert automatic cloud work uses `NetworkType.CONNECTED`, unique name `openwisper-pending-<id>`, exponential backoff, one active claim, stale-lease recovery, success exactly once locally, transient failure remains automatically eligible, permanent failure remains manual-only, missing/deleted files cannot retry, Delete during an active request blocks late completion, and no local dictation is routed to the cloud queue. Include the unavoidable timeout-after-provider-processing case and assert it still produces only one local transcript/delivery result.

- [ ] **Step 2: Run focused tests and observe failure**

Run: `./gradlew.bat testDebugUnitTest --tests "com.edib.openwhispr.PendingRetryPolicyTest" --no-daemon`

Run the isolated `PendingRetryIntegrationTest` on the connected device.

Expected: FAIL because the coordinator/worker do not exist.

- [ ] **Step 3: Implement the common coordinator and worker**

Use a synchronous worker/coordinator boundary so `doWork()` cannot return before OkHttp completes. Resolve current selected provider credentials at execution time; read audio only after a successful token lease. Resolve the current dictionary/snippets/custom instructions while preserving captured language, cleanup-requested, and tone behavior. If cleanup fails, complete with the existing safe original/expanded fallback rather than retaining audio. Return worker success after persisting a permanent error, retry only for transient failures, and cancel unique work on Delete. Every state transition and completion must match both ID and claim token.

- [ ] **Step 4: Route immediate cloud failures into the queue**

In `stopAndTranscribe`, persist the WAV and captured metadata before starting the first cloud request, then invoke the same coordinator used by later retries. Keep the pending item hidden from normal Home rendering while its first claim is active; on failure expose it with a concise toast that the recording is safe on Home. On immediate success atomically save history/remove the row, then delete audio. Do not enqueue silence, cancellation, local transcription, or a failed local start. Schedule automatic work only when `retryAutomatically` is true.

- [ ] **Step 5: Extend retention**

Have `RetentionWorker` call `PendingDictationRepository.expire(now)` and orphan sweep independently of the optional audio-retention preference. Request a one-time retention run on app launch and after enqueue.

- [ ] **Step 6: Run retry tests and existing dictation lifecycle tests**

Run the commands from Step 2 plus `OfflineDictationLifecycleIntegrationTest` and `BubbleInteractionIntegrationTest`.

Expected: PASS; no duplicate history/events and no local-to-cloud fallback.

- [ ] **Step 7: Commit retry execution**

Commit message: `Retry pending dictations safely`

---

### Task 4: Clipboard and completion notification

**Files:**
- Create: `app/src/main/kotlin/com/edib/openwhispr/PendingDictationDelivery.kt`
- Modify: `app/src/main/AndroidManifest.xml` only if the existing notification declaration needs no change (otherwise leave it untouched)
- Modify: `app/src/main/res/values/strings.xml`
- Create: `app/src/androidTest/kotlin/com/edib/openwhispr/PendingDictationDeliveryTest.kt`

**Interfaces:**
- Produces: `PendingDictationDelivery.deliver(context, id, text)` and notification channel `openwisper_pending_results`.
- Consumes: successful coordinator output and the existing monochrome notification icon.

- [ ] **Step 1: Write failing delivery tests**

Assert delivered text is copied as ordinary visible clipboard text (not sensitive/password content), notification content contains no transcript body, notification opens Home on both cold launch and `onNewIntent`, denied notification permission does not fail completion, and repeated delivery for the same ID replaces rather than duplicates its notification.

- [ ] **Step 2: Run delivery test and verify failure**

Build/run isolated `PendingDictationDeliveryTest` on the connected device.

Expected: FAIL because delayed delivery does not exist.

- [ ] **Step 3: Implement delivery**

Use `ClipboardManager.setPrimaryClip(ClipData.newPlainText("OpenWisper transcript", text))` without sensitive extras. Create a default-importance result channel and a stable per-ID notification whose title is `Transcript ready` and body is `Copied to clipboard · Tap to view on Home`. Catch notification permission/security failure without rolling back saved history or clipboard delivery.

- [ ] **Step 4: Connect delivery after successful commit**

Call delivery only after the history record is durable and pending completion succeeds. Never call accessibility text injection from the worker/coordinator.

- [ ] **Step 5: Run delivery and clipboard regression tests**

Run `PendingDictationDeliveryTest` and existing `ClipboardFallbackIntegrationTest`.

Expected: PASS; clipboard preview displays transcript words rather than password dots.

- [ ] **Step 6: Commit delivery**

Commit message: `Deliver recovered transcripts to clipboard`

---

### Task 5: Home pending cards and manual actions

**Files:**
- Modify: `app/src/main/kotlin/com/edib/openwhispr/HomeHistoryScreen.kt`
- Modify: `app/src/main/kotlin/com/edib/openwhispr/MainActivity.kt`
- Modify: `app/src/main/kotlin/com/edib/openwhispr/ModernUi.kt` only for a matching retry/status icon mapping if needed
- Create: `app/src/main/res/drawable/ic_ui_retry.xml`
- Create: `app/src/androidTest/kotlin/com/edib/openwhispr/PendingDictationHomeTest.kt`

**Interfaces:**
- Consumes: `PendingDictationRepository.list()`, coordinator Retry, and worker cancel/Delete.
- Produces: accessible pending cards tagged `pending-dictation-<id>` with retry/delete controls and a concrete `PendingDictationChanges` in-process observer.

- [ ] **Step 1: Write failing Home UI tests**

Seed synthetic metadata with an empty harmless WAV fixture. Assert newest pending cards appear before transcripts, show `Not transcribed`, time, duration and safe status, manual Retry changes to `Retrying…`, Delete requires confirmation and removes card/file/work, configuration failures remain visible, and successful worker state refresh replaces the pending card with a normal transcript card.

- [ ] **Step 2: Run the isolated Home test and verify failure**

Build/run `PendingDictationHomeTest` on the connected device.

Expected: FAIL because Home does not query pending items.

- [ ] **Step 3: Implement pending-card rendering**

Query pending records off the UI thread, render them in the existing OpenWhispr light-mode card style, use the licensed/current typography and matching outline icons, keep controls inline and uncluttered, and provide content descriptions for status, Retry, and Delete. Disable Retry while claimed; keep Delete available with confirmation.

- [ ] **Step 4: Add refresh signaling**

Emit `PendingDictationChanges.notifyChanged()` after enqueue/state/success/delete and register/unregister an in-process listener with the Home screen lifecycle. Do not use `LocalBroadcastManager`. Also refresh on Activity resume so process restart and notification navigation always show current state.

- [ ] **Step 5: Run Home and history regressions**

Run `PendingDictationHomeTest`, `HistoryDetailIntegrationTest`, and `HistoryRepositoryTest`.

Expected: PASS with unchanged normal transcript inline actions and search.

- [ ] **Step 6: Commit Home UI**

Commit message: `Show and retry failed dictations on Home`

---

### Task 6: Verification, documentation, release, and device handoff

**Files:**
- Modify: `app/build.gradle.kts`
- Modify: `README.md`
- Create: `docs/testing/openwisper-0.2.7.md`
- Modify: `HANDOFF-OPENWHISPR-REDESIGN.md`
- Modify: `scripts/test-device.ps1`

**Interfaces:**
- Consumes: all preceding tasks.
- Produces: versioned, signed, optimized APK and reproducible verification record.

- [ ] **Step 1: Add focused device suites**

Add named script groups for pending persistence, automatic constrained retry, manual retry/delete, clipboard/notification delivery, and seven-day cleanup. Fixtures must contain synthetic silence/tones or public test speech only and must remove themselves.

- [ ] **Step 2: Run the full local verification matrix**

Run: `./gradlew.bat testDebugUnitTest assembleDebug assembleDebugAndroidTest lintDebug assembleRelease lintRelease --no-daemon`

Expected: all JVM tests, APK builds, and both lint variants pass.

- [ ] **Step 3: Run isolated device tests before any live provider check**

On the connected Pixel or Redmi, run persistence/restart, claim concurrency, Delete, expiry, clipboard, notification-permission denial, Home rendering, existing bubble gesture/processing, and insertion regressions. Preserve existing app data and all unrelated accessibility services.

- [ ] **Step 4: Perform one explicit live recovery trial**

With the user's configured provider and permission, record a non-sensitive fixed English sentence, force a recoverable network failure, verify its pending card survives process restart, restore connectivity, verify one automatic retry, clipboard delivery, normal Home transcript, notification, and immediate audio deletion. Do not print keys, response bodies, or user history.

- [ ] **Step 5: Document and version**

Bump to `0.2.7` / versionCode `10`, document the behavior and privacy model, record exact test commands/results and device serial/model without user content, and explain the seven-day failed-audio limit in README and Settings privacy copy.

- [ ] **Step 6: Build, sign, and verify the optimized APK**

Sign with the existing private release process, run `apksigner verify` and `zipalign -c -P 16 4`, compute SHA-256 and byte size, install with `adb install -r` to preserve data, and confirm installed package version/digest.

- [ ] **Step 7: Publish and verify release metadata**

Push the reviewed implementation branch, publish `v0.2.7-preview`, upload canonical `OpenWisper-0.2.7-android.apk`, and independently verify GitHub asset state, exact byte size, and SHA-256 digest before claiming publication.

- [ ] **Step 8: Commit documentation**

Commit message: `Document pending dictation recovery release`
