---
paths: "modules/telegram/**"
---

# Telegram Bot Integration

Library: `dev.inmo:tgbotapi` (ktgbotapi)

Sub-domain rules (loaded conditionally — see `paths:` in each file):

| File | Loads when working with | Topic |
|------|-------------------------|-------|
| `telegram-export.md` | `**/handler/export/**`, `**/handler/quickexport/**`, `**/handler/cancel/**` | `/export` + Quick Export flow, cancellation, lock-ordering invariant |
| `telegram-notifications.md` | `**/handler/notifications/**` | `/notifications` dialog, callback protocol, per-user/global flag storage |
| `telegram-timeout-bug.md` | `**/TelegramAutoConfiguration*` | Long-polling timeout workaround status |

## Documentation

- Official: https://docs.inmo.dev/tgbotapi/index.html
- Telegram Bot API: https://core.telegram.org/bots/api
- **GitHub source** (for API verification): https://github.com/InsanusMokrassar/ktgbotapi
  - Waiter expectations: `tgbotapi.behaviour_builder/src/commonMain/kotlin/dev/inmo/tgbotapi/extensions/behaviour_builder/expectations/`
  - Triggers: `tgbotapi.behaviour_builder/src/commonMain/kotlin/dev/inmo/tgbotapi/extensions/behaviour_builder/triggers_handling/`
  - Raw source: `https://raw.githubusercontent.com/InsanusMokrassar/ktgbotapi/master/<path>`
- Context7: `/insanusmokrassar/ktgbotapi` for examples

## Components

| Component | Location | Purpose |
|-----------|----------|---------|
| FrigateAnalyzerBot | `telegram/bot/` | Routes registrar + auth/command menus. Polling lifecycle is owned by TelegramBotSupervisor; this class exposes `registerRoutes(ctx)`, `registerDefaultCommands()`, `registerOwnerCommandsIfPossible()` for the supervisor to call. |
| TelegramBotSupervisor | `telegram/bot/supervisor/` | Polling lifecycle — supervised retry-loop with 5s→60s exponential backoff; owns botScope, drives FrigateAnalyzerBot bootstrap on each (re)connect. |
| TelegramLongPollingRunner | `telegram/bot/supervisor/` | Adapter interface isolating ktgbotapi's `buildBehaviourWithLongPolling`. Production impl `KtgBotApiLongPollingRunner` returns `Throwable?` (null on clean exit). Lets supervisor stay testable without `mockkStatic` on a library top-level function. |
| TelegramBotSupervisorHealthIndicator | `telegram/bot/supervisor/` | Spring Actuator `HealthIndicator`; delegates to `supervisor.computeHealth(now)`. `@Profile("!test")` to avoid breaking aggregated /actuator/health in tests. Spring exposes under key `telegramBotSupervisor`. |
| CommandHandler + handlers | `telegram/bot/handler/` | Command-per-class architecture for bot commands |
| TelegramUserService | `telegram/service/` | Manages users (invite, activate, remove) |
| TelegramNotificationService | `telegram/service/` | Notification interface |
| TelegramNotificationServiceImpl | `telegram/service/impl/` | Active notification implementation |
| NoOpTelegramNotificationService | `telegram/service/impl/` | No-op when telegram disabled |
| TelegramNotificationQueue | `telegram/queue/` | Coroutine Channel-based notification queue |
| TelegramNotificationSender | `telegram/queue/` | Actual sending logic from queue |
| NotificationTask | `telegram/queue/` | Notification task data class |
| SharedFrameIds | `telegram/queue/` | Frame `file_id`s of one recording, shared by all its recipients — the first upload feeds the rest |
| DescriptionEditJobRunner | `telegram/queue/` | Launches background "wait for AI → edit placeholders" job (gated by `application.ai.description.enabled=true`) |
| DescriptionEditScope | `telegram/queue/` | Structured coroutine scope for description-edit jobs; `@PreDestroy` cancels in-flight edits |
| AiDescriptionTelegramGuard | `telegram/queue/` | Startup guard — fails fast when `ai.description.enabled=true` but `telegram.enabled=false` |
| RichNotificationRenderer | `telegram/service/impl/` | Builds the rich-message HTML — heading, metadata table, frames, `<details>`; escaping and trimming live here |
| SignalLossTelegramGuard | `telegram/config/` | Startup guard — fails fast when `signal-loss.enabled=true` but `telegram.enabled=false` |
| AuthorizationFilter | `telegram/filter/` | Role-based auth (OWNER, USER) |
| RetryHelper | `telegram/helper/` | `retryBounded` — send retry with backoff 30s → 5min and two bounds: 3 attempts when Telegram answered with an error (or the failure will repeat), 20 when there was no answer; see "Bounded retry" below |
| TelegramProperties | `telegram/config/` | Spring Boot config |

