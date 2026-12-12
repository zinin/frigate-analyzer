---
paths: "modules/core/**/pipeline/**,modules/core/**/facade/**,modules/core/**/task/**"
---

# Pipeline Architecture

Coroutine-based producer-consumer pattern using Kotlin Channels.

## Components

| Component | Location | Purpose |
|-----------|----------|---------|
| FrameAnalysisPipeline | `core/pipeline/frame/` | Orchestrates entire lifecycle |
| FrameExtractorProducer | `core/pipeline/frame/` | Extracts frames via detection servers |
| ChangedFrameDetector | `core/pipeline/frame/` | Which frames of a daylight recording differ from its first frame |
| FrameAnalyzerConsumer | `core/pipeline/frame/` | Sends frames to detection servers |
| RecordingTracker | `core/pipeline/frame/` | Thread-safe state management |
| RecordingState | `core/pipeline/frame/` | Per-recording state data class |
| FrameTask | `core/pipeline/frame/` | Frame processing task data class |
| RecordingProcessingFacade | `core/facade/` | Orchestrates save + notify + visualize; creates the event's lazy storyboard shared by the judge and the description; when the judge bean exists, hands the candidate to it and does not send itself |
| JudgeCoroutineScope | `core/judge/` | IO + SupervisorJob for `NotificationJudgeService`; `@PreDestroy` cancels in-flight jobs |

## FrameAnalysisPipeline

- Creates buffered channel (configurable capacity)
- Spawns N producer coroutines for parallel extraction
- Spawns M consumer coroutines based on server capacity (min: configurable)
- Coordinates graceful shutdown

## FrameExtractorProducer

- Queries DB for unprocessed recordings in batches (configurable)
- Sends frame extraction requests to detection servers
- Keeps each frame's `timestamp` from vision-api as `FrameData.offsetSeconds` (seconds from the start of the recording, `toFrameData`) — the only record of when a frame was taken once the list is renumbered; the event storyboard places detections on its timeline with it, and the AI description and the LLM judge time their frames by it
- Marks the frames that differ from the first one (`ChangedFrameDetector`, on `Dispatchers.Default`) in `FrameTask.changed`; the extraction INFO line says how many — see "Changed Frames" in `configuration.md`
- Registers recordings with RecordingTracker
- Configurable idle/error delays between batches

## FrameAnalyzerConsumer

- Multiple consumers (min-consumers to N based on server capacity)
- A changed frame goes straight to the good model (`DetectionPostProcessor.processChanged`), the others through the default → good cascade
- Reads frame files, sends to detection servers via DetectionPostProcessor
- Tracks completion/failure via RecordingTracker
- Calls RecordingProcessingFacade when all frames processed
- Cleans up temporary frame files

## RecordingTracker

- Thread-safe state for in-flight recordings
- Tracks pending/completed/failed frames per recording
- Aggregates detection results
- Determines when recording is fully processed

## RecordingProcessingFacade

- Saves processing results to DB
- Orchestrates frame visualization for notifications
- After a positive tracker decision creates one `RecordingStoryboard` for the event (whenever the
  storyboard builder exists) and hands it to both the judge candidate and the description supplier.
  Creating it reads no video: the grid is built later by its first consumer — the judge, after its
  runtime-switch, snooze, recipient, context and rate-limit checks, or the description supplier —
  never on the pipeline consumer. See "Storyboard" in `ai-description.md`.
- When `application.ai.judge.enabled=true`, hands the candidate to `NotificationJudgeService.submit`
  and returns (the pipeline consumer waits neither for the storyboard nor for the model; send-or-not
  happens inside the judge on `JudgeCoroutineScope`). Without that bean, sends the Telegram
  notification itself.
  Beyond `APP_AI_JUDGE_MAX_IN_FLIGHT` candidates in memory, `submit` sends the recording unjudged
  from the consumer's own coroutine rather than queueing another one — that bounds memory and puts
  the back-pressure back where it was before the judge. See "Two different limits" in
  `ai-description.md`.

