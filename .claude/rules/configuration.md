---
paths: "**/application.yaml,**/application*.yml,**/application*.properties"
---

# Configuration Reference

All settings in `modules/core/src/main/resources/application.yaml`.

## Core Settings

| Variable | Default | Purpose |
|----------|---------|---------|
| `APP_PORT` | 8080 | Server port |
| `TEMP_FOLDER` | /tmp/frigate-analyzer/ | Extracted frames storage |
| `FFMPEG_PATH` | /usr/bin/ffmpeg | ffmpeg binary path; used by exports and by the event storyboard of AI descriptions and the LLM judge, which samples its tiles with it — without ffmpeg every storyboard fails with a WARN, and descriptions and the judge go on from their frames alone |
| `FFPROBE_PATH` | /usr/bin/ffprobe | ffprobe binary path; read by `VideoProbe` before an export is re-encoded to fit the Telegram limit, and by the event storyboard of AI descriptions and the LLM judge for the durations of the recording and its neighbours — without ffprobe every storyboard fails with a WARN, and descriptions and the judge go on from their frames alone. The Alpine image installs it together with ffmpeg |

## Records Watcher

Settings under `application.records-watcher` in `application.yaml`.

| Variable | Default | Purpose |
|----------|---------|---------|
| `FRIGATE_RECORDS_FOLDER` | /mnt/data/frigate/recordings/ | Frigate recordings path |
| `DISABLE_FIRST_SCAN` | true | The startup scan is an opt-in backfill (first install, index recovery); set to `false` to run it once. With it left at `true`, recordings written while the application was down are never indexed — see the downtime note below. |
| `WATCH_PERIOD` | P1D | ISO-8601 duration, how far back to watch directories. Files that appear late — copied in afterwards — are noticed only while their date is inside this window: a directory with an older date is skipped (`Skipping old directory`). |
| `FIRST_SCAN_PERIOD` | = `WATCH_PERIOD`, truncated to whole days | ISO-8601 duration, how far back the startup scan indexes files. Whole days **in UTC** (Frigate names date directories by UTC): `P0D` = today only, `P1D` = today and yesterday; an explicitly set sub-day value is rejected at startup instead of being silently truncated. Defaults to `WATCH_PERIOD` and follows it from whichever source sets it — raising `WATCH_PERIOD` widens the startup backfill too, but only across a whole-day boundary. The inherited default is truncated through `toDays()`, so a `WATCH_PERIOD` of `PT36H` (which `watchCutoff` has always read as one day) yields `P1D` here rather than failing startup, widening neither window. Every indexed file becomes a `recordings` row and enters the detection pipeline — and `P1D` means today **and** yesterday, so at three cameras and 10-second segments (8 640 files per camera per day) that is ~52 000 files. Note the validation asymmetry: `WATCH_PERIOD` must stay ≥ `P1D`; "today only" is expressible only here. |
| `WATCH_CLEANUP_INTERVAL` | PT1H | How often to clean up expired watch keys |

**Downtime gap.** With the scan disabled — the default — recordings written while the application was down are never indexed: the watcher only sees files created after it registers, and nothing catches up afterwards. Recovering such a gap is a deliberate two-variable operation: set `DISABLE_FIRST_SCAN=false` **and** `FIRST_SCAN_PERIOD` to at least the length of the outage, restart, then revert both. Size the window by UTC **dates**, not hours: `P1D` reaches back to yesterday only, so a ~30-hour outage recovers fully under `P1D` when it straddles two UTC dates and needs `P2D` when it straddles three. The backfill replays that whole window through the detection pipeline and therefore through Telegram notifications.

Every `RecordsWatcherProperties` field except `folder` has a Kotlin default (`folder` has none — it is the one value that must come from configuration), and `first-scan-period` was appended as the **last** constructor parameter — never call the constructor positionally, only with named arguments.

`first-scan-period` in `application.yaml` deliberately has an **empty** default (`${FIRST_SCAN_PERIOD:}`): an empty value binds to `null`, so the Kotlin default `firstScanPeriod = Duration.ofDays(watchPeriod.toDays())` takes over and sees the already-resolved `watch-period` — from env, a profile yaml, a CLI argument or a relaxed name alike. The line itself still has to exist, otherwise the short `FIRST_SCAN_PERIOD` variable would not bind at all.

The reference form (`${FIRST_SCAN_PERIOD:${application.records-watcher.watch-period}}`) does not work here: relaxed name mapping is guaranteed for `@ConfigurationProperties` binding but not for placeholder resolution, and `RecordsWatcherPropertiesBindingTest` showed such a reference returning `P1D` from the yaml itself instead of the `APPLICATION_RECORDSWATCHER_WATCHPERIOD` override. `reappear-gap` below uses the reference form safely only because its target property has no hyphen to strip; do not copy that form into a property whose name contains one.

## Actuator

| Variable | Default | Purpose |
|----------|---------|---------|
| `HEALTH_SHOW_DETAILS` | always | `management.endpoint.health.show-details`. With `never` (Spring Boot's own default) `/actuator/health` returns a bare status, and `WatchRecordsTask.computeHealth`'s `reason`, `registeredDirs` and `lastSuccessfulRegistrationAt` are discarded — which is why a 9-minute registration stall had to be diagnosed from logs. `always` exposes them to anyone who can reach the published port. `registeredDirs` is only a count (`registeredDirs.size`, an `Int`), but filesystem paths still leak two other ways: `lastFailure` carries the exception message verbatim (first 500 chars), which normally names the path that failed, and Spring's own `diskSpace` contributor publishes a filesystem path of its own — the JVM working directory (`/application` in this image), not the data directory. Accepted for a single deployment behind a closed perimeter; switch to `never`/`when-authorized` otherwise. The loosened default (Spring's own is `never`) was put to the repository owner during the external review of `perf/watch-records-registration` and accepted on 2026-08-03: what leaks is paths and timestamps, not credentials, and `/actuator/env` stays closed because `management.endpoints.web.exposure` is not overridden. That acceptance is conditional on the published port staying inside the LAN — there is no authentication of any kind here, so if `HOST_PORT` is ever forwarded outside it, bind the publication to loopback (`127.0.0.1:${HOST_PORT}:8080` in `docker-compose.yml`) rather than relying on this row. Spring's relaxed binding also honours `MANAGEMENT_ENDPOINT_HEALTH_SHOWDETAILS`; set only one of the two variables. |

## Database

| Variable | Default | Purpose |
|----------|---------|---------|
| `DB_HOST` | localhost | PostgreSQL host |
| `DB_PORT` | 5432 | PostgreSQL port |
| `DB_NAME` | frigate_analyzer | Database name |
| `DB_USER` | frigate_analyzer_rw | Username |
| `DB_PASS` | frigate_analyzer_rw | Password |

## HTTP Client

