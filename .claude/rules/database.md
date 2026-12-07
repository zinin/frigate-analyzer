---
paths: "docker/liquibase/**,**/repository/**,**/entity/**,**/persistent/**,**/config/transaction/**"
---

# Database

PostgreSQL with R2DBC (reactive). Liquibase for migrations.

## Management

```bash
# Apply migrations
./gradlew :frigate-analyzer-core:liquibaseUpdate
```

Migrations location: `docker/liquibase/migration/`

## Schema

### recordings

| Column | Type | Purpose |
|--------|------|---------|
| id | UUID | Primary key |
| creation_timestamp | TIMESTAMPTZ | Row creation time |
| file_path | VARCHAR(16384) | Recording file path (unique) |
| file_creation_timestamp | TIMESTAMPTZ | File creation time |
| cam_id | VARCHAR(255) | Camera identifier |
| record_date | DATE | Recording date |
| record_time | TIME | Recording time |
| record_timestamp | TIMESTAMPTZ | Recording timestamp |
| start_processing_timestamp | TIMESTAMPTZ | When processing started (15min cooldown) |
| process_timestamp | TIMESTAMPTZ | When processing completed |
| process_attempts | INT | Number of processing attempts |
| detections_count | INT | Total detections found |
| analyze_time | INT | Processing time (ms) |
| analyzed_frames_count | INT | Frames processed |
| error_message | VARCHAR(65536) | Error details for unprocessable videos |

### detections

| Column | Type | Purpose |
|--------|------|---------|
| id | UUID | Primary key |
| creation_timestamp | TIMESTAMPTZ | Row creation time |
| recording_id | UUID | FK to recordings (cascade delete) |
| detection_timestamp | TIMESTAMPTZ | Detection time |
| frame_index | INT | Frame number |
| model | VARCHAR(255) | Detection model name |
| class_id | INT | Detected object class ID |
| class_name | VARCHAR(255) | Detected object class name |
| confidence | REAL | Detection confidence |
| x1, y1, x2, y2 | REAL | Bounding box coordinates |

### telegram_users

| Column | Type | Purpose |
|--------|------|---------|
| id | UUID | Primary key |
| username | VARCHAR(255) | Telegram username (unique) |
| chat_id | BIGINT | Telegram chat ID (unique, null if invited) |
| user_id | BIGINT | Telegram user ID (unique, null if invited) |
| first_name | VARCHAR(255) | First name |
| last_name | VARCHAR(255) | Last name |
| status | VARCHAR(20) | INVITED or ACTIVE |
| creation_timestamp | TIMESTAMPTZ | Creation time |
| activation_timestamp | TIMESTAMPTZ | Activation time |
| language_code | VARCHAR(64) | User language code, nullable (e.g. "ru", "en", null if not set) |
| olson_code | VARCHAR(50) | User timezone (Olson format) |
| notifications_recording_enabled | BOOLEAN NOT NULL DEFAULT TRUE | Per-user toggle for recording notifications |
| notifications_signal_enabled | BOOLEAN NOT NULL DEFAULT TRUE | Per-user toggle for signal-loss alerts |

### object_tracks

| Column | Type | Purpose |
|--------|------|---------|
| id | UUID | Primary key |
| creation_timestamp | TIMESTAMPTZ | Earliest recording timestamp the track was seen at; moved back (`LEAST`) when an older recording matches, as in a backlog drained newest-first. `findActive` matches a recording at `t` to a track whose span `[creation_timestamp, last_seen_at]` comes within TTL of `t` on either side |
| cam_id | VARCHAR(255) | Camera identifier |
| class_name | VARCHAR(255) | YOLO class |
| bbox_x1, bbox_y1, bbox_x2, bbox_y2 | REAL | Representative bbox of latest match |
| last_seen_at | TIMESTAMPTZ | Last match timestamp (updated via GREATEST) |
| last_recording_id | UUID NULL | FK → recordings (ON DELETE SET NULL) |
| updated_at | TIMESTAMPTZ NOT NULL DEFAULT now() | Server time of the last insert or match (migration 1.0.7); cleanup goes by it. The default serves only an application version that predates the column (a deploy in progress, a rollback of the image); the application always sets it |