Export/QuickExport/cancellation components are documented in `telegram-export.md`;
`/notifications` dialog components are in `telegram-notifications.md`.

## Notification Queue

- `TelegramNotificationQueue` uses Kotlin Channel (configurable capacity)
- Coroutine-based: producer enqueues, consumer sends via `TelegramNotificationSender`
- Graceful shutdown via `@PreDestroy`
- `@ConditionalOnProperty` — only active when telegram enabled

### Bounded retry: a rejected message costs one recipient, not the queue

`RetryHelper.retryBounded` wraps every send. It retries with backoff 30s → 60s → 2min → 4min, then
5min, and gives up on one of two bounds:

| Failure | Bound | Wall clock |
|---|---|---|
| Telegram **answered** with an error — any `RequestException` except `TooMuchRequestsException` (a 400 on malformed markup, a 403 from a user who blocked the bot, a deleted chat) — or the failure will repeat anyway: an answer the library could not deserialize (`CommonBotException` without an `IOException` cause), a bug in our own send code | 3 attempts | ≈ 1.5 min |
| **No answer**: a 429 that somehow surfaced, an HTTP error without a Bot API envelope (`ApiException`, e.g. a gateway's 502 page), or anything with an `IOException` in its cause chain — network, timeout, proxy, wrapped by the executor as `CommonBotException` | 20 attempts | ≈ 83 min |

A 429 never reaches the helper — ktgbotapi's default `ExceptionsOnlyLimiter` retries it inside
`execute` — and counts as "no answer" if it ever does. When a bound is hit the exception propagates
to `TelegramNotificationQueue.consumeNotifications()`, whose `catch` logs an ERROR with the task, chat
and recording and moves to the next task: the alert for *that* recipient is dropped, every other
recipient and camera continues.

Why two numbers: an error answer is deterministic — the same request gets the same answer — so
retrying it only delays everyone queued behind it, and three attempts merely hedge against a stray
5xx delivered as an answer. A missing answer is an outage that usually passes, and a motion alert
delivered late is worth more than none, up to the point where it is stale anyway. Both numbers are
constants in `RetryHelper` by intent, the same policy as `TelegramBotSupervisor`'s thresholds.

Known residuals:

- A user who blocked the bot no longer stalls the queue, but each of their notifications still
  holds it for ≈ 1.5 min. Deactivating the subscription on a 403 is a separate follow-up.
- When the send gives up for the last recipient of a recording, the shared `descriptionHandle` is
  not cancelled — the sender cannot know it was the last one (see the photo-count note below) — so
  the Claude call runs to completion for nobody.
- Rejections are more likely than before v0.11.0: every notification is now an HTML document against
  four undeclared limits (500 blocks, 16 nesting levels, 50 media, 20 table columns), and
  `SendRichMessage` validates nothing client-side. `LocalVisualizationProperties.maxFrames` is capped
  at `@Max(50)` — the same number as `MAX_MEDIA` — so a config drift cannot exceed Telegram's media
  ceiling, but a collage of more than three frames has never been rendered live: a large
  `LOCAL_VIZ_MAX_FRAMES` is a live-verification item, not something the code guarantees.

Until `79f9e05` (v0.11.0) the retry was infinite: a deterministic failure blocked the single
sequential consumer forever, notifications stopped for every camera and every user until restart, and
once `TELEGRAM_QUEUE_CAPACITY` tasks piled up `enqueue` pushed back-pressure into
`RecordingProcessingFacade`.

## Recording Notification

One recording produces **one** rich message per recipient (`sendRichMessage`, Bot API 10.2).
`RichNotificationRenderer.render(data, DescriptionState, frameCount, language)` builds the whole
HTML — the same call serves the initial send and the later description edit. Signal-loss and
recovery alerts are not rich: they stay plain `SimpleTextNotificationTask` text.

| Block | Built from |
|---|---|
| `<h2>` heading + `<table bordered striped compact>` | `RecordingNotificationData`, i18n keys `notification.recording.*`; when `RecordingNotificationData.late` is set, the heading is `notification.recording.title.late` instead of the title (`{0}` the recording time, `{1}` its age) |
| `<p>` short description | `DescriptionState` — placeholder, model text or fallback; omitted when `Absent` |
| frames | one frame → a bare `<img>`, two or more → `<tg-collage>`; capped at `MAX_MEDIA = 50`, which is also the `@Max` of `LOCAL_VIZ_MAX_FRAMES` (default 10; three frames is the most ever rendered live) |
| `<details>` detailed description | omitted when `Absent` **and when `Failed`** (the `<p>` already carries the reason); the model text is trimmed to whatever is left of `MAX_LENGTH = 32768` |
| Quick Export keyboard | `QuickExportHandler.createExportKeyboard` on the initial send, passed as `reply_markup` — never as HTML buttons. The description edit re-declares `reply_markup` wholesale, so it asks `QuickExportHandler.currentKeyboard(recordingId, chatId, lang)` at edit time: the choice row when nothing runs *in this chat* (the registry is one index for every chat), progress + Cancel for this chat's ACTIVE export, the single "cancelling…" row while it is CANCELLING. After the edit lands the runner asks again and, if the export state moved while the edit was in flight, follows up with one markup-only `editMessageReplyMarkup` — otherwise a progress keyboard for an already-finished export would stay as the last writer with nobody left to repair it |

`<img src="tg://photo?id=fN"/>` and `InputRichMessageMedia.id` must carry the same string
(`RichNotificationRenderer.mediaId`), or Telegram rejects the message.

The late heading is decided by `TelegramNotificationSender` when the queue picks a recipient's task
up, once per task: `RecordingNotificationData.recordedAt` (set at enqueue, together with
`recordedAtTime` — `HH:mm` in the recipient's zone) is compared with the injected `Clock`, and an age
strictly above `NOTIFICATIONS_LATE_THRESHOLD` (`NotificationLateProperties`, service module; `0`
disables) yields a `LateMark` whose age is formatted by `SignalLossMessageFormatter.formatDuration`.
The marked data goes both into the initial render and into `EditTarget`, so the description edit
re-renders the same heading and never recomputes it; send retries do not recompute it either.

Trust boundary: only the three bundle values that *are* markup go in raw — the two
`ai.description.placeholder.*` keys and `ai.description.fallback.unavailable` carry `<i>…</i>`, and
escaping would show the tags. The other ten i18n values (the two titles, the seven table labels, the
`<details>` summary) are escaped — through `msgText`, or, for the late title, with
`escapeTelegramHtml` after the `LateMark` values are filled in — as is everything that came from
outside: `RecordingNotificationData` fields and both model texts. The three raw values are guarded by nothing
but this paragraph: a malformed one is a deterministic 400 on the initial send, i.e. the queue stall
above.

Placeholders are rendered only when all three hold: `descriptionHandle != null`, a non-empty frame
list, and a `DescriptionEditJobRunner` bean. If any is missing, `descriptionHandle` is cancelled
rather than leaving an hourglass nobody will rewrite.

### file_id reuse across recipients

All tasks of one recording share one `SharedFrameIds`, created in `TelegramNotificationServiceImpl`.
The first recipient uploads the bytes and stores the `file_id`s from the send response; the rest
reference them instead of uploading again.

- The cached attempt is made **once and without `retryBounded`**: a stale or unusable id would
  otherwise be retried forever and the upload path would never be reached. If Telegram *answers* the
  cached send with an error — any `RequestException` except a flood-wait; the library recognises
  `wrong file identifier` by its literal text, and a rich-media rejection comes back as
  `RICH_MESSAGE_PHOTO_INVALID` — the holder is invalidated and the frames go out as bytes, with the
  usual bounded retry. A transport failure (no answer at all) keeps the ids for the other recipients;
  this recipient still uploads. A 429 never reaches this code — ktgbotapi's default
  `ExceptionsOnlyLimiter` retries it inside `execute` — and would keep the cache if it did.
- If the photo-id count in the response does not match the number of frames sent — any mismatch,
  not only an undercount — the sender warns and does not cache that answer. It still edits when the
  holder already carries a full list from another recipient (a full list re-declares exactly the
  frames that were sent); only with nothing cached does it return and skip its own edit.
  A short list is unusable both ways: an edit re-declares the media wholesale, so a short array
  would strip frames off a message that was already delivered. `descriptionHandle` is **not**
  cancelled here — it is shared by every recipient of the recording, and a bad answer to one of
  them must not disown the rest.

Photos are collected recursively (`RichBlock.subBlocks`), not by filtering the top-level blocks:
two or more frames go out inside `<tg-collage>`, which comes back as a `RichBlockCollage` container
with the photos one level below.

### Do not emit Bot API 10.3 constructs without a live check

**Verified live on 36.1.0: `<tg-button>`.** Telegram accepted it and the message arrived, but
ktgbotapi 36.1.0 threw while deserializing the response — `RawMessage$$serializer` did not know the
entity. The bot then saw a failed send for a message already in the chat, and `RetryHelper.retryBounded`
sent it again — a deserialization failure counts as an error answer, so up to three copies, not an
endless stream.

**37.0.0 models Bot API 10.3.** In 37.1.0 the rich-text serializer knows `RichTextButton` (`button`),
and `RichBlockSerializer` knows `RichBlockButtons`, `RichBlockDocument` and
`RichBlockExpandableBlockQuotation`. That removes the cause above on paper, but nothing has been
checked live on 37.1.0: keep buttons in `reply_markup` until a live check shows the bot reads back
its own 10.3 message.

**What fails is a block or entity *type* the library does not model.** `RichBlockSerializer`
dispatches on `type` and errors on an unknown one, so a type newer than the library fails as above —
on 36.1.0 every 10.3 type did (`<tg-document>`, `<tg-button>`). Unknown *fields* on a known type are ignored — the
executor's JSON format is lenient — which is why `<table bordered striped compact>` is fine:
`compact` (`is_compact`) is a 10.3 addition, and the 2026-08-31 live check rendered and echoed it
correctly (recorded in the plan at `d2b8f4f:docs/superpowers/plans/2026-08-31-rich-message-notification.md`,
git history only). `<blockquote expandable>` inside a rich message is untested — the expandable
blockquote did work in plain messages before this branch, so the tag itself is not the problem — but on
36.1.0 a new entity type would fail the same way, and that failure mode — a duplicate notification — is
not worth probing in production.

## User Management

- Owner defined in config (`TELEGRAM_OWNER`)
- Users stored in `telegram_users` table
- Owner invites via `/adduser @username`
- Users activate via `/start`

## Bot Commands

| Command | Access | Description |
|---------|--------|-------------|
| /start | All | Activate subscription |
| /help | USER, OWNER | List commands |
| /export | USER, OWNER | Export camera video |
| /timezone | USER, OWNER | Configure timezone |
| /language | USER, OWNER | Configure interface language |
| /notifications | USER, OWNER | Manage notification subscriptions |
| /version | USER, OWNER | Show application version |
| /status | OWNER | Recordings, cameras, detect-servers and (when enabled) the LLM judge snapshot — 24h counters and active snoozes (handler lives in `core`) |
| /ai | OWNER | Two blocks when the judge is on: switch the active description **and** judge presets, turn each on and off (`**/handler/aisettings/**`, `aip:*` / `aip:j:*`, see `ai-description.md`) |
| /verdicts | OWNER | Latest rows from `notification_verdicts` (`/verdicts [cam] [n]`, default 10, max 30; handler lives in `core`) |
| /adduser | OWNER | Invite user |
| /removeuser | OWNER | Remove user |
| /users | OWNER | List all users |

## Bot Architecture

- `FrigateAnalyzerBot` registers commands dynamically from `List<CommandHandler>`.
- Command ordering is controlled by handler metadata (`order`, then command name as tie-breaker).
- Authorization is centralized in bot router via `AuthorizationFilter.authorize()` and `requiredRole`.
- Owner menu registration uses `OwnerActivatedEvent` + `@EventListener` bridge with coroutine launch.

## Bot Supervision

`TelegramBotSupervisor` runs the polling loop with bounded exponential backoff
(`INITIAL_BACKOFF=5s` → `MAX_BACKOFF=60s`, capped). An attempt that ran at least
`STABLE_THRESHOLD=60s` resets backoff on the next failure (long-running pollings
do not inherit stale backoff). Cancellation propagates cleanly without bumping
failure counters.

`TelegramBotSupervisorHealthIndicator` exposes `telegramBotSupervisor` in `/actuator/health`
with one of:

- **UP** — polling has run uninterrupted for ≥ `STABLE_THRESHOLD`.
- **OUT_OF_SERVICE** — startup grace (≤ `STARTUP_GRACE=2m`), transient backoff
  (recent stable run within `HEALTH_STALENESS=5m`), or just (re)connected
  (< `STABLE_THRESHOLD`).
- **DOWN** — supervisor not running, startup failed
  (`STARTUP_FAILURE_THRESHOLD=5` or grace expired), or no stable polling for
  > `HEALTH_STALENESS=5m`.

All thresholds are hardcoded constants in `TelegramBotSupervisor.kt` — by intent,
matching the policy of `WatchRecordsTask` (single-deployment project, no operator
tuning). Does NOT trigger automatic restart — operator must monitor health and
act manually. See `.claude/rules/pipeline.md` §"Health" for the rationale.

## Authorization

`AuthorizationFilter.authorize(...)` returns a `sealed AuthResult`:

| Result | Meaning |
|---|---|
| `Active(role: UserRole, user: TelegramUserDto)` | ACTIVE record found; `role` is `OWNER` or `USER`. |
| `NeedsActivation` | Owner without a DB row (clean DB), or any user with `INVITED` status. Router replies `common.error.activation.required` for every command except `/start` and for non-command text. |
| `Unauthorized` | Not the configured owner and no DB record. Router replies `common.error.unauthorized`. |

The router (`FrigateAnalyzerBot.registerRoutes()`) does an exhaustive `when` over the three branches. `/start` (`requiredRole == null`) bypasses the auth check and is handled directly by `StartCommandHandler`, which performs invite + activate.

## Configuration

| Variable | Default | Purpose |
|----------|---------|---------|
| `TELEGRAM_ENABLED` | true | Enable/disable bot |
| `TELEGRAM_BOT_TOKEN` | - | Bot token |
| `TELEGRAM_OWNER` | - | Owner username (without @) |
| `TELEGRAM_QUEUE_CAPACITY` | 100 | Notification queue size |
| `TELEGRAM_SEND_VIDEO_TIMEOUT` | 3m | Timeout for sending video |
| `TELEGRAM_PROXY_HOST` | (empty) | SOCKS5 proxy host. Empty = no proxy |
| `TELEGRAM_PROXY_PORT` | 1080 | SOCKS5 proxy port |

Disable for development: `java -Dapplication.telegram.enabled=false ...`

## ktgbotapi Waiter API (v37.1.0)

Source: https://github.com/InsanusMokrassar/ktgbotapi

Waiters return `Flow` — no `filter` param, use Flow operators `.filter{}.first()`.

| Function | Returns | Use case |
|----------|---------|----------|
| `waitDataCallbackQuery()` | `Flow<DataCallbackQuery>` | Inline button callbacks (has `.data`, `.message?.chat?.id`) |
| `waitTextMessage()` | `Flow<ChatContentMessage<TextContent>>` | Text input with chatId access (`.chat.id`, `.content.text`) |
| `waitText()` | `Flow<TextContent>` | Text content only (no chatId — prefer `waitTextMessage`) |
| `answer(callbackQuery)` | — | Answer callback query (extension on BehaviourContext) |

All accept optional `initRequest: Request<*>?` and `errorFactory: NullableRequestBuilder<*>`.

```kotlin
// Example: wait for callback with chatId filter
val cb = waitDataCallbackQuery()
    .filter { it.data.startsWith("prefix:") && it.message?.chat?.id == chatId }
    .first()
answer(cb)

// Example: wait for text with chatId filter
val msg = waitTextMessage()
    .filter { it.chat.id == chatId }
    .first()
val text = msg.content.text
```

## Message Type Hierarchy (changed in 34.0.0)

`CommonMessage<T>` was **renamed and re-parented** in 34.0.0. Both facts matter — the rename alone
is a trap:

| ≤ 33.1.0 | ≥ 34.0.0 | Notes |
|---|---|---|
| `CommonMessage<T>` | `ChatContentMessage<T>` | The correct substitution — this is what handler params and `waitTextMessage()` elements use |
| — | `CommonContentMessage<T>` | Textually identical to the old `CommonMessage<T>`, but does **not** extend the new `ChatMessage`, so `reply()` rejects it. Wrong substitution despite looking right |

`reply(to = ...)` now takes `ChatMessage`, not `AccessibleMessage`. Upstream remapped its own
typealiases the same way (`TextMessage` = `ChatContentMessage<TextContent>`).

**Mocking constraint.** `ChatContentMessage` and `CommonContentMessage` are `sealed` and the Kotlin
compiler emits a JVM `PermittedSubclasses` attribute for them, so **MockK cannot proxy them** —
`mockk<ChatContentMessage<…>>()` fails with `IncompatibleClassChangeError`. The sealed chain is
`ChatContentMessage` → `PossiblySentViaBotCommonMessage` → {`BusinessContentMessage`,
`ChannelContentMessage`, `PrivateContentMessage`, `PublicContentMessage`}, of which the first three
are ordinary interfaces. Tests use **`PrivateContentMessage<T>`** — mockable, and semantically right
since the bot works in DMs.

Untyped `coEvery { bot.execute(any()) } returns mockk(relaxed = true)` yields a bare
`java.lang.Object` and throws `ClassCastException` at the suspend resume point. Always give the
stub a concrete type.