| Variable | Default | Purpose |
|----------|---------|---------|
| `CONNECTION_TIMEOUT` | 10s | Connection timeout |
| `READ_TIMEOUT` | 30s | Read timeout |
| `WRITE_TIMEOUT` | 30s | Write timeout |
| `RESPONSE_TIMEOUT` | 30s | Response timeout |

## Detection

| Variable | Default    | Purpose |
|----------|------------|---------|
| `DETECT_DEFAULT_CONFIDENCE` | 0.6        | Confidence threshold |
| `DETECT_DEFAULT_IMG_SIZE` | 2016       | Default image size |
| `DETECT_DEFAULT_MODEL` | yolo26s.pt | Default YOLO model |
| `DETECT_GOOD_MODEL` | yolo26x.pt | High-quality YOLO model |
| `DETECT_CHANGED_FRAMES_ENABLED` | true | Frames of a daylight recording that differ from its first frame go straight to `DETECT_GOOD_MODEL` — see "Changed Frames" |
| `DETECT_RETRY_DELAY` | 500ms      | Retry delay on failure |
| `DETECT_FRAME_TIMEOUT` | 60s        | Single frame detection timeout |
| `DETECT_FRAME_EXTRACTION_TIMEOUT` | 5m         | Frame extraction timeout |
| `DETECT_VISUALIZE_TIMEOUT` | 60s        | Visualization timeout |
| `DETECT_HEALTH_CHECK_TIMEOUT` | 5s         | Health check timeout |
| `DETECT_HEALTH_CHECK_INTERVAL` | 30s        | Health check interval |

### Frame Extraction

`/extract/frames` of vision-api 3.0 selects frames by motion: a grid every `DETECT_MAX_GAP` seconds, plus every frame whose largest changed region exceeds `DETECT_MOTION_THRESHOLD` of the frame area. Frame 0 is always among them, so a successful answer never carries an empty frame list. Every default below mirrors the server's own, and every range is the server's: a value outside it comes back as 422, which `FrameExtractorProducer` turns into a recording marked processed-with-error — the validation fails the boot instead. Expect more frames per recording than 2.x returned (4.71 against 2.07 on the corpus these cameras produced) and a proportional rise in detection load: the pipeline sends one `/detect` request per frame.

| Variable | Default | Purpose |
|----------|---------|---------|
| `DETECT_MAX_GAP` | 4.0 | Grid step — the longest gap between frames, sec. Validated `0.5..30.0`. |
| `DETECT_MOTION_THRESHOLD` | 0.001 | Motion threshold as a share of the frame area; lower = more frames. Validated `0.0001..0.1`. Below 0.001 the value goes out in scientific notation (`1.0E-4`), which the server parses. |
| `DETECT_MIN_INTERVAL` | 1.0 | Min interval between frames (sec). Validated `0.1..30.0`. |
| `DETECT_MAX_FRAMES` | 6 | Frames per recording — a cap, not a target. Validated `1..200`. |
| `DETECT_FRAME_QUALITY` | 85 | Extracted frame JPEG quality. Validated `1..100`. |

### Changed Frames

The cascade asks `DETECT_GOOD_MODEL` only about frames on which `DETECT_DEFAULT_MODEL` found something, so whatever the small model misses is lost — it missed cars on a distant road that the big one sees, and the big model on every frame is too expensive without a strong GPU. So `ChangedFrameDetector` (`core/pipeline/frame/`) compares each frame of a daylight recording with its first frame, and a changed frame goes straight to the good model, with the same `conf` and `imgsz`. The first frame, unchanged frames and night recordings keep the cascade. A changed frame whose good-model call failed gets the default model's result instead — what the cascade returns when its own re-check fails — without asking the failed model again; while the good model is down, each changed frame still waits up to `DETECT_FRAME_TIMEOUT` for it first. Turn it off with `DETECT_CHANGED_FRAMES_ENABLED=false`.