Index: `idx_object_tracks_cam_lastseen (cam_id, last_seen_at DESC)`. Cleanup via `ObjectTracksCleanupTask`,
by `updated_at` — not by `last_seen_at`, which is a recording time: a backlog processed hours late
would otherwise lose its tracks at the next hourly cleanup while it is still being drained. No index on
`updated_at`: the table holds only the tracks of the last retention (48h by default) and the cleanup
runs hourly. Migration 1.0.7 filled `updated_at` of the
rows that already existed from `last_seen_at` and dropped `idx_object_tracks_lastseen (last_seen_at)`,
which only the old cleanup by `last_seen_at` used.

### notification_verdicts

One row per notification candidate that reached the LLM judge (or was bypassed / snoozed / failed
over). Migration `1.0.6.xml`. **No cleanup** — rows are kept forever so `/verdicts` and offline
review of `context_json` stay possible. Cascade-deleted with the recording.

| Column | Type | Purpose |
|--------|------|---------|
| id | UUID | Primary key |
| created_at | TIMESTAMPTZ | Row creation time |
| recording_id | UUID | FK → recordings (`ON DELETE CASCADE`) |
| cam_id | VARCHAR(255) | Camera identifier (denormalized for history queries) |
| record_timestamp | TIMESTAMPTZ | Recording timestamp (event time, not insert time) |
| stage | VARCHAR(16) | `JUDGE` / `SNOOZE` / `FAILOVER` / `BYPASS` |
| verdict | VARCHAR(8) | `PUBLISH` / `SUPPRESS` |
| reason | VARCHAR(32) | Model reason or fail-open reason — see `VerdictReason` |
| tracker_reason | VARCHAR(32) | Why the tracker wanted to notify (`NEW_OBJECTS` / `REAPPEARED`) |
| classes | VARCHAR(255) | Clustered class counts, e.g. `bicycle:2,car:1` |
| confidence | REAL NULL | Model confidence in `[0, 1]`, or null |
| summary | VARCHAR(512) NULL | Model one-liner; stored, not shown to recipients |
| wanted | VARCHAR(512) NULL | Model's extra-context request; stored and ignored |
| snooze_until | TIMESTAMPTZ NULL | When the in-memory snooze (if any) expires |
| preset_id | VARCHAR(32) NULL | Preset that produced a `JUDGE` row |
| model | VARCHAR(255) NULL | Effective model of that preset |
| latency_ms | INT NULL | Model call latency |
| context_json | TEXT NULL | Prompt context that was sent (or built before a failover) |
| error | VARCHAR(1024) NULL | Failover detail (`ClassName: message`), never a secret |

Indexes: `idx_notification_verdicts_cam_record (cam_id, record_timestamp DESC)` for `/verdicts` and
the history block; `idx_notification_verdicts_created (created_at)` for `/status` 24h counters.

### app_settings

| Column | Type | Purpose |
|--------|------|---------|
| setting_key | VARCHAR(64) | PK; hierarchical key |
| setting_value | VARCHAR(2048) | Serialized scalar |
| updated_at | TIMESTAMPTZ | |
| updated_by | VARCHAR(255) NULL | OWNER username, NULL for migration-seeded |

Seeded with `notifications.recording.global_enabled=true` and `notifications.signal.global_enabled=true`.

Schedule keys `notifications.recording.schedule.{enabled,window,zone}` are NOT seeded — they are
created on first configuration via `/notifications`; absent keys mean "schedule disabled".

AI-description keys are not seeded either — both are written by `/ai`
(`AppSettingsDescriptionRuntimeSettings` in core, `application/`):

