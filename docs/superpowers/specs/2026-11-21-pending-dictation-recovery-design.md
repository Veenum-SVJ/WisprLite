# Pending Dictation Recovery Design

## Intent

OpenWisper must not lose a cloud dictation merely because the phone temporarily has no usable network, a request times out, or the provider has a temporary server failure. A failed recording remains recoverable from Home, retries automatically when connectivity returns, and can always be retried or deleted manually.

## User-visible behavior

- A retryable transcription failure creates a **Not transcribed** Home card immediately.
- The card shows recording time, duration, a concise failure status, **Retry**, and **Delete**.
- Retry runs automatically after Android reports a usable network connection. It is constrained and backed off so it cannot loop continuously or repeatedly charge the provider.
- **Retry** is always available for a stalled or previously failed automatic attempt.
- A successful delayed transcription is saved in normal transcript history, copied to the Android clipboard, and announced through a **Transcript ready — copied to clipboard** notification.
- Delayed results are never inserted into the currently focused app because the user may have moved elsewhere.
- The completed Home transcript retains the normal inline Copy and Delete controls.
- Successful retry deletes the temporary audio immediately. Manual deletion deletes the database entry and its audio atomically from the user's perspective.
- An unresolved recording expires after seven days; expiry deletes both metadata and audio.
- Local-model failures remain unchanged in this release and never switch to cloud transcription. Pending recovery applies to cloud dictation only.

## Privacy and storage

- Pending audio is stored only in OpenWisper's app-private files directory, under a dedicated `pending-dictations` directory.
- Filenames are opaque UUIDs and never contain transcript text, app names, provider names, or credentials.
- API keys remain exclusively in the existing secure credential storage and are never copied into pending-job metadata or WorkManager input data.
- Pending metadata stores only the information required to retry faithfully: ID, creation time, duration, audio filename, cleanup requested flag, language profile, tone, retry state, safe error category, attempt count, last-attempt time, claim token, and claim expiry.
- The pending item uses the currently selected compatible provider and current API key at retry time. If the provider is absent or misconfigured, the card remains pending with an actionable configuration error.
- The normal optional audio-retention preference remains independent. Its `recordings` directory is not used as the pending queue and turning optional retention off must not delete recoverable pending jobs before their seven-day expiry.

## Failure classification

Only recoverable failures create or retain a pending item:

- no usable network or DNS/connectivity failure;
- socket timeout or connection interruption;
- provider HTTP 408, 425, 429, and 5xx;
- temporary invalid/empty provider response, retained for manual retry.

Permanent configuration failures remain visible but do not automatically retry until the user changes configuration or taps Retry:

- missing API key or selected provider;
- invalid URL/model configuration;
- HTTP 400, 401, 403, or 404.

Silence/no-speech and user cancellation do not create pending items. A deliberate Delete never recreates the job.

## Architecture

### Persistent queue

Upgrade the existing SQLite history database and add a `pending_dictations` table. A focused `PendingDictationRepository` owns metadata transitions and file lifecycle. Before the first cloud request, the repository writes WAV audio to a temporary file, closes and syncs it, renames it into place, and only then inserts metadata. Failed insertion removes the file. Normal successful requests therefore leave no lasting audio, while process death during a request remains recoverable. Token-bound claim leases prevent overlapping worker and manual retries; an expired lease can be reclaimed after process death.

### Retry execution

`PendingDictationWorker` uses WorkManager with `NetworkType.CONNECTED`, exponential backoff, and unique work per dictation. The initial request, connectivity-triggered work, and manual Retry all call the same coordinator. The coordinator reads the private WAV file, resolves current provider credentials, transcribes it, optionally performs the cleanup captured when recording began, then atomically commits the successful transcript/event and pending-row removal in one database transaction before deleting the audio.

Automatic retry is scheduled only for recoverable network/provider failures. Manual retry can run immediately and surfaces configuration errors without converting them into a retry loop. Missing provider/key and invalid request construction remain visible as manual-only pending cards. Completion and failure updates require the matching claim token, so Delete during an active request makes a late callback harmless. The app guarantees one concurrent claim and one local history/delivery result; it cannot guarantee that a provider will not charge twice if a response is lost after the provider already processed a timed-out request.

### Completion delivery

The worker saves a normal `DictationRecord`, places its delivered text on the Android clipboard without marking it sensitive, and posts a completion notification with an explicit Home destination handled on cold launch and `onNewIntent`. Notification permission failure does not affect persistence or clipboard delivery. Statistics are recorded exactly once through the token-guarded atomic completion path.

### Home integration

Home queries pending cards before normal transcript cards, ordered newest first. Active retry shows **Retrying…** with controls disabled except Delete; recoverable failure shows Retry and Delete. A concrete in-process observer notifies the visible Home screen after worker/manual transitions, with refresh-on-resume as the process-restart fallback. Pending audio is not playable in this version; recovery, copying the resulting text, and deletion are the scope.

### Retention

The daily retention worker deletes pending items older than exactly seven days and removes orphan files in the pending directory. A run is also requested at app launch and after queue insertion. Successful completion and manual deletion perform immediate file removal; a later sweep repairs any interrupted cleanup.

## Constraints and non-goals

- Android 11 / API 30 remains the minimum.
- No cloud fallback from local mode and no local-model retry queue in this release.
- No delayed insertion into another app.
- No user-visible audio player, export, sharing, or permanent failed-audio archive.
- No continuous network listener or foreground retry service; WorkManager supplies durable constrained execution.
- No API credentials, user audio, or transcript text may appear in logs, test fixtures, WorkManager input, notifications, or public repository artifacts.
- Existing transcript history, provider profiles, local models, accessibility behavior, updater, and optional audio retention must remain compatible.

## Acceptance criteria

1. A synthetic network failure leaves one recoverable Home card and one private WAV file across process restart.
2. Network-constrained automatic work transcribes the item once connectivity is available without concurrent requests for the same valid claim; stale leases recover after process death.
3. Manual Retry and automatic retry share the same state machine and cannot run concurrently for one item.
4. Success creates exactly one history/statistics record, copies delivered text, posts a notification when permitted, and removes pending metadata/audio.
5. Failed cleanup preserves and delivers the successfully transcribed original/expanded text according to the existing safe fallback behavior.
6. Delete removes the pending card and audio and cancels its unique background work.
7. Seven-day expiry removes unresolved metadata/audio and orphan cleanup is safe.
8. Permanent provider errors stay visible and do not form an automatic retry loop.
9. Silence, cancellation, and successful immediate transcription never create pending items.
10. Database upgrades from both v1 and v2 preserve existing history/snippets and create the v3 queue.
11. A late callback after Delete or an expired/replaced claim cannot create history, clipboard output, or a notification.
12. Existing unit, lint, instrumentation, optimized-build, and on-device dictation checks continue to pass.