Day is told by the picture, not by the clock: the infrared mode of the cameras gives exactly grey frames (mean `max − min` of the channels ≤ 2). The comparison runs on the frame shrunk by a whole factor (`width / 640`, at least 1) — exactly 640 px wide for the 1280, 1920 and 2560 px cameras the thresholds were measured with (this deployment's cameras are 2560 wide), while a frame narrower than 1280 px is compared at its own size, which costs more time. The steps: grey levels with a 3×3 blur, the global brightness shift removed, pixel threshold 22, the top 8 % (camera clock) ignored, 3×3 opening and 7×7 dilation; a frame changed if a region of at least 300 px remains or more than 8 % of the frame changed. The thresholds are constants — they are the ones the effect was measured with.

Measured on a replay of 920 recordings (cameras of this deployment, autumn–winter 2026): 12 more recordings with objects (9 with cars, 2 with people), no new detections on 600 empty ones, about 5–10 % more detection time — in daylight only a few per cent of the non-first frames change. Wind, rain or snowfall in daylight change more frames and cost more. The comparison costs CPU on the analyzer host: about 55 ms per daylight frame and 40 ms per night recording (only the first frame is read) on a Ryzen 7 5800X; an older server CPU takes proportionally longer.

The `Extracted … frames` INFO line names the outcome and how long the comparison took: `; changed 1/3 -> good model (240 ms)`, `; monochrome, changed-frame check skipped (40 ms)` or `; changed-frame check failed (3 ms)`; frames that could not be read or compared get one WARN per recording with the first cause. After a rollout, those times show the CPU cost on the host, and `changed X/Y` counts the frames sent straight to the good model — an upper bound on the extra good-model load, since some of them would have reached it through the cascade anyway.

### Remote Visualization

| Variable | Default | Purpose |
|----------|---------|---------|
| `DETECT_MAX_DET` | 100 | Max detections to visualize |
| `DETECT_LINE_WIDTH` | 2 | Bounding box line width |
| `DETECT_SHOW_LABELS` | true | Show class labels |
| `DETECT_SHOW_CONF` | true | Show confidence scores |
| `DETECT_VISUALIZE_QUALITY` | 90 | Output JPEG quality |

### Video Visualization (Annotation)

| Variable | Default | Purpose |
|----------|---------|---------|
| `DETECT_VIDEO_VISUALIZE_TIMEOUT` | 45m | Full annotation job timeout. Must be < QuickExport annotated outer timeout (50m), otherwise generic error replaces the dedicated annotation-timeout message |
| `DETECT_VIDEO_VISUALIZE_CANCEL_TIMEOUT` | 10s | HTTP timeout for POST /jobs/{id}/cancel on vision server. Tolerant of all errors. |
| `DETECT_VIDEO_VISUALIZE_POLL_INTERVAL` | 3s | Annotation job status poll interval |
| `DETECT_VIDEO_VISUALIZE_MAX_DET` | 100 | Max detections per frame |
| `DETECT_VIDEO_VISUALIZE_DETECT_EVERY` | 1 | Detect every N frames |
| `DETECT_VIDEO_VISUALIZE_LINE_WIDTH` | 2 | Bounding box line width |
| `DETECT_VIDEO_VISUALIZE_SHOW_LABELS` | true | Show class labels |
| `DETECT_VIDEO_VISUALIZE_SHOW_CONF` | true | Show confidence scores |

## Detection Filter

| Variable | Default | Purpose |
|----------|---------|---------|
| `DETECTION_FILTER_ENABLED` | true | Enable/disable filtering |
| `DETECTION_FILTER_CLASSES` | person,car,motorcycle,truck,bicycle,cat,dog,bird,backpack,horse,sheep,cow,bear,elephant,zebra,giraffe | Allowed object classes |

## Pipeline

| Variable | Default | Purpose |
|----------|---------|---------|
| `PIPELINE_FRAME_BUFFER_SIZE` | 500 | Channel buffer size |
| `PIPELINE_FRAME_MIN_CONSUMERS` | 1 | Min consumer coroutines |
| `PIPELINE_FRAME_PRODUCERS_COUNT` | 6 | Producer coroutines |
| `PIPELINE_IDLE_DELAY` | 1s | Producer idle delay |
| `PIPELINE_ERROR_DELAY` | 5s | Producer error delay |
| `PIPELINE_BATCH_SIZE` | 10 | Recording batch size |

## Local Visualization

| Variable | Default | Purpose |
|----------|---------|---------|
| `LOCAL_VIZ_LINE_WIDTH` | 2 | Bounding box line width |
| `LOCAL_VIZ_QUALITY` | 90 | Output JPEG quality |
| `LOCAL_VIZ_REFERENCE_HEIGHT` | 720 | Reference height for scaling |
| `LOCAL_VIZ_MIN_FONT_SCALE` | 0.5 | Min font scale factor |
| `LOCAL_VIZ_MAX_FONT_SCALE` | 2.2 | Max font scale factor |
| `LOCAL_VIZ_BASE_FONT_SCALE` | 2.0 | Base font scale factor |
| `LOCAL_VIZ_BASE_FONT_SIZE` | 16 | Base font size (px) |
| `LOCAL_VIZ_LABEL_PADDING` | 4 | Label padding (px) |
| `LOCAL_VIZ_MAX_FRAMES` | 10 | Max frames to visualize. Validated `1..50` — 50 is Telegram's media cap for one rich message, above which frames cannot be delivered at all. Also caps `APP_AI_DESCRIPTION_MAX_FRAMES` via `minOf` in `RecordingProcessingFacade`. |

## AI Description

Settings under `application.ai.description` in `application.yaml`. Enables AI-generated short and detailed descriptions of detections via Claude Code CLI or Grok Build CLI. Requires `APP_AI_DESCRIPTION_ENABLED=true`. Both provider sections bind on every deployment, so their defaults must stay valid whatever the presets declare.

### Presets

Which model runs is decided by a **preset**, not by `APP_AI_DESCRIPTION_PROVIDER`. Presets are a map under `application.ai.description.presets`, declared in the mounted `application-docker.yaml` (see `docker/deploy/application-docker.yaml.example`); the map in `modules/core/src/main/resources/application.yaml` is empty, and it is the one setting with no `APP_…` placeholder of its own. `DescriptionPresetDeclarations` reads it through the same `Binder` Spring binds `@ConfigurationProperties` with, so relaxed-bound environment variables, the `presets[id]` bracket form and placeholders are all seen — the bean condition and the catalog can never disagree about what is declared.

| Property | Env | Default | Validation |
|----------|-----|---------|------------|
| `presets.<id>` | — | empty map | id matches `[a-z0-9][a-z0-9-]{0,31}` — it travels in Telegram `callback_data`, which holds 64 bytes for everything |
| `presets.<id>.provider` | — | — | `claude` or `grok`; anything else fails startup |
| `presets.<id>.model` | — | — | must not be blank |
| `presets.<id>.effort` | — | empty | empty, or `low`/`medium`/`high`/`xhigh`/`max`; non-empty only for `provider: grok` |
| `default-preset` | `APP_AI_DESCRIPTION_DEFAULT_PRESET` | empty | must be a declared id when the map is non-empty; with an **empty** map only a startup WARN, so it can be set in `.env` before the map exists in yaml |

```yaml
application:
  ai:
    description:
      default-preset: ${APP_AI_DESCRIPTION_DEFAULT_PRESET:}
      presets:
        grok-fast:   { provider: grok,   model: grok-4.6,   effort: low }
        grok-deep:   { provider: grok,   model: grok-4.6,   effort: xhigh }
        byok-luna:   { provider: grok,   model: codex-luna, effort: "" }
        claude-opus: { provider: claude, model: opus }
```

`default-preset` decides only **until the owner's first pick in `/ai`**; after that the stored id
wins and changing `default-preset` in yaml has no effect. The startup log names the whole catalog
with values, and `ActivePresetResolver` logs the active preset and its source again **every time that
line changes** — a switch in `/ai`, or a fallback taking over — so "which model is running" stays
answerable from the log. The catch to know: that line is written when a preset is next resolved (the
following description call, or opening `/ai`), not at the moment of the click, and the write itself
only reaches the log as `AppSettings: 'ai.description.preset.active' set by <owner>` at INFO with the
value at DEBUG.

A preset whose provider is not configured (no token, a directory that could not be created, no
factory for that provider) stays in the catalog, is marked in `/ai` and cannot be selected; startup
fails only when **every** declared preset is unusable. An existing directory that is merely not
writable — the root-owned `grok-home` the README warns about — is **not** in that set: creation
succeeds, the factory only WARNs, and the preset stays selectable and fails later at call time. `ANTHROPIC_MODEL`, when set, displaces the declared `model` of
every claude preset — the catalog logs a WARN naming the displaced pair, and `/ai` shows the model
that will actually be used.

**Legacy single-preset path.** While the map is empty, `APP_AI_DESCRIPTION_PROVIDER` plus that provider's own section synthesizes exactly one preset (id = provider name, `model`/`effort` from `claude.model`, `grok.model`, `grok.effort`), so an existing `.env` keeps working unchanged. The value is normalized (`trim().lowercase()`), matching the case-insensitive `@ConditionalOnProperty` it replaced. With a non-empty map `APP_AI_DESCRIPTION_PROVIDER`, `GROK_MODEL`, `GROK_EFFORT` and `CLAUDE_MODEL` are unused, and a non-blank `APP_AI_DESCRIPTION_PROVIDER` is logged as a WARN so a typo in a variable that stopped mattering stays visible.

**Runtime keys in `app_settings`** (written by `/ai`, `updated_by` = the owner's username):

| Key | Type | Absent means | Notes |
|-----|------|--------------|-------|
| `ai.description.preset.active` | string, a preset id | `default-preset`, else the first usable preset | An id that is unknown or unavailable falls back with a WARN and stays stored |
| `ai.description.enabled` | boolean | `true` | Runtime off-switch; `APP_AI_DESCRIPTION_ENABLED=false` still wins, the feature beans do not exist then |

`AppSettingsService` caches per process, so direct SQL on these two keys is invisible until a restart, and a write invalidates only the writing process's cache — see `database.md`.

### Variables

| Variable | Default | Purpose |
|----------|---------|---------|
| `APP_AI_DESCRIPTION_ENABLED` | false | Master flag for AI description. When `false`, no model calls, no placeholders, no edit jobs, and none of the feature beans exist. |
| `APP_AI_DESCRIPTION_DEFAULT_PRESET` | empty | `default-preset` — see above. |
| `APP_AI_DESCRIPTION_PROVIDER` | claude | **Legacy**, single-preset path only: `claude` or `grok`, used while the `presets` map is empty. An unknown value then leaves the deployment without an agent — a WARN at startup and every recording goes out without description blocks. |
| `APP_AI_DESCRIPTION_LANGUAGE` | en | Reply language. `ru` or `en`. |
| `APP_AI_DESCRIPTION_SHORT_MAX` | 400 | Max characters of the short description (the `<p>` above the frames). Was 200. The prompt also asks for one to three sentences with the movement in them — a length cap alone reads to the model as a ceiling and it writes a caption. |
| `APP_AI_DESCRIPTION_DETAILED_MAX` | 1500 | Max characters of the detailed description (the `<details>` body). |
| `APP_AI_DESCRIPTION_MAX_FRAMES` | 4 | Full-resolution frames forwarded next to the storyboard, top-N by detection quality — the same ranking as the collage. Validated `1..50`, the effective value is `minOf(this, LOCAL_VIZ_MAX_FRAMES)`. Was 10; with the storyboard carrying the motion, these are for detail. |
| `APP_AI_DESCRIPTION_MAX_IMAGE_SIDE` | 0 | Longest frame side in pixels before the model call; `0` sends frames at camera resolution. Validated `0` or `256..8192`. Vision endpoints bill by image area, and some gateways drop an image above their own limit without saying so — the LiteLLM gateway in front of DKS-Vision ignores anything wider than 1568 px and the model answers "frame unavailable". Resizing happens once per request in `VisionCallExecutor`, before the provider attempt, so both providers get it. It applies to the storyboard grid too, so its tiles and their time labels shrink with it: at 1568 a landscape camera's grid (2560 px wide) keeps tiles about 390 px wide, a portrait camera's (about 4500 px tall) about 220 px. A preset may declare its own `max-image-side`; calls through it use the stricter of the two non-zero values, so this can stay `0` while one BYOK preset is capped. |
| `APP_AI_DESCRIPTION_QUEUE_TIMEOUT` | 30s | Max wait for a free concurrency slot. |
| `APP_AI_DESCRIPTION_TIMEOUT` | 60s | Per-call describe timeout (including internal retries). Must cover the slowest **declared** preset: `grok-4.6` at `effort=xhigh` takes ~48 s, leaving nothing for either retry (transport needs 10 s of budget plus a 5 s pause, invalid-response 5 s — the latter starts and then dies on the outer timeout, reporting `Timeout` instead of `InvalidResponse`). Such a preset gets a startup WARN recommending `120s` and a 🐢 mark in `/ai`. |
| `APP_AI_DESCRIPTION_MAX_CONCURRENT` | 2 | Max simultaneous description requests. Two `xhigh` calls hold both default slots for ~48 s, after which a third recording gives up on `APP_AI_DESCRIPTION_QUEUE_TIMEOUT`. |
| `APP_AI_DESCRIPTION_RATE_LIMIT_ENABLED` | true | Enable sliding-window throttle on AI description invocations. When `false`, every recording with AI enabled gets a description request. |
| `APP_AI_DESCRIPTION_RATE_LIMIT_MAX` | 30 | Max invocations within the sliding window. Counter increments when a slot is granted; failed model calls (transport errors, retries) do not refund the slot. Raised from 10 so descriptions still have budget once the judge sits in front. |
| `CLAUDE_MAX_BUFFER_SIZE` | 16MB | Spring `DataSize`; max size of one JSON message the SDK accepts from the CLI (`CLIOptions.maxBufferSize`). In `stream-json` mode the CLI echoes every frame the model reads back as a base64 `tool_result`, so the SDK's own 1 MiB default overflows on a ~750 KB frame: the line is dropped with an ERROR log, and only the final answer being dropped would break the description. Must fit in an `Int`. |
| `APP_AI_DESCRIPTION_RATE_LIMIT_WINDOW` | 1h | Sliding-window length. Spring Boot `Duration` simple format takes a single suffix (`30s`, `15m`, `1h`); for compound durations use ISO-8601 (`PT2H30M`). When the limit is exceeded, the recording goes to Telegram without description blocks — no placeholders, no edit-job, no Claude call. |

### Storyboard (`application.ai.description.storyboard.*`)

Bound by `StoryboardProperties` in `core`; see "Storyboard" in `ai-description.md`. One grid per
event serves both the description and the LLM judge, so the window and tile count below shape the
judge's grid too; the next-segment wait applies only when the description builds the grid first (the
judge never waits). `ENABLED` is the description's switch alone — the judge has its own,
`APP_AI_JUDGE_STORYBOARD_ENABLED`, and its own cap and budget (see "AI Judge").

| Variable | Default | Purpose |
|----------|---------|---------|
| `APP_AI_DESCRIPTION_STORYBOARD_ENABLED` | true | Give the description model a timed grid of frames around the detection. `false` describes from the full-resolution frames alone (still captioned with their times); it decides for descriptions only — the storyboard builder stays, and the judge keeps its grid under `APP_AI_JUDGE_STORYBOARD_ENABLED`. Those frames are capped by `APP_AI_DESCRIPTION_MAX_FRAMES`, 4 by default (was 10): with the storyboard off, set it back to 10 so the model again sees every frame with detections, as before the storyboard. |
| `APP_AI_DESCRIPTION_STORYBOARD_BEFORE` | 5s | Footage before the first detection, `0s..10s`: at most one neighbouring segment is taken per side, and a segment is ~10 s. |
| `APP_AI_DESCRIPTION_STORYBOARD_AFTER` | 5s | Footage after the last detection, same range. |
| `APP_AI_DESCRIPTION_STORYBOARD_TILES` | 16 | Most tiles in the grid, `4..25`; tiles are never closer than 0.5 s. |
| `APP_AI_DESCRIPTION_STORYBOARD_NEXT_SEGMENT_WAIT` | 30s | How long past its expected appearance to wait for the next segment, `0s..120s`. The pipeline takes a recording 30 s after its file appeared, so the next segment is usually there already; the INFO line says `next: missing after N s` when it was not. |

### Grok provider (any preset with `provider: grok`, or the legacy `APP_AI_DESCRIPTION_PROVIDER=grok`)

| Variable | Default | Purpose |
|----------|---------|---------|
| `GROK_MODEL` | grok-4.6 | **Legacy**, single-preset path only: a declared grok preset carries its own `model`. Model id, or the name of a `[model.<name>]` BYOK entry from `GROK_HOME/config.toml`. Must not be blank even on a claude-only deployment — the Grok section always binds. |
| `GROK_PASS_THROUGH_ENV` | empty | Comma-separated names of JVM environment variables handed to the child `grok` verbatim. The child environment is built from scratch and inherits only PATH/HOME/locale and `GROK_*`/`XAI_*`, so a BYOK `env_key` named outside those prefixes (`MY_GATEWAY_KEY`) reaches `grok` only when listed here. Everything unlisted stays out, `DB_PASS` and `TELEGRAM_BOT_TOKEN` included. |
| `GROK_EFFORT` | low | **Legacy**, single-preset path only: a declared grok preset carries its own `effort`. Reasoning effort passed as `--effort`. Empty = the flag is not passed, which BYOK models without reasoning levels need. grok-4.6 accepts `low`, `medium`, `high`, `xhigh` and rejects anything else before calling the model (exit 1); BYOK models may also accept `max` when their `config.toml` declares it. `high` costs ~5x the wall-clock of `low` on grok-4.6 for a frame description and adds little. |
| `GROK_CLI_PATH` | (empty) | Explicit binary; empty = `grok` from `PATH`. |
| `GROK_HOME` | `<TEMP_FOLDER>/grok-home` | Grok's own directory: `auth.json`, optional `config.toml`, sessions. Inspected and swept only when a declared preset uses grok — compose sets the variable and mounts the volume unconditionally. The same variable drives a manual `grok login` inside `docker compose exec`, so `docker-compose.yml` sets it to the mounted `./grok-home`. Must be writable by uid 1000: the refresh token rotates and is written back. `GrokHomeSweeper` empties `sessions/` and `logs/` hourly. |
| `GROK_WORKING_DIR` | `<TEMP_FOLDER>/grok-cwd` | Empty directory passed as `--cwd`; Grok reads `AGENTS.md`, `CLAUDE.md`, `.claude/rules` and `.grok` from there, so keep it empty. |
| `GROK_HTTP_PROXY` / `GROK_HTTPS_PROXY` / `GROK_NO_PROXY` | (empty) | Passed to the `grok` process as `HTTP_PROXY` / `HTTPS_PROXY` / `NO_PROXY` when set. |

First sign-in: `mkdir -p grok-home && sudo chown 1000:1000 grok-home`, `docker compose up -d`, then
`docker compose exec frigate-analyzer grok login --device-code`. Never copy `auth.json` from another
machine. When the credentials stop working the owner receives one Telegram message per outage with
the command to run, and another when descriptions work again.

## AI Judge

Settings under `application.ai.judge` in `application.yaml` — a **sibling** of
`application.ai.description`, not nested inside it. The judge reuses the description preset catalog
(`application.ai.description.presets`); it does not declare a catalog of its own. Requires
`APP_AI_DESCRIPTION_ENABLED=true` (`AiJudgeGuard` fails startup otherwise). When `false`, none of
the judge beans exist and `RecordingProcessingFacade` sends as today.

A fast, cheap preset is the point (`claude-sonnet` or `grok-fast`, not opus). Every candidate that
reaches the judge is written to `notification_verdicts` (no cleanup). Fail-open: a model or context
failure sends the notification unjudged.

| Variable | Default | Purpose |
|----------|---------|---------|
| `APP_AI_JUDGE_ENABLED` | false | Master flag. When `false`, no judge beans, no `/ai` judge block, the facade sends itself. |
| `APP_AI_JUDGE_DEFAULT_PRESET` | empty | Preset used until the owner picks one in `/ai`. Empty = the descriptions `default-preset` (or the catalog fallback). Must be a declared, usable id when set. |
| `APP_AI_JUDGE_QUEUE_TIMEOUT` | 30s | Max wait for a free judge concurrency slot. |
| `APP_AI_JUDGE_TIMEOUT` | 60s | Per-call judge timeout including the executor's retries. Size it for the **judge** preset, not the slowest description preset. |
| `APP_AI_JUDGE_MAX_CONCURRENT` | 2 | Max simultaneous judge calls. Separate semaphore from descriptions. Validated `1..10`. |
| `APP_AI_JUDGE_MAX_IN_FLIGHT` | 32 | Candidates the judge may hold at once across all cameras — a memory ceiling, not a throughput knob. Each candidate pins its annotated frames, the originals held by the description supplier **and**, once it is built, the storyboard grid's JPEG (one copy, shared with the description), so size it by camera resolution. Beyond the ceiling the recording is sent unjudged (`FAILOVER` / `TRANSPORT`) by the calling coroutine, which is also what back-pressures the pipeline. Validated `1..512`. |
| `APP_AI_JUDGE_MAX_FRAMES` | 4 | Annotated frames forwarded to the judge, first N of the visualization ranking then chronological. Validated `1..10`. |
| `APP_AI_JUDGE_MAX_IMAGE_SIDE` | 1280 | Longest frame side before the judge call; `0` = as-is. Validated `0` or `256..8192`. A preset's own `max-image-side` can only tighten it: the judge uses the stricter non-zero value. Frames only — the storyboard grid has its own cap, `APP_AI_JUDGE_STORYBOARD_MAX_IMAGE_SIDE`. |
| `APP_AI_JUDGE_STORYBOARD_ENABLED` | true | Give the judge the event's timed storyboard: the grid goes first, then the annotated frames, on one timeline. It is prepared only after the judge's runtime switch, snooze, recipient, context and rate-limit checks, right before the model call, and without waiting for the next segment. `false` = no grid: the annotated frames alone (still captioned with their times), and `visual_input` in the judge's context reports `disabled` — this rolls the grid back without a rebuild: set it and restart the container. Independent of `APP_AI_DESCRIPTION_STORYBOARD_ENABLED`, which decides only for descriptions; the window and tile count come from `APP_AI_DESCRIPTION_STORYBOARD_{BEFORE,AFTER,TILES}`. With `APP_AI_JUDGE_ENABLED=false` nothing of this runs. The preparation delays the verdict and the notification, and every judge call that gets a grid carries one image more. |
| `APP_AI_JUDGE_STORYBOARD_MAX_IMAGE_SIDE` | 2560 | Longest side of the judge's storyboard grid, its own cap: under `APP_AI_JUDGE_MAX_IMAGE_SIDE` (1280) a 2560 px grid would be halved, tiles and time labels with it. `0` = no cap of the feature; otherwise `256..8192`, anything else fails startup. A preset's `max-image-side` still applies, also with `0`: the grid gets the stricter non-zero value, so with `max-image-side: 1568` (the LiteLLM gateway in front of DKS-Vision) it is at most 1568 px. It bounds the longest side, not the width — a portrait camera's grid is taller than wide. In pixels a 2560 px grid is about four 1280 px frames of the same camera, which doubles the image area of a four-frame request; for an endpoint that limits the request size or the resolution, lower it or turn the judge's storyboard off. |
| `APP_AI_JUDGE_STORYBOARD_TIMEOUT` | 10s | Budget of one grid build when the judge asks for it first: the wait for the two builder permits, the neighbour lookups, ffprobe, ffmpeg and the composition. Positive, at least `1ms`. When it runs out the build is cancelled, the judge decides from the frames (`visual_input` status `timeout`) and the description of the same event does not build again. The time spent is in `visual_input.preparation_ms` of the stored context, not in `latency_ms`, which measures the model call alone. |
| `APP_AI_JUDGE_RATE_LIMIT_ENABLED` | true | Sliding-window throttle on judge invocations. |
| `APP_AI_JUDGE_RATE_LIMIT_MAX` | 200 | Protective ceiling. Beyond it candidates are sent unjudged (`FAILOVER` / `RATE_LIMITED`). |
| `APP_AI_JUDGE_RATE_LIMIT_WINDOW` | 1h | Sliding-window length (same Duration syntax as descriptions). |
| `APP_AI_JUDGE_MAX_SNOOZE` | PT30M | Ceiling on `snooze_minutes` from the model. At least `PT1M` — the ceiling is whole minutes, and startup fails below that rather than rounding it up. |
| `APP_AI_JUDGE_STATIC_WINDOW` | P7D | How far back the static-score query looks for the same class in the same place. |
| `APP_AI_JUDGE_STATIC_IOU` | 0.4 | IoU threshold of that query, `0..1`. |
| `APP_AI_JUDGE_HISTORY_WINDOW` | PT6H | `±` window of `notification_verdicts` included in the prompt context. |
| `APP_AI_JUDGE_HISTORY_LIMIT` | 10 | Max verdict rows in that context, `1..50`. |
| `APP_AI_JUDGE_ZONE` | empty | IANA zone for local times in the prompt. Empty = the owner's zone from `/timezone`, then the JVM zone. The container runs in UTC, so leaving this empty without `/timezone` puts UTC into the prompt. An invalid id fails startup. |
| `application.ai.judge.cameras.<cam>.notes` | empty | Owner notes about a camera's scene, yaml only (`application-docker.yaml`). Passed into the context as-is; no env var. |

**Runtime keys in `app_settings`** (written by `/ai`, `updated_by` = the owner's username):

| Key | Type | Absent means |
|-----|------|--------------|
| `ai.judge.preset.active` | string, a preset id | `APP_AI_JUDGE_DEFAULT_PRESET`, else the descriptions fallback |
| `ai.judge.enabled` | boolean | `true` — runtime off-switch; `APP_AI_JUDGE_ENABLED=false` still wins |

Same per-process cache as the description keys — see `database.md`.

## Video Export

Settings under `application.export.compress` in `application.yaml`. They tune the re-encode that
`TelegramVideoFitter` (core, `video/`) runs when a merged export exceeds 45 MiB — see
`telegram-export.md`, "Size limit". The 45 MiB budget and the 50 MB acceptance limit are constants
(`FitLimits.TELEGRAM`), not settings.

| Variable | Default | Purpose |
|----------|---------|---------|
| `EXPORT_COMPRESS_PRESET` | fast | libx264 preset name (`ultrafast` … `placebo`, validated at startup): speed versus compression on the host CPU |
| `EXPORT_COMPRESS_CRF` | 23 | libx264 quality target (0–51); the bitrate cap from the budget still applies |
| `EXPORT_COMPRESS_MIN_BITS_PER_PIXEL` | 0.1 | Smallest bits-per-pixel a candidate height (1080/720/540 plus the source height, never above it) may have before the next smaller one is tried. Also caps the work handed to libx264 — the budget divided by this value — so lowering it for quality moves the encode towards the ffmpeg timeout |

## Telegram

| Variable | Default | Purpose |
|----------|---------|---------|
| `TELEGRAM_ENABLED` | true | Enable/disable bot |
| `TELEGRAM_BOT_TOKEN` | - | Bot token |
| `TELEGRAM_OWNER` | - | Owner username (without @) |
| `TELEGRAM_QUEUE_CAPACITY` | 100 | Notification queue size |
| `TELEGRAM_SEND_VIDEO_TIMEOUT` | 3m | Timeout for sending video |
| `TELEGRAM_PROXY_HOST` | (empty) | SOCKS5 proxy host. Empty = no proxy |
| `TELEGRAM_PROXY_PORT` | 1080 | SOCKS5 proxy port |

See `.claude/rules/telegram.md` for full Telegram module details.

## Signal Loss Detection

Settings under `application.signal-loss` in `application.yaml`. The detector polls the database for the most recent recording timestamp per camera and notifies Telegram on signal loss / recovery. Active when `SIGNAL_LOSS_ENABLED=true`; requires `TELEGRAM_ENABLED=true` (enforced at startup by `SignalLossTelegramGuard`).

| Variable | Default | Purpose |
|----------|---------|---------|
| `SIGNAL_LOSS_ENABLED` | true | Master flag. Default `true` is set by this YAML — production has the feature on. The bean is gated by `@ConditionalOnProperty(matchIfMissing=false)`, so test contexts that don't load this YAML and leave the property unset keep the feature off (existing integration tests are unaffected). |
| `SIGNAL_LOSS_THRESHOLD` | 3m | If `now - lastRecording > THRESHOLD` (strict) the signal is considered lost. |
| `SIGNAL_LOSS_POLL_INTERVAL` | 30s | Detector tick period. Must be smaller than `SIGNAL_LOSS_THRESHOLD`. |
| `SIGNAL_LOSS_ACTIVE_WINDOW` | 24h | Window of "active" cameras. **Must be set to at least Frigate's recording retention.** Cameras whose last recording is older are not monitored. Validation at startup also enforces `activeWindow > threshold + startupGrace` so a camera lost just before boot does not fall out of the window before the late-alert tick fires. |
| `SIGNAL_LOSS_STARTUP_GRACE` | 5m | After startup, alerts are deferred for this duration. If a camera was already dark at boot, the first tick after grace ends fires a (late) LOSS alert provided the gap still holds. Shorten to surface boot-time outages faster; lengthen if Frigate restarts and you want to avoid spurious LOSS during its own warm-up. |

## Notifications

Settings under `application.notifications` in `application.yaml`. Object tracker suppresses duplicate recording notifications when an object remains in view across consecutive recordings.

| Variable | Default | Purpose |
|----------|---------|---------|
| `NOTIFICATIONS_TRACK_TTL` | 30m | Track stays "active" this long after last detection. Match → updateLastSeen → no spam. A recording matches a track whose sightings `[first, last]` come within TTL of it on either side, so a backlog drained newest-first keeps extending one track instead of starting a new one — and a new notification — every TTL of recording time. The track's box is still the one of its newest sighting, so in such a backlog an older recording is compared with where the object ended up: an object that moves across several recordings can start a second track and send a second, late notification. Left so on purpose until real late batches show it matters; the fixes weighed were a second box for the earliest sighting and draining late recordings oldest-first. |
| `NOTIFICATIONS_TRACK_IOU_THRESHOLD` | 0.3 | IoU threshold for cross-recording matching of (class, bbox). |
| `NOTIFICATIONS_TRACK_INNER_IOU` | 0.5 | IoU threshold for clustering same-class detections within one recording. |
| `NOTIFICATIONS_TRACK_CONFIDENCE_FLOOR` | 0.3 | Ignore low-confidence detections before clustering/tracking. |
| `NOTIFICATIONS_TRACK_CLEANUP_INTERVAL_MS` | 3600000 | `@Scheduled` cleanup job period in milliseconds. |
| `NOTIFICATIONS_TRACK_CLEANUP_RETENTION` | 48h | DELETE rows with `updated_at < now() - retention`. `updated_at` is the server time of a track's last insert or match, not a recording time. The default covers the whole window the watcher indexes (`WATCH_PERIOD` P1D: today and yesterday, UTC), so a recording that arrives late — a backlog drained hours late, files copied in afterwards — still finds the tracks of the recordings processed around its time instead of announcing an object that was in view all along; raise it together with `WATCH_PERIOD`. Matching stays bounded by TTL in recording time, so a longer retention only keeps more rows. Must be >= TTL. |
| `NOTIFICATIONS_TRACK_REAPPEAR_GAP` | = TTL | Matched track absent longer than this → notify as `REAPPEARED`. Must be > 0 and <= TTL; defaulting to TTL makes it a no-op (the comparison is strict, and TTL also bounds `findActive`). |
| `NOTIFICATIONS_TRACK_REAPPEAR_CLASSES` | (empty) | Comma-separated classes allowed to notify as `REAPPEARED`. Empty = all classes (no-op). Matching is case-insensitive and trims; blank entries are ignored, but a list of nothing but blanks fails at binding. Does **not** affect `NEW_OBJECTS` — a class left out still notifies the first time it is seen. Unrelated to `DETECTION_FILTER_CLASSES`. |
| `NOTIFICATIONS_LATE_THRESHOLD` | PT10M | Age (now − `recordTimestamp`) above which a recording notification gets the late heading (`notification.recording.title.late`: "⏰ Late: recorded at 12:45, 2 h 5 min ago") instead of the usual one. Measured when the Telegram queue picks the task up, once per recipient (`TelegramNotificationSender`); neither send retries nor the description edit re-measure it. The cause of the delay does not matter. `0` / `PT0S` turns it off, a negative value fails startup. |
| `NOTIFICATIONS_COOLDOWN_REAPPEAR` | PT0S | Minimum distance between two `REAPPEARED` notifications for one camera; extra ones are suppressed with reason `COOLDOWN`. `PT0S` (default) disables it. Measured on `recordTimestamp`, so a backlog spanning more than the cooldown is not collapsed into a single notification. Does not gate `NEW_OBJECTS`, and never skips the tracker. The window is keyed by camera alone and is class-agnostic — any class that reaches `REAPPEARED` arms it for every class on that camera, so pair this with `NOTIFICATIONS_TRACK_REAPPEAR_CLASSES` unless a flickering bicycle muting a person's return is acceptable. |

Two things about that row surprise operators the first time and are worth stating outright:

- **`sinceLast` in the suppress line can be negative** (`sinceLast=PT-11S`). The distance is compared
  by absolute value, and the queue drains newest-first, so the recording being judged is often *older*
  than the one that anchored the window. A minus sign there is normal, not a bug.
- **A recording far older than the anchor notifies again.** The anchor holds the newest announced
  `recordTimestamp` per camera, and anything outside the window on either side counts as its own
  event. Older recordings never move the anchor, so while a large backlog is being drained this can
  produce a run of notifications in quick succession, one per recording beyond the window — an hour
  of backlog at a one-minute cadence under `PT5M` collapses only its newest five minutes and sends
  the remaining ~55 individually. That is the deliberate trade-off which keeps a backlog from
  collapsing into a single notification, which is what a wall-clock cooldown would do.

### Tuning REAPPEAR_GAP under a long TTL

A long TTL suppresses static noise (parked car, fixed false positive) but also swallows real traffic:
tracks accumulate until any new detection overlaps one, so nothing is ever "new" again. `REAPPEAR_GAP`
restores notifications without shortening the TTL, by using absence rather than location.

It works because the two cases separate cleanly when recordings are continuous: a static object is
re-detected at the recording cadence, while a person who left and came back has a gap of hours. Set
it above the largest gap a *static* object shows (detector flakiness), below the smallest gap a real
visitor shows. Measure both from `detections` before picking a value — though the tracker's own
`maxAbsence` supersedes that recipe, and `### Reading the tracker's debug line` below covers how to
collect it. The value must also exceed the camera's normal processing cadence: a wall-clock pause
between evaluations longer than `REAPPEAR_GAP` reads as an interruption and restarts the watch
window, so a gap smaller than the cadence would keep the feature permanently blind.

Gaps in *processing* are excluded automatically, and measuring `detections` would never reveal them.
After a restart, a deploy, a stalled pipeline or a camera signal loss, the first recordings processed
span the whole interruption — the queue is drained newest-first — so every static object would read
as having come back. The tracker only counts an absence that began while it was already watching that
camera, so reappearances stay silent for exactly `REAPPEAR_GAP` after such an interruption (the
window restarts at the first recording processed, and a track must then be absent for more than the
gap *inside* the new window before it can notify — with `PT1H`, the feature is blind for an hour
after every restart); the suppressed ones appear in its debug line as `unobserved=N`.

Known limitation: the interruption detector's threshold IS `REAPPEAR_GAP`, so an in-process stall
*shorter* than the gap (e.g. 55 min under `PT1H`, detection servers down without a restart) does not
close the window. The first recording after such a stall measures an absence whose middle nobody
observed, and a static object whose absence straddles the stall can notify falsely — one extra
notification, in line with the tracker's fail-open bias. A separate, shorter interruption threshold
would trade these rare false positives for blind windows after every minor hiccup; revisit only if
production shows the pattern.

Raising TTL above the retention will not start: `cleanup-retention >= ttl` is validated in
`ObjectTrackerProperties.init`, so the container fails at binding time with a `cleanup-retention`
message. With the 48h default that takes a TTL above 48h; raise the retention with it. (A
`reappear-gap` message cannot appear in that scenario — the gap follows TTL by default; it fires only
when `NOTIFICATIONS_TRACK_REAPPEAR_GAP` is explicitly set above TTL.) A long TTL and its gap move
together:

```
NOTIFICATIONS_TRACK_TTL=PT12H
NOTIFICATIONS_TRACK_REAPPEAR_GAP=PT1H
```

Per-user toggles for recording detections and camera signal-loss alerts are stored in `telegram_users.notifications_recording_enabled` / `notifications_signal_enabled` (default `true`). Global toggles in `app_settings`: `notifications.recording.global_enabled`, `notifications.signal.global_enabled`. OWNER manages globals via `/notifications`.

### When REAPPEAR_GAP alone cannot help

A production run under `TTL=PT12H`, `REAPPEAR_GAP=PT1H` across three cameras produced 9
reappearance notifications overnight against 5156 suppressions. Only one was worth sending. The
other eight came from two mechanisms the gap cannot separate:

- **Static objects flickering.** A bicycle, a parked car, a cow standing still. The detector loses
  them at night and finds them again at dawn; the absence crosses any reasonable gap. Raising the
  threshold far enough to cover a whole night (~`PT10H`) makes it meet `TTL`, at which point the
  feature is off by construction. An 8-hour absence of a motionless bicycle is *the same duration*
  as a person who left in the evening and came back in the morning — no single threshold splits
  them. `NOTIFICATIONS_TRACK_REAPPEAR_CLASSES` splits them by class instead.
- **Bursts from one pass.** Under a long TTL the frame accumulates stale tracks of the same class
  along a walkway; a person crossing it matches them one after another, and each of those tracks
  has been untouched for hours, so each produces its own reappearance. Every one of them clears any
  threshold, so the gap has no effect at all. `NOTIFICATIONS_COOLDOWN_REAPPEAR` collapses them.

Raising `NOTIFICATIONS_TRACK_CONFIDENCE_FLOOR` against the flicker makes things **worse**: the weak
night-time detections it discards are what kept the static object's absences short, so dropping
them lengthens every absence and produces more reappearances, not fewer.

### Reading the tracker's debug line

`ObjectTrackerServiceImpl` logs one line per interesting recording at DEBUG:

```
ObjectTracker: cam=cam2 new=0 matched=3 reappeared=[person:PT3H12M] classFiltered=[cow:PT8H2M] unobserved=0 stale=107 maxAbsence=PT8H2M (recording=<uuid>)
```

The format changed in this release and **breaks existing greps**: `reappeared=` used to carry a count
(`reappeared=1`), so a pattern like `reappeared=[1-9]` now matches nothing. `classFiltered=` and
`maxAbsence=` are new fields, and `classFiltered=` sits *between* `reappeared=` and `unobserved=`, so
anchored patterns like `reappeared=(\d+) unobserved=` break for that second, independent reason.

- `maxAbsence` — the largest absence among **all** matched tracks, including those that stayed
  below `REAPPEAR_GAP`. This is the number to tune the gap against: it shows where the boundary
  currently runs and what lowering the threshold would start catching. `n/a` when nothing matched —
  or when the only matches were out-of-order recordings, whose negative distances are not absences.
  It is accumulated *before* the watch-window guard, so it also absorbs the absences reported as
  `unobserved` — after a ten-hour processing interruption it reads `PT10H` next to genuinely
  sub-threshold minutes, and a non-zero `unobserved=N` on the same line is the sign to discard it.
  That sign only fires for interruptions **longer than `REAPPEAR_GAP`**: `unobserved` is counted
  inside the same `absence > REAPPEAR_GAP` guard, so a stall shorter than the gap inflates
  `maxAbsence` silently, with `unobserved=0`. Under `PT1H` a fifty-minute stall prints
  `maxAbsence=PT50M unobserved=0` on an otherwise quiet recording — exactly the kind of line the
  TRACE collection below is made of, and read at face value it argues *against* the lowering it
  should be arguing for. Catch those by the gap between consecutive TRACE lines, not by `unobserved`.
- `reappeared=[class:duration]` — the reappearances the tracker recorded, each with its own absence.
  A cooldown-suppressed one still appears here: the gate drops the announcement, not the bookkeeping.
- `classFiltered=[class:duration]` — absences past the gap that `REAPPEAR_CLASSES` kept quiet. The
  line is emitted for these too, so a filtered deployment still shows what it is suppressing.
- `unobserved=N` — absences discarded because the tracker was not watching when they began.

The line stays off ordinary recordings at DEBUG: it is emitted only when something new appeared,
something reappeared, something was filtered, or something was unobserved.

None of it is visible at the default level. Both the bundled `log4j2.yaml` and `log4j2.yaml.example`
ship `ru.zinin` at `info`, so a stock deployment logs nothing of the above. Turn the two classes up
explicitly — `application-docker.yaml` is gitignored, so this has to be done per host and cannot be
assumed to be in place:

```yaml
logging:
  level:
    ru.zinin.frigate.analyzer.service.impl.ObjectTrackerServiceImpl: DEBUG
    ru.zinin.frigate.analyzer.service.impl.NotificationDecisionServiceImpl: DEBUG
```

Keep it to those two loggers. `ru.zinin: DEBUG` across the board buries the tracker line under
per-frame detection output, which is the opposite of what the tuning pass needs.

**Raising or lowering the gap need different data, and DEBUG only carries one of them.** The line is
emitted at DEBUG only when something happened — a new track, a reappearance, a class-filtered one, an
unobserved absence. Deciding to *raise* the threshold works from those: every reappearance that fired
carries its own duration. Deciding to *lower* it does not, because the absences that stayed below the
gap live on ordinary recordings, and those are exactly the ones DEBUG leaves out — over the
production night, 5156 of them without a single line.

Switch the tracker to `TRACE` to get them:

```yaml
logging:
  level:
    ru.zinin.frigate.analyzer.service.impl.ObjectTrackerServiceImpl: TRACE
```

Every recording with at least one detection at or above the confidence floor then emits the same line,
`maxAbsence` included — on the order of a few thousand lines a night for three cameras. Recordings
with no detections at all, or none surviving the floor, short-circuit before the summary and stay
silent even at TRACE, so gaps in the sequence are not a misconfiguration. Leave it on for one night,
take the distribution of `maxAbsence` over the quiet recordings, and turn it back down; there is no
reason to run it continuously.

Collect a night of these lines before choosing values, then set the two noise knobs from what they
show:

```
NOTIFICATIONS_TRACK_REAPPEAR_CLASSES=person
NOTIFICATIONS_COOLDOWN_REAPPEAR=PT5M
```

The class list reads straight off `reappeared=[class:duration]`. The cooldown does not: it is sized
against the *burst*, not the absence, and neither logger above prints a `recordTimestamp` to measure
one from. A burst is a single pass through the frame, so it spans the handful of consecutive
recordings the object stays visible for — start at a few minutes, then read the `sinceLast=` values
off the `Decision: suppress (cooldown)` lines, which only appear once the cooldown is already on.