| Key | Type | Absent means |
|-----|------|--------------|
| `ai.description.preset.active` | string, a preset id | nothing chosen: `default-preset`, else the first usable preset of the catalog |
| `ai.description.enabled` | boolean | `true` — descriptions are on; `APP_AI_DESCRIPTION_ENABLED=false` still wins, as the feature beans do not exist then |

Judge keys are not seeded either — written by `/ai` (`AppSettingsJudgeRuntimeSettings`, gated on
`application.ai.judge.enabled=true`):

| Key | Type | Absent means |
|-----|------|--------------|
| `ai.judge.preset.active` | string, a preset id | nothing chosen: `APP_AI_JUDGE_DEFAULT_PRESET`, else the descriptions fallback |
| `ai.judge.enabled` | boolean | `true` — the judge is on; `APP_AI_JUDGE_ENABLED=false` still wins, as the feature beans do not exist then |

`AppSettingsService` caches keys per-process without TTL, absence included, so direct SQL edits to
this table need an application restart — see "Operational Notes" in `telegram-notifications.md`.

**This cache makes the feature single-instance.** A write invalidates only the cache of the process
that performed it, so with two application containers behind one database the preset choice and the
runtime description/judge switch diverge: the container that did not serve the `/ai` tap keeps serving the
previous value until it restarts. The deployment is designed for one instance
(`docker/deploy/docker-compose.yml` runs a single `frigate-analyzer` service); nothing detects or
repairs the split.

## Connection pool

`spring.r2dbc.pool` in `application.yaml`: `initial-size: 10`, `max-size: 100`,
`max-acquire-time: 5s`. The last one is load-bearing and not a default — r2dbc waits for a connection
indefinitely unless told otherwise, so an exhausted pool would suspend a caller rather than fail it.
Some of those callers cannot survive that: the judge's fan-out and its in-flight overflow branch run
under `NonCancellable` inside a pipeline consumer, where an unbounded suspension is interruptible by
nothing at all, shutdown included. With the bound, starvation surfaces as an exception, which every
path already handles. It covers only handing out a connection; a statement that hangs with one in
hand is still up to the caller's own `withTimeout` — see the judge's in `ai-description.md`.

**A cancelled `BEGIN` cannot leak its transaction into the pool.** Spring cancels the opening of a
transaction together with its caller and cleans nothing up, so a coroutine cancelled while its
`BEGIN` is in flight (a `withTimeout` on a stalled database is enough) would put the connection back
with the transaction open — spring-framework#36344, unfixed upstream — and the next borrower would
work inside it: autocommit writes stay uncommitted, and after a `BEGIN READ ONLY` every write fails.
`CancellationSafeTransactionManager` (`core/config/transaction`), the only `ReactiveTransactionManager`
bean, lets a started opening run to its end, and `usingWhen` then rolls back the transaction that
arrived after the cancel. The caller is not delayed; its connection stays acquired until the rollback,
so on a long stall cut-off calls can use up the live connections.
`PROPAGATION_NESTED` is rejected with `NestedTransactionNotSupportedException` (a late rollback to a
savepoint would erase writes of the outer transaction, and without an outer one NESTED is a plain
`BEGIN`). INFO `Transaction was opened after its caller had been cancelled` marks a call
cancelled while its transaction was being opened. Do not check connections on acquisition instead
(`postAllocate`, `validation-query`): bounded by `max-acquire-time`, that round trip turns a database
stall into failures. Why and how: `docs/r2dbc-cancelled-transaction-leak.md`.

**A read made of one query carries no `@Transactional`.** One statement sees one snapshot anyway, and
without a transaction a cut-off read gives its connection back at once instead of holding it until
the stalled database answers `BEGIN` and `ROLLBACK`. Open a transaction only for several statements
that must agree, or for a write. `CancelledTransactionLeakTest` checks the 14 reads that used to
carry one and the reads made of one query added since, listed there by name: add a new one to that
list.

## Patterns

- All repositories use Spring Data R2DBC
- Services return `Mono`/`Flux`, consumed as suspend functions
- Entity classes in `model/persistent/`
- Repositories in `service/repository/`