## File Watching & Startup

| Task | Location | Purpose |
|------|----------|---------|
| WatchRecordsTask | `core/task/` | Coroutine supervisor that drives WatchRecordsLoop; owns lifecycle, backoff, health state |
| WatchRecordsLoop | `core/task/` | Stateless logic of a single iteration: poll + handle ENTRY_CREATE + re-list on OVERFLOW + periodic cleanup |
| WatchRecordsTaskHealthIndicator | `core/task/` | HealthIndicator that exposes task state via `/actuator/health` |
| FirstTimeScanTask | `core/task/` | One-off startup backfill of `.mp4` files already on disk, bounded by `FIRST_SCAN_PERIOD` (defaults to `WATCH_PERIOD` truncated to whole days; the window is whole days in UTC); disabled by default — run the backfill with `DISABLE_FIRST_SCAN=false`. Prunes out-of-window date subtrees the same way `registerAllDirs` does and reuses the walk's own file attributes (no per-file re-stat) — those attributes come from a walk without `FOLLOW_LINKS`, so a symlinked `.mp4` is no longer indexed, unlike the old `Files.walk(...).filter { isRegularFile }` which followed links (theoretical here: Frigate creates no symlinks). Per-file failures are counted and skipped, not fatal — the previous `.catch {}` on the outer flow terminated the whole scan on the first bad file. `indexed` means create-or-find: a re-run over an already indexed window finishes but logs ~52k "Recording already exists" warnings. `failed` covers both phases (unreadable entries the walk skipped + files whose parse or create-or-find threw); per-entry WARNs collapse into one summary after `FAILURE_LOG_LIMIT = 100`. Before widening the window, note that the walk materializes the whole file list before processing: peak memory is proportional to the file count in the window. Count UTC dates, not days of duration — `P1D` is today **and** yesterday, i.e. two dates × three cameras × 8 640 ten-second segments ≈ 52k `ScanFile` records at the default (~10 MB at roughly 200 bytes per record), and on the order of 800k for a `P30D` window (31 dates) — about 150 MB — on a 3.2M-file volume, whose ~124 dates are the real ceiling at roughly 600 MB. `FIRST_SCAN_PERIOD` deliberately has NO upper bound (recovering a long outage is a legitimate reason to widen it, and a hard cap would only swap one way of losing the gap for another); a window wider than `WIDE_SCAN_WINDOW_DAYS = 7` logs a WARN naming it when the scan starts. Logic lives in `scan()`; `run()` is a detached fire-and-forget launch — TODO: the scope is not cancelled on shutdown (known, out of scope), which is exactly why tests drive `scan()` directly. |
| StartupTelegramNotifier | `core/application/` | Sends owner one Telegram message on ApplicationReadyEvent (indirect restart-frequency signal) |

### Selective watching

WatchRecordsLoop uses selective watching to limit monitored directories:
- Only directories within `WATCH_PERIOD` are monitored (date extracted from Frigate's `YYYY-MM-DD` structure)
- The root recordings directory is always watched to catch new date directories
- A periodic cleanup removes expired watch keys based on `WATCH_CLEANUP_INTERVAL`

`registerAllDirs` walks the directory tree explicitly (iterative DFS, `LinkOption.NOFOLLOW_LINKS`)
and prunes as it goes, rather than filtering after the fact. **Watch registration happens BEFORE
`Files.newDirectoryStream(dir)` (`opendir`)**: `Files.walkFileTree` opens the directory stream before
`preVisitDirectory` runs, and on btrfs (as POSIX `readdir(3)` permits) entries created after
`opendir()` are omitted from that stream — so a subdirectory created between `opendir()` and
`dir.register()` (Frigate's `os.makedirs("HH/<camera>")` or `"YYYY-MM-DD/00/<camera>"`) was missed
by both the walk and inotify, blinding a camera (or all cameras at `00:00 UTC`) for an entire hour.
Registering first closes that gap: anything created before `register()` already exists when
`opendir()` runs, and anything created after `register()` emits `ENTRY_CREATE`. Three rules govern
each visited directory:
- `depthFromRoot(dir) > CAMERA_DEPTH` (reachable only when `runIteration` passes a deep `start`)
  skips the subtree **without registering**: nothing below a camera directory ever holds a
  watch key, from either call path — such a key would silently vanish after the WatchService is
  recreated.
- `isPrunableDate` (fail-CLOSED, `RecordingsTree.kt`) skips a date outside the window. It is
  deliberately not `!isWithinWatchPeriod` (fail-OPEN) — the root's date never extracts, and
  pruning the root would blind the watcher to new date directories.
- `depthFromRoot(dir) >= CAMERA_DEPTH` stops descent after registering the camera directory.
  Below it there are only `.mp4` files, and the watch key on the camera directory is what
  delivers ENTRY_CREATE. **`RegistrationResult.visitedFiles == 0` is the observable
  invariant: no recording file is ever enumerated during registration**, and the log line shows it
  directly (`... visited 320 entries (0 files, 0 failed) in 41ms`).

Registration itself never lists files, but a runtime sub-walk is followed by a catch-up. Frigate
creates `HH/<camera>/` and drops the first segment into it before the watch key on that directory
exists, so that file never produces ENTRY_CREATE — the first segment of an hour used to go missing
this way. After a `runIteration` sub-walk, `indexExistingRecordings` lists the direct `.mp4`
children of every camera directory the walk registered for the first time
(`RegistrationResult.newCameraDirs`) and indexes them create-or-find, the same way as a file event;
one lookup per directory (`findExistingFilePaths`) first skips the paths the database already has,
and a failed lookup leaves every file to create-or-find. The startup walk and a WatchService re-creation (both in `WatchRecordsTask.ensureWatchService`)
ignore the list, so nothing is enumerated there. One INFO `Catch-up: indexed N recordings already
present in <dir>` per directory that held files; a failed file is a WARN and one `eventFailures`
(per-file WARNs collapse after `FAILURE_LOG_LIMIT = 100`), an unlistable directory counts once. A
file created between the registration and the listing arrives twice — through the listing and as
an event — and costs one `Recording already exists` WARN.

`OVERFLOW` re-lists the directory whose key overflowed (`recoverLostEvents`). The JDK keeps at most
512 pending events per watch key; past that it drops **all** pending events of the key, queues one
OVERFLOW and folds every later event into its count until the key is polled. So an OVERFLOW comes
alone in its batch, and everything created since the previous poll has to come from a listing. Frigate
itself creates one file per ten-second segment — at most 360 per camera-hour directory — but a copier
that writes under a temporary name and renames creates two events per file, so a watcher that falls
behind such a copy can overflow. A camera directory is listed the way a new one is; a directory above
it is walked again, which registers the subdirectories whose ENTRY_CREATE was lost and lists the camera
directories among them. A recording the re-list indexes counts in `eventsProcessed`, as its lost
ENTRY_CREATE would have, and a failed re-list in `eventFailures`. WARN `Watch events lost (OVERFLOW)
in <dir>: re-listing it` marks it, and the catch-up's INFO says how many recordings came back. A file
created between the poll and the listing is indexed by the listing and then arrives as ENTRY_CREATE in
the key's next batch, costing one `Recording already exists` WARN, as in the catch-up. The kernel's
`IN_Q_OVERFLOW` reaches every key: every camera directory in the window is then listed once — a walk
lists only the ones it registers for the first time — and the directories above them are walked again.
At the default `WATCH_PERIOD` that is two days of recordings, one listing and one lookup per camera
directory. Temporary names themselves (`.name.XXXXXX`, `*.part`, anything not ending in `.mp4`) are skipped
silently on both paths — an ENTRY_CREATE for one is neither processed nor a failure.

The cutoff is computed once per traversal so a walk crossing midnight cannot apply two different
windows. A date directory whose first path segment under the root is not the date itself triggers a
WARN (`isDateAtUnexpectedDepth`) — once per TRAVERSAL, not once per process: the flag is a local of
`registerAllDirs`, so a misconfigured root warns again on every startup walk and on every
`runIteration` sub-walk. The typical cause is `FRIGATE_RECORDS_FOLDER` pointing
one level above the recordings root, which would otherwise silently stop camera registration.

Operator notes: the registration log line changed from `Registered N directories, skipped 11638 old
directories` to `Registered N dirs, pruned 122 date subtrees, visited 320 entries (0 files, 0 failed)
in Xms`.
`pruned` counts whole date **subtrees**, not directories one by one — the number dropping by two
orders of magnitude is expected, not a regression. Before relying on the old line, check no external
log parsing is tied to its format. Symlinks inside the recordings tree are unsupported: the walk
does not follow them and they no longer acquire watch keys.

Error policy — strict root, soft-but-visible subtrees. A failure of the START itself (missing or
unreadable root: `readAttributes`/`register`/`newDirectoryStream` rethrows; root that is a plain
file or symlink: `NotDirectoryException`; root that opened and then broke mid-iteration — a stale
NFS handle, a volume pulled under the walk: `DirectoryIteratorException` cause rethrown) stays fatal
and lands in the supervisor's backoff-and-retry — an empty "successful" registration can never leave
health stuck DOWN. An unreadable or vanished SUBDIRECTORY — a per-entry failure (`AccessDeniedException`,
`NoSuchFileException`, `NotDirectoryException`) from `register()`, or any `IOException` from
opening `newDirectoryStream()` or calling `readAttributes()` on a non-start entry — is counted in
`RegistrationResult.failed`, logged (per-entry WARNs collapse into one summary after
`FAILURE_LOG_LIMIT = 100`) and skipped — accepted observable degradation instead of a permanent
retry loop over one broken directory (if `register()` succeeded before `newDirectoryStream()`
failed to open, the newly acquired watch key is cancelled and rolled back).
Every caller discards `RegistrationResult.failed`, so it reaches neither health nor the backoff
progression — "observable" means the log line only. The downstream consequence, a camera whose
recordings stop being indexed, is what the signal-loss monitor alerts on. A watch-service-level
failure of `dir.register(...)` itself (e.g. inotify `ENOSPC`) still aborts the walk and lands in the
supervisor's backoff-and-retry, as before.

WatchRecordsLoop parses `.mp4` filenames to extract camera ID, date, time, timestamp.

### Supervision

WatchRecordsTask runs the loop on a dedicated `Dispatchers.IO.limitedParallelism(1)` coroutine (lifecycle via `@EventListener(ApplicationReadyEvent)` / `@PreDestroy`):
- Any non-cancellation exception is logged at ERROR, then exponential backoff (5s → 60s, capped). `currentBackoff` resets to 5s after `SUCCESSES_TO_RESET_BACKOFF=5` consecutive successes after a failure.
- `ClosedWatchServiceException` triggers WatchService recreation in the next iteration (`registeredDirs` is cleared and re-registered from scratch).
- `CancellationException` propagates cleanly — no backoff, no failure-bookkeeping.

All supervision thresholds (`INITIAL_BACKOFF`, `MAX_BACKOFF`, `SUCCESSES_TO_RESET_BACKOFF`, `HEALTH_STALENESS`) are hardcoded constants in `WatchRecordsTask.kt` — by intent (single-deployment project, no operator-tuning expected).

### Health (passive signal, no automatic restart)

WatchRecordsTaskHealthIndicator exposes `watchRecordsTask` component in `/actuator/health` with one of:
- **UP** — supervisor running normally, last successful iteration within `HEALTH_STALENESS=2m`, or just started up.
- **OUT_OF_SERVICE** — in backoff after one or more consecutive failures (transient).
- **DOWN** — supervisor coroutine not active, OR no successful iteration for longer than `HEALTH_STALENESS` while failures keep happening (permanent).

`/actuator/health` aggregation propagates DOWN → docker healthcheck returns non-200 → after `retries=3 × interval=30s ≈ 90s` docker marks the container `unhealthy`. **This does NOT trigger an automatic restart** — `restart: unless-stopped` in plain docker compose reacts only to `exited`/non-zero exit codes, not to `unhealthy`. Self-healing would require either `System.exit(...)` from within the application on sustained DOWN, or an autoheal sidecar (`willfarrell/autoheal`) in docker-compose; both are explicitly out of scope (see iter-1 review §D1). Operator must monitor `docker ps` and the actuator endpoint and run `docker restart` manually.

### Startup notification

StartupTelegramNotifier listens for `ApplicationReadyEvent` and sends the bot owner one plain-text message containing version, commit hash, build time, and current timestamp. Since there is no automatic restart on DOWN, this message arrives only on manual `docker restart`/deploy or JVM-level fatal exit (e.g. OOM). Treat it as a sanity signal that the container has actually come up — not as a restart-frequency metric. Gated by `@ConditionalOnProperty(application.telegram.enabled=true)` AND `@Profile("!test")` — no-op when Telegram is disabled or running under test profile. Failures during send are caught and logged at WARN; they do NOT prevent application startup.

## Signal-Loss Monitor

| Component | Location | Purpose |
|-----------|----------|---------|
| SignalLossMonitorTask | `core/task/` | `@Scheduled(fixedDelay=SIGNAL_LOSS_POLL_INTERVAL)` poller; runs per-camera state machine, dispatches Loss/Recovery alerts |
| SignalLossDecider | `core/task/` | Pure state-machine: input (lastRecording, now, threshold, activeWindow) → action (none/loss/recovery) |
| CameraSignalState | `core/task/` | Sealed Healthy/SignalLost data class kept in `ConcurrentHashMap<camId, state>` |
| SignalLossProperties | `core/config/properties/` | Bound to `application.signal-loss.*`; startup validation enforces `activeWindow > threshold + startupGrace` |
| SignalLossTelegramGuard | `telegram/config/` | Startup-time guard that fails fast when `signal-loss.enabled=true` but `telegram.enabled=false` |

Activation is gated by `@ConditionalOnProperty(application.signal-loss.enabled=true, matchIfMissing=false)` so test contexts that don't load `application.yaml` keep the feature off. The task `@DependsOn("signalLossTelegramGuard")` so the conflict guard runs first. Per-user/global opt-out is mediated via `telegram_users.notifications_signal_enabled` and `app_settings.notifications.signal.global_enabled`.

## Object Tracker (notification dedup)

| Component | Location | Purpose |
|-----------|----------|---------|
| ObjectTracksCleanupTask | `core/task/` | `@Scheduled` cleanup of `object_tracks` rows with `updated_at < now() - NOTIFICATIONS_TRACK_CLEANUP_RETENTION` (`updated_at` is server time of the last insert or match) |

Tracker logic (clustering same-class detections, IoU matching across recordings, TTL refresh) lives in the service module; `object_tracks` schema is documented in `database.md`. The facade calls into the tracker before deciding whether to enqueue a Telegram notification.

## Configuration

| Variable | Default | Purpose |
|----------|---------|---------|
| `PIPELINE_FRAME_BUFFER_SIZE` | 500 | Channel buffer size |
| `PIPELINE_FRAME_MIN_CONSUMERS` | 1 | Min consumer coroutines |
| `PIPELINE_FRAME_PRODUCERS_COUNT` | 6 | Producer coroutines |
| `PIPELINE_IDLE_DELAY` | 1s | Producer idle delay |
| `PIPELINE_ERROR_DELAY` | 5s | Producer error delay |
| `PIPELINE_BATCH_SIZE` | 10 | Recording batch size |

Signal-loss and object-tracker tunables live in `configuration.md` (`SIGNAL_LOSS_*`, `NOTIFICATIONS_TRACK_*`).
