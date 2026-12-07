# Запоздавшие записи — план реализации

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** analyzer заносит файлы, которые уже лежат в новой папке камеры, помечает уведомления о
запоздавших записях и не даёт повторов на пачке, разобранной от новых записей к старым.

**Architecture:** три независимые правки поверх потока «`.mp4` в дереве Frigate → `recordings` →
пайплайн → трекер → Telegram». Папки — в `WatchRecordsLoop` (core). Пометка — данные уведомления
(`RecordingNotificationData`), решение в `TelegramNotificationSender` (telegram) по порогу из
`NotificationLateProperties` (service). Трекер — колонка `updated_at` (миграция `1.0.7.xml`), `LEAST`
для `creation_timestamp` и поиск по промежутку встреч в `ObjectTrackRepository` (service).

**Tech Stack:** Kotlin 2.4.10, Spring Boot 4.1.2, R2DBC/PostgreSQL, Liquibase, ktgbotapi 37.1.0,
JUnit 5, MockK, kotlinx-coroutines-test, AssertJ, Testcontainers (docker compose).

**Spec:** `docs/superpowers/specs/2026-12-07-late-recordings-design.md`

## Global Constraints

- Gradle запускается только через агента `build-runner`, не напрямую. Тесты модуля:
  `./gradlew :frigate-analyzer-<module>:test --tests '<FQN>'`. При ошибках ktlint —
  `./gradlew ktlintFormat` и повтор.
- Интеграционные тесты (`IntegrationTestBase`) поднимают PostgreSQL и Liquibase через
  `docker/test-compose.yml`; нужен Docker. Миграции из `docker/liquibase/migration/` накатываются сами.
- После каждого созданного или изменённого файла — `git add <file>`. Коммит только с явными путями:
  `git commit -m "<msg>" -- <paths>`; `<paths from Files>` в шагах Commit — ровно пути из блока
  Files этой задачи, вместе с документацией. В индексе лежит посторонний
  `.claude/skills/rotating-claude-token/SKILL.md`, он не должен попасть ни в один коммит. Не трогать
  неотслеживаемые `docs/session-transfer-*`, `tmp/`, `.codex` и чужие файлы в `docs/superpowers/`.
- Сообщения коммитов — по-русски, с префиксом (`fix(core): …`, `feat(telegram): …`), без подписей.
- Язык комментариев и KDoc — как в окружающем файле.
- Тексты пометки, ключ `notification.recording.title.late`:
  - ru: `⏰ Запоздало: запись от {0}, {1} назад`
  - en: `⏰ Late: recorded at {0}, {1} ago`

  `{0}` — `HH:mm` в поясе получателя, `{1}` — `SignalLossMessageFormatter.formatDuration`.
- Настройка: переменная `NOTIFICATIONS_LATE_THRESHOLD`, ключ `application.notifications.late.threshold`,
  по умолчанию `PT10M`; `0`/`PT0S` выключает, отрицательное значение валит старт. Пометка — если
  возраст строго больше порога.
- Миграция `docker/liquibase/migration/1.0.7.xml`, автор `zinin`: `object_tracks.updated_at TIMESTAMPTZ
  NOT NULL`, старые строки заполняются из `last_seen_at`, без индекса.
- Не менять: `RegistrationResult.visitedFiles == 0` у любого обхода; текст строки INFO регистрации
  (`Registered N dirs, pruned …`); порядок разбора; звук уведомлений; логику REAPPEARED и cooldown.
- После последней задачи — ревью агентом `general-purpose` на `opus` по шаблону `code-reviewer.md`
  из `superpowers:requesting-code-review`, затем полная сборка через `build-runner`. Перед PR —
  `git rm -r docs/superpowers` и коммит.

## Review Focus

- Запись «из будущего» (часы камеры или Frigate впереди сервера): обычный заголовок, никаких
  отрицательных «назад». Тест — Task 3, `a recording stamped in the future keeps the usual heading`.
- Возраст ровно равен порогу: обычный заголовок. Тест — Task 3,
  `a recording exactly at the threshold keeps the usual heading`.
- Целый час с несколькими камерами появляется одним переносом (массовое копирование): заносятся
  файлы каждой камеры. Тест — Task 1,
  `runIteration indexes recordings already inside a newly created hour directory`.
- В новой папке камеры чужие записи (превью, временный файл, вложенная папка): пропускаются молча и
  сбоями не считаются. Тест — Task 1,
  `indexExistingRecordings indexes every mp4 and ignores foreign entries`.
- Запись старше первой встречи следа больше чем на TTL: новый след, разрыв соблюдается и назад во
  времени. Тест — Task 5, `findActive skips a track first seen more than ttl after the recording`.

---

### Task 1: Файлы, которые уже лежат в новой папке камеры

**Files:**
- Modify: `modules/core/src/main/kotlin/ru/zinin/frigate/analyzer/core/task/WatchRecordsLoop.kt`
- Test: `modules/core/src/test/kotlin/ru/zinin/frigate/analyzer/core/task/WatchRecordsLoopTest.kt`
- Docs: `.claude/rules/pipeline.md`, `.claude/rules/configuration.md`, `README.md`

**Interfaces:**
- Produces:
  - `RegistrationResult.newCameraDirs: List<Path>` — последний параметр, без значения по умолчанию;
  - `internal data class CatchUpResult(val indexed: Int, val failed: Int)` в `WatchRecordsLoop.kt`;
  - `internal suspend fun WatchRecordsLoop.indexExistingRecordings(cameraDir: Path): CatchUpResult`.

- [ ] **Step 1: Write the failing tests** в `WatchRecordsLoopTest`

Хелпер (`bogus.mp4` — файл, который не разбирается):

```kotlin
private fun stubParseAndCreate() {
    every { recordingFileHelper.parse(any()) } answers {
        val file = firstArg<Path>()
        if (file.fileName.toString() == "bogus.mp4") throw IllegalArgumentException("bogus filename")
        RecordingFileDto(
            basePath = file.parent.toString(),
            camId = file.parent.fileName.toString(),
            date = LocalDate.of(2026, 5, 23),
            time = LocalTime.of(12, 0, 5),
            timestamp = Instant.parse("2026-05-23T12:00:05Z"),
        )
    }
    coEvery { recordingEntityHelper.createRecording(any()) } returns UUID.randomUUID()
}
```

Тесты (временные папки — как в соседних тестах, с `deleteRecursively()` в `finally`):

```kotlin
@Test
fun `registerAllDirs reports camera directories it registered for the first time`() {
    // buildCanonicalTree(root); first = registerAllDirs(root, …); second = registerAllDirs(root, …)
    val expected = canonicalRegisteredDirs(root).filter { depthFromRoot(it, root) == CAMERA_DEPTH }.toSet()
    assertEquals(8, expected.size)
    assertEquals(expected, first.newCameraDirs.toSet())
    assertTrue(second.newCameraDirs.isEmpty(), "a repeat walk registers nothing new")
    coVerify(exactly = 0) { recordingEntityHelper.createRecording(any()) }
}

@Test
fun `indexExistingRecordings indexes every mp4 and ignores foreign entries`() = runTest {
    // camera = root/2026-05-23/12/cam1 with 00.05.mp4, 00.15.mp4, thumb.jpg and directory nested/
    stubParseAndCreate()
    assertEquals(CatchUpResult(indexed = 2, failed = 0), loopFor(root).indexExistingRecordings(camera))
    coVerify(exactly = 2) { recordingEntityHelper.createRecording(any()) }
    coVerify {
        recordingEntityHelper.createRecording(match { it.filePath == camera.resolve("00.05.mp4").toAbsolutePath().toString() })
    }
}

@Test
fun `indexExistingRecordings keeps going after one file fails`() = runTest {
    // camera with 00.05.mp4 and bogus.mp4
    stubParseAndCreate()
    assertEquals(CatchUpResult(indexed = 1, failed = 1), loopFor(root).indexExistingRecordings(camera))
}

@Test
fun `indexExistingRecordings counts a directory that vanished as one failure`() = runTest {
    assertEquals(
        CatchUpResult(indexed = 0, failed = 1),
        loopFor(root).indexExistingRecordings(root.resolve("2026-05-23/12/gone")),
    )
}

@Test
fun `runIteration indexes recordings already inside a newly created hour directory`() = runTest {
    // date = root/2026-05-23, registered on a real WatchService. The hour appears at once:
    // build staging/12/cam1/00.05.mp4 and staging/12/cam2/00.05.mp4, then
    // Files.move(staging.resolve("12"), date.resolve("12")).
    stubParseAndCreate()
    // loop runIteration until eventsProcessed > 0, deadline 5 s — as in
    // `runIteration registers new directory and does not call createRecording`
    assertEquals(1, result?.eventsProcessed)
    assertEquals(0, result?.eventFailures)
    coVerify(exactly = 2) { recordingEntityHelper.createRecording(any()) }
    assertTrue(dirs.containsKey(date.resolve("12/cam1")) && dirs.containsKey(date.resolve("12/cam2")))
}

@Test
fun `runIteration treats lost events as neither processed nor failed`() = runTest {
    // mocked key whose only event has kind() == StandardWatchEventKinds.OVERFLOW and context() == null
    assertEquals(0, result.eventsProcessed)
    assertEquals(0, result.eventFailures)
    coVerify(exactly = 0) { recordingEntityHelper.createRecording(any()) }
}
```

Последний тест проходит и до правки: в core нет перехвата журнала, поэтому строку WARN о потере
событий проверяет ревью, а тест держит счётчики.

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew :frigate-analyzer-core:test --tests 'ru.zinin.frigate.analyzer.core.task.WatchRecordsLoopTest'`
Expected: компиляция падает — `newCameraDirs`, `CatchUpResult`, `indexExistingRecordings` не найдены.

- [ ] **Step 3: Implement in `WatchRecordsLoop.kt`**

- `registerAllDirs` собирает `newCameraDirs` внутри лямбды `computeIfAbsent`, когда
  `depthFromRoot(dir, root) == CAMERA_DEPTH`. KDoc поля: папки камер, получившие ключ слежки в этом
  обходе; `runIteration` заносит `.mp4`, уже лежащие в них; обход при старте и пересоздание слежки
  список не используют.
- `private suspend fun indexRecording(file: Path, createdAt: Instant): UUID` — нынешнее тело ветки
  файла (`recordingFileHelper.parse` и `createRecording(CreateRecordingRequest(…))`). Ветка
  `ENTRY_CREATE` зовёт его с `Files.readAttributes(fullPath, BasicFileAttributes::class.java)` и
  оставляет свою строку INFO `Recording id: …`.
- `indexExistingRecordings(cameraDir)`:
  - только прямые потомки, по имени;
  - атрибуты — `Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)`;
  - берутся только `isRegularFile` с именем на `.mp4`, для каждого `indexRecording(child, attrs.creationTime().toInstant())`;
  - `CancellationException` пробрасывается;
  - любое другое исключение на файле — WARN `Catch-up: skipping $file (${e.message})` и `failed++`;
  - `IOException` при чтении папки — WARN и `CatchUpResult(indexed = 0, failed = 1)`;
  - при `indexed > 0` — INFO `Catch-up: indexed $indexed recordings already present in $cameraDir`.
- Ветка папки в `runIteration`:
  `registerAllDirs(…).newCameraDirs.forEach { eventFailures += indexExistingRecordings(it).failed }`;
  `processed` по-прежнему растёт на единицу за событие.
- Перед фильтром `ENTRY_CREATE`: событие `OVERFLOW` — WARN
  `Watch events lost (OVERFLOW) in $dir: recordings created there meanwhile may be missing` и
  `continue`; это не обработка и не сбой.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew :frigate-analyzer-core:test --tests 'ru.zinin.frigate.analyzer.core.task.*'`
Expected: PASS (включая `WatchRecordsTaskTest`, `FirstTimeScanTaskTest` и старые тесты
`registerAllDirs`).

- [ ] **Step 5: Update the docs**

- `.claude/rules/pipeline.md`, «Selective watching». После абзаца об инварианте
  `visitedFiles == 0`: сам обход файлов не перебирает, но за обходом во время работы следует
  догонка — `runIteration` перебирает прямые `.mp4` в каждой впервые зарегистрированной папке камеры
  (`RegistrationResult.newCameraDirs`) и заносит их create-or-find, потому что Frigate создаёт
  `HH/<camera>/` и кладёт туда первый сегмент раньше, чем появляется ключ слежки. Старт и пересоздание
  WatchService список не используют. Одна строка INFO на папку, где нашлись файлы. Файл, попавший
  между регистрацией и перебором, придёт дважды и даст одно WARN `Recording already exists`.
  `OVERFLOW` — WARN с именем папки, без перечитывания: в часовой папке камеры не больше
  360 десятисекундных сегментов, а ключ JDK переполняется после 512 событий.
- `.claude/rules/configuration.md`, строка `WATCH_PERIOD`, и `README.md`, строка `WATCH_PERIOD`
  в «Core»: файлы, появившиеся позже (скопированные задним числом), замечаются, только пока их дата
  внутри окна; папка с более старой датой пропускается (`Skipping old directory`).

- [ ] **Step 6: Commit**

```bash
git add modules/core/src/main/kotlin/ru/zinin/frigate/analyzer/core/task/WatchRecordsLoop.kt \
  modules/core/src/test/kotlin/ru/zinin/frigate/analyzer/core/task/WatchRecordsLoopTest.kt \
  .claude/rules/pipeline.md .claude/rules/configuration.md README.md
git commit -m "fix(core): заносить записи, которые уже лежат в новой папке камеры" -- \
  modules/core/src/main/kotlin/ru/zinin/frigate/analyzer/core/task/WatchRecordsLoop.kt \
  modules/core/src/test/kotlin/ru/zinin/frigate/analyzer/core/task/WatchRecordsLoopTest.kt \
  .claude/rules/pipeline.md .claude/rules/configuration.md README.md
```

---

### Task 2: Заголовок запоздавшего уведомления

**Files:**
- Modify: `modules/telegram/src/main/kotlin/ru/zinin/frigate/analyzer/telegram/service/model/RecordingNotificationData.kt`
- Modify: `modules/telegram/src/main/kotlin/ru/zinin/frigate/analyzer/telegram/service/impl/RichNotificationRenderer.kt`
- Modify: `modules/telegram/src/main/resources/messages_ru.properties`, `modules/telegram/src/main/resources/messages_en.properties`
- Test: `modules/telegram/src/test/kotlin/ru/zinin/frigate/analyzer/telegram/service/impl/RichNotificationRendererTest.kt`
- Docs: `.claude/rules/telegram.md`

**Interfaces:**
- Produces:
  - `data class LateMark(val time: String, val age: String)` в `RecordingNotificationData.kt`;
  - `RecordingNotificationData.late: LateMark? = null` — последний параметр;
  - ключ `notification.recording.title.late` в обоих бандлах.

- [ ] **Step 1: Write the failing tests** в `RichNotificationRendererTest` (фабрика `data()` уже есть)

```kotlin
@Test
fun `a late mark replaces the heading`() {
    val html = renderer.render(data().copy(late = LateMark(time = "12:45", age = "2 h 5 min")), DescriptionState.Absent, 1, "en")
    assertContains(html, "<h2>⏰ Late: recorded at 12:45, 2 h 5 min ago</h2>")
    assertFalse(html.contains("Recording processing complete"))
}

@Test
fun `the late heading is localized`() {
    val html = renderer.render(data().copy(late = LateMark(time = "12:45", age = "2 ч 5 мин")), DescriptionState.Absent, 1, "ru")
    assertContains(html, "<h2>⏰ Запоздало: запись от 12:45, 2 ч 5 мин назад</h2>")
}

@Test
fun `without a late mark the heading stays as it was`() {
    assertContains(renderer.render(data(), DescriptionState.Absent, 1, "en"), "<h2>📹 Recording processing complete</h2>")
}

@Test
fun `late heading values are escaped`() {
    val html = renderer.render(data().copy(late = LateMark(time = "<b>", age = "R&D")), DescriptionState.Absent, 1, "en")
    assertContains(html, "&lt;b&gt;")
    assertContains(html, "R&amp;D")
}

@Test
fun `the late heading survives every description state`() {
    val late = data().copy(late = LateMark(time = "12:45", age = "2 h 5 min"))
    listOf(DescriptionState.Pending, DescriptionState.Failed, DescriptionState.Ready(DescriptionResult(short = "s", detailed = "d")))
        .forEach { state ->
            assertContains(renderer.render(late, state, 1, "en"), "<h2>⏰ Late: recorded at 12:45, 2 h 5 min ago</h2>")
        }
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew :frigate-analyzer-telegram:test --tests 'ru.zinin.frigate.analyzer.telegram.service.impl.RichNotificationRendererTest'`
Expected: компиляция падает — `LateMark` и параметр `late` не найдены.

- [ ] **Step 3: Implement**

- `LateMark` и `late` в `RecordingNotificationData.kt`. KDoc: пометку ставит отправитель в момент
  отправки, рендерер по ней меняет заголовок; оба значения уже отформатированы.
- В `RichNotificationRenderer.render` заголовок `<h2>`: при `data.late != null` —
  `escapeTelegramHtml(msg.get(KEY_TITLE_LATE, language, late.time, late.age))`, иначе
  `msgText(KEY_TITLE, language)`. Константа `KEY_TITLE_LATE = "notification.recording.title.late"`.
  В KDoc класса, в абзаце о границе доверия: заголовок запоздавшего уведомления экранируется целиком
  после подстановки.
- Бандлы, рядом с `notification.recording.title`:
  - `messages_ru.properties`: `notification.recording.title.late=⏰ Запоздало: запись от {0}, {1} назад`
  - `messages_en.properties`: `notification.recording.title.late=⏰ Late: recorded at {0}, {1} ago`

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew :frigate-analyzer-telegram:test`
Expected: PASS, в том числе `MessageKeyParityTest`.

- [ ] **Step 5: Update `.claude/rules/telegram.md`**

- «Recording Notification», строка заголовка и таблицы: при `RecordingNotificationData.late` заголовок
  берётся из `notification.recording.title.late` (`{0}` время, `{1}` возраст).
- В абзаце «Trust boundary» вместо «The other nine i18n values» перечислить десять: оба заголовка,
  семь подписей, заголовок `<details>`. Заголовок запоздавшего уведомления экранируется после
  подстановки значений `LateMark`.

- [ ] **Step 6: Commit**

```bash
git add <paths from Files>
git commit -m "feat(telegram): заголовок запоздавшего уведомления" -- <paths from Files>
```

---

### Task 3: Решение «запоздало» в момент отправки

**Files:**
- Create: `modules/service/src/main/kotlin/ru/zinin/frigate/analyzer/service/config/NotificationLateProperties.kt`
- Modify: `modules/core/src/main/kotlin/ru/zinin/frigate/analyzer/core/FrigateAnalyzerApplication.kt`
- Modify: `modules/core/src/main/resources/application.yaml`
- Modify: `modules/telegram/src/main/kotlin/ru/zinin/frigate/analyzer/telegram/service/model/RecordingNotificationData.kt`
- Modify: `modules/telegram/src/main/kotlin/ru/zinin/frigate/analyzer/telegram/service/impl/TelegramNotificationServiceImpl.kt`
- Modify: `modules/telegram/src/main/kotlin/ru/zinin/frigate/analyzer/telegram/queue/TelegramNotificationSender.kt`
- Create (test): `modules/core/src/test/kotlin/ru/zinin/frigate/analyzer/core/config/properties/NotificationLatePropertiesBindingTest.kt`
- Test: `modules/telegram/src/test/kotlin/ru/zinin/frigate/analyzer/telegram/queue/TelegramNotificationSenderTest.kt`
- Test: `modules/telegram/src/test/kotlin/ru/zinin/frigate/analyzer/telegram/service/impl/TelegramNotificationServiceImplTest.kt`
- Docs: `.claude/rules/configuration.md`, `.claude/rules/telegram.md`, `README.md`, `docker/deploy/.env.example`

**Interfaces:**
- Consumes:
  - `LateMark`, `RecordingNotificationData.late` (Task 2);
  - `SignalLossMessageFormatter.formatDuration(duration: Duration, language: String): String` —
    так же берёт длительности `StatusMessageFormatter`.
- Produces:
  - `NotificationLateProperties(threshold: Duration = Duration.ofMinutes(10))` с `val enabled: Boolean`;
  - `RecordingNotificationData.recordedAt: Instant? = null` и `recordedAtTime: String? = null`;
  - `TelegramNotificationSender(bot, quickExportHandler, renderer, editJobRunner, clock: Clock, lateProperties: NotificationLateProperties, durationFormatter: SignalLossMessageFormatter)`;
  - `internal fun TelegramNotificationSender.lateMark(data: RecordingNotificationData, language: String): LateMark?`.

- [ ] **Step 1: Write the failing tests**

`NotificationLatePropertiesBindingTest` (AssertJ и `ProductionYamlBinder`, как в
`RecordsWatcherPropertiesBindingTest`; префикс `application.notifications.late`):

```kotlin
@Test
fun `with nothing set the late threshold is ten minutes`() {
    assertThat(bind().threshold).isEqualTo(Duration.ofMinutes(10))
}

@Test
fun `NOTIFICATIONS_LATE_THRESHOLD=0 turns the mark off`() {
    val props = bind(env = mapOf("NOTIFICATIONS_LATE_THRESHOLD" to "0"))
    assertThat(props.threshold).isEqualTo(Duration.ZERO)
    assertThat(props.enabled).isFalse()
}

@Test
fun `a negative threshold fails binding`() {
    assertThatThrownBy { bind(env = mapOf("NOTIFICATIONS_LATE_THRESHOLD" to "-PT1M")) }
        .hasRootCauseInstanceOf(IllegalArgumentException::class.java)
}
```

`TelegramNotificationSenderTest`:
- `private val now = Instant.parse("2026-12-07T11:00:00Z")`, `private val clock = Clock.fixed(now, ZoneOffset.UTC)`;
- отправитель — `TelegramNotificationSender(bot, quickExportHandler, renderer, runnerProvider, clock, NotificationLateProperties(), SignalLossMessageFormatter(msg))`;
- `data()` получает параметры `recordedAt: Instant? = null`, `recordedAtTime: String? = null`;
- `createTask` — параметр `data: RecordingNotificationData = data()`.

Язык задач — `ru`.

```kotlin
@Test
fun `a recording older than the threshold goes out under the late heading`() = runTest {
    val requests = mutableListOf<Request<*>>()
    coEvery { bot.execute(capture(requests)) } returns richResult(count = 2)
    sender.send(createTask(data = data(recordedAt = now.minus(Duration.ofMinutes(125)), recordedAtTime = "12:45")))
    assertContains(assertIs<SendRichMessage>(requests.single()).richMessage.html!!, "<h2>⏰ Запоздало: запись от 12:45, 2 ч 5 мин назад</h2>")
}

@Test
fun `a recording exactly at the threshold keeps the usual heading`() = runTest {
    // recordedAt = now - 10 min, recordedAtTime = "10:50"
    assertContains(html, "Обработка записи завершена")
    assertFalse(html.contains("Запоздало"))
}

@Test
fun `a recording stamped in the future keeps the usual heading`() = runTest {
    // recordedAt = now + 1 min — same two assertions
}

@Test
fun `a zero threshold never marks a notification`() = runTest {
    // a second sender with NotificationLateProperties(threshold = Duration.ZERO); recordedAt = now - 5 h
    // same two assertions
}

@Test
fun `the description edit keeps the late heading`() = runTest {
    enableDescriptionBeans()
    // send a task with recordedAt = now - 125 min, recordedAtTime = "12:45" and a CompletableDeferred handle,
    // complete it with DescriptionResult, join runner.lastLaunchedJobForTests()
    val edit = assertIs<EditChatMessageText>(requests.last())
    assertContains(edit.richMessage!!.html!!, "<h2>⏰ Запоздало: запись от 12:45, 2 ч 5 мин назад</h2>")
}
```

`TelegramNotificationServiceImplTest`:

```kotlin
@Test
fun `task data carries the recording time in the recipient's zone`() = runTest {
    // createRecording().copy(recordTimestamp = Instant.parse("2026-12-07T09:45:30Z")),
    // one UserZoneInfo(chatId, zone = ZoneId.of("Europe/Moscow"), language = "ru"), capture the task
    assertEquals(Instant.parse("2026-12-07T09:45:30Z"), taskSlot.captured.data.recordedAt)
    assertEquals("12:45", taskSlot.captured.data.recordedAtTime)
    assertNull(taskSlot.captured.data.late, "the mark is decided when the queue sends, not at enqueue")
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew :frigate-analyzer-telegram:test` и
`./gradlew :frigate-analyzer-core:test --tests 'ru.zinin.frigate.analyzer.core.config.properties.NotificationLatePropertiesBindingTest'`
Expected: компиляция падает — нет `NotificationLateProperties`, `recordedAt`, `recordedAtTime`.

- [ ] **Step 3: Implement**

- `NotificationLateProperties` — рядом с `NotificationCooldownProperties` и в его стиле:

  ```kotlin
  @ConfigurationProperties(prefix = "application.notifications.late")
  @Validated
  data class NotificationLateProperties(
      val threshold: Duration = Duration.ofMinutes(10),
  ) {
      init {
          require(!threshold.isNegative) {
              "application.notifications.late.threshold must be >= PT0S (PT0S disables the mark), got $threshold"
          }
      }

      val enabled: Boolean
          get() = !threshold.isZero
  }
  ```

  KDoc: что меряется (сейчас − время записи, в момент, когда очередь Telegram берёт задачу) и что
  причина опоздания не важна.
- Добавить класс в `@EnableConfigurationProperties` в `FrigateAnalyzerApplication`.
- `application.yaml`, внутри `application.notifications:` рядом с `cooldown:`:

  ```yaml
      late:
        # Notifications for recordings older than this when they are sent get the "⏰ Late"
        # heading instead of the usual one. 0 / PT0S turns the mark off.
        threshold: ${NOTIFICATIONS_LATE_THRESHOLD:PT10M}
  ```

- `RecordingNotificationData`: `recordedAt: Instant? = null` (начало записи; по нему отправитель меряет
  опоздание, `null` — не мерить) и `recordedAtTime: String? = null` («ЧЧ:мм» в поясе получателя),
  оба перед `late`.
- `TelegramNotificationServiceImpl.buildNotificationData`: `recordedAt = recording.recordTimestamp`,
  `recordedAtTime = recording.recordTimestamp.atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm"))`
  (форматтер — `private val` в companion).
- `TelegramNotificationSender`:
  - `lateMark` возвращает `null`, если `!lateProperties.enabled`, нет `recordedAt` или
    `recordedAtTime` либо `Duration.between(recordedAt, clock.instant()) <= threshold`;
  - иначе — `LateMark(time = recordedAtTime, age = durationFormatter.formatDuration(age, language))`;
  - в начале `sendRecording`: `val data = task.data.copy(late = lateMark(task.data, lang))`. Это
    `data` идёт и в `renderer.render`, и в `EditTarget(data = …)`, поэтому правка ничего не
    пересчитывает.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew :frigate-analyzer-telegram:test :frigate-analyzer-service:test` и
`./gradlew :frigate-analyzer-core:test --tests 'ru.zinin.frigate.analyzer.core.config.properties.*'`
Expected: PASS.

- [ ] **Step 5: Update the docs**

- `.claude/rules/configuration.md`, таблица «Notifications» — строка:
  `| NOTIFICATIONS_LATE_THRESHOLD | PT10M | Age (now − recordTimestamp) above which a recording notification gets the late heading (notification.recording.title.late). Measured when the Telegram queue picks the task up, once per recipient; the description edit keeps it. 0 / PT0S turns it off, a negative value fails startup. |`
- `.claude/rules/telegram.md`, «Recording Notification»: пометку решает `TelegramNotificationSender`
  в момент, когда берёт задачу; данные с пометкой уходят и в отправку, и в `EditTarget`.
- `README.md`:
  - строка в таблице «Telegram»:
    `| NOTIFICATIONS_LATE_THRESHOLD | PT10M | A notification for a recording older than this when it is sent gets the "⏰ Late: recorded at 12:45, 2 h 5 min ago" heading; 0 turns the mark off |`;
  - в «Notifications» одно предложение: запись, дошедшая до Telegram позже порога (догон, медленный
    детектор, записи, скопированные задним числом), приходит с этим заголовком, чтобы её не приняли
    за то, что происходит сейчас.
- `docker/deploy/.env.example`, после блока cooldown:

  ```
  # --- Late notifications ---
  # A notification for a recording older than this when it is sent gets the heading
  # "⏰ Late: recorded at 12:45, 2 h 5 min ago" instead of the usual one. 0 turns it off.
  # NOTIFICATIONS_LATE_THRESHOLD=PT10M
  ```

- [ ] **Step 6: Commit**

```bash
git add <paths from Files>
git commit -m "feat(telegram): помечать уведомление о записи старше NOTIFICATIONS_LATE_THRESHOLD" -- <paths from Files>
```

---

### Task 4: `updated_at` у следа и уборка по нему

**Files:**
- Create: `docker/liquibase/migration/1.0.7.xml`
- Modify: `docker/liquibase/migration/master_frigate_analyzer.xml`
- Modify: `modules/model/src/main/kotlin/ru/zinin/frigate/analyzer/model/persistent/ObjectTrackEntity.kt`
- Modify: `modules/service/src/main/kotlin/ru/zinin/frigate/analyzer/service/repository/ObjectTrackRepository.kt`
- Modify: `modules/service/src/main/kotlin/ru/zinin/frigate/analyzer/service/impl/ObjectTrackerServiceImpl.kt`
- Modify: `modules/core/src/main/kotlin/ru/zinin/frigate/analyzer/core/task/ObjectTracksCleanupTask.kt` (KDoc)
- Test: `modules/core/src/test/kotlin/ru/zinin/frigate/analyzer/core/repository/ObjectTrackRepositoryTest.kt`
- Test: `modules/service/src/test/kotlin/ru/zinin/frigate/analyzer/service/impl/ObjectTrackerServiceImplTest.kt`
- Test: `modules/core/src/test/kotlin/ru/zinin/frigate/analyzer/core/judge/JudgeContextBuilderTest.kt` (только конструктор)
- Docs: `.claude/rules/database.md`, `.claude/rules/configuration.md`, `.claude/rules/pipeline.md`

**Interfaces:**
- Produces:
  - `ObjectTrackEntity.updatedAt: Instant?` — `@Column("updated_at")`, последний параметр
    конструктора, без значения по умолчанию;
  - `ObjectTrackRepository.updateOnMatch(id, x1, y1, x2, y2, lastSeenAt, lastRecordingId, updatedAt: Instant): Long`.

- [ ] **Step 1: Write the failing tests**

В фабрике `track(...)` из `ObjectTrackRepositoryTest` появляется параметр
`updatedAt: Instant = lastSeenAt`, и уходит в сущность. Старый тест `deleteExpired` на нём остаётся
верным.

```kotlin
@Test
fun `updateOnMatch stamps updated_at`() {
    runBlocking {
        val recording = recording(baseTime)
        recordingRepository.save(recording)
        val track = repository.save(track(lastSeenAt = baseTime.minusSeconds(60), updatedAt = baseTime.minusSeconds(3600)))
        repository.updateOnMatch(
            id = track.id!!, x1 = 0f, y1 = 0f, x2 = 1f, y2 = 1f,
            lastSeenAt = baseTime, lastRecordingId = recording.id!!, updatedAt = baseTime.plusSeconds(5),
        )
        assertEquals(baseTime.plusSeconds(5), repository.findById(track.id!!)!!.updatedAt)
    }
}

@Test
fun `deleteExpired goes by updated_at, not by last_seen_at`() {
    runBlocking {
        val lateBatch = repository.save(track(lastSeenAt = baseTime.minusSeconds(3 * 3600), updatedAt = baseTime))
        val idle = repository.save(track(lastSeenAt = baseTime, updatedAt = baseTime.minusSeconds(300)))
        assertEquals(1L, repository.deleteExpired(baseTime.minusSeconds(120)))
        assertNotNull(repository.findById(lateBatch.id!!))
        assertNull(repository.findById(idle.id!!))
    }
}
```

`ObjectTrackerServiceImplTest`. Существующие моки `updateOnMatch` получают восьмой `any()`, фабрика
следа — `updatedAt = lastSeen`. Запись и детекции — через хелперы файла.

```kotlin
@Test
fun `a new track is stamped with server time while last seen stays the recording time`() = runTest {
    // recording two hours old: recordTimestamp = fixedNow - 2 h; no active tracks; capture repo.save
    assertEquals(fixedNow, saved.captured.updatedAt)
    assertEquals(fixedNow.minusSeconds(7200), saved.captured.lastSeenAt)
}

@Test
fun `a match stamps server time`() = runTest {
    // one active track matching the detection
    coVerify { repo.updateOnMatch(existing.id!!, any(), any(), any(), any(), any(), any(), fixedNow) }
}
```

`JudgeContextBuilderTest` — в позиционный `ObjectTrackEntity(...)` одиннадцатым аргументом идёт
`ts.minusSeconds(60)`.

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew :frigate-analyzer-service:test --tests 'ru.zinin.frigate.analyzer.service.impl.ObjectTrackerServiceImplTest'`
Expected: компиляция падает — нет `updatedAt`.

- [ ] **Step 3: Implement**

- `docker/liquibase/migration/1.0.7.xml` (заголовок `databaseChangeLog` — как в `1.0.6.xml`):

  ```xml
  <changeSet author="zinin" id="20261207-01-object-tracks-updated-at">
      <comment>Server time of the last insert or match of a track; cleanup goes by it instead of the recording time in last_seen_at</comment>
      <sql>
          ALTER TABLE object_tracks ADD COLUMN updated_at TIMESTAMPTZ;
          UPDATE object_tracks SET updated_at = last_seen_at;
          ALTER TABLE object_tracks ALTER COLUMN updated_at SET NOT NULL;
      </sql>
      <rollback>
          ALTER TABLE object_tracks DROP COLUMN IF EXISTS updated_at;
      </rollback>
  </changeSet>
  ```

  и `<include file="1.0.7.xml" relativeToChangelogFile="true"/>` в `master_frigate_analyzer.xml`.
  Заполнение старых строк автотест не покрывает: тестовый Liquibase накатывает миграции на пустую
  базу. Три оператора проверяет ревью.
- `ObjectTrackEntity.updatedAt`, как в Interfaces.
- `updateOnMatch`: параметр `@Param("updatedAt") updatedAt: Instant` и `updated_at = :updatedAt` в SET.
- `deleteExpired`: `DELETE FROM object_tracks WHERE updated_at < :threshold`.
- `ObjectTrackerServiceImpl.evaluateLocked`: `val now = Instant.now(clock)` один раз на запись;
  `updatedAt = now` при вставке и в `updateOnMatch`. `cleanupExpired` не меняется.
- KDoc `ObjectTracksCleanupTask`: удаляются следы, которых не вставляли и не совпадали с записью с
  момента `now - cleanupRetention` (время сервера, `updated_at`).

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew :frigate-analyzer-service:test` и
`./gradlew :frigate-analyzer-core:test --tests 'ru.zinin.frigate.analyzer.core.repository.*' --tests 'ru.zinin.frigate.analyzer.core.judge.*'`
Expected: PASS.

- [ ] **Step 5: Update the docs**

- `.claude/rules/database.md`, `object_tracks`: строка
  `| updated_at | TIMESTAMPTZ NOT NULL | Server time of the last insert or match (migration 1.0.7); cleanup goes by it |`
  и «Cleanup via `ObjectTracksCleanupTask`» → «by `updated_at`».
- `.claude/rules/configuration.md`, `NOTIFICATIONS_TRACK_CLEANUP_RETENTION`: удаляются строки с
  `updated_at < now() - retention`. `updated_at` — время сервера при последней вставке или совпадении,
  поэтому следы пачки, разбираемой на часы позже, живут, пока её разбирают. Больше TTL.
- `.claude/rules/pipeline.md`, строка `ObjectTracksCleanupTask`: `last_seen_at` → `updated_at` (время сервера).

- [ ] **Step 6: Commit**

```bash
git add <paths from Files>
git commit -m "fix(service): убирать следы трекера по времени последнего обновления на сервере" -- <paths from Files>
```

---

### Task 5: Поиск следа по всему промежутку его встреч

**Files:**
- Modify: `modules/service/src/main/kotlin/ru/zinin/frigate/analyzer/service/repository/ObjectTrackRepository.kt`
- Test: `modules/core/src/test/kotlin/ru/zinin/frigate/analyzer/core/repository/ObjectTrackRepositoryTest.kt`
- Create (test): `modules/core/src/test/kotlin/ru/zinin/frigate/analyzer/core/repository/ObjectTrackerReverseOrderIntegrationTest.kt`
- Docs: `.claude/rules/database.md`, `.claude/rules/configuration.md`

**Interfaces:**
- Consumes: `updateOnMatch(…, updatedAt: Instant)` из Task 4.
- Produces: `findActive(camId: String, minLastSeen: Instant, maxFirstSeen: Instant): List<ObjectTrackEntity>`
  с тем же порядком параметров. Вызовы в `ObjectTrackerServiceImpl` и `JudgeContextBuilder` не
  меняются: они передают `t − ttl` и `t + ttl`.

- [ ] **Step 1: Write the failing tests**

Фабрика `track(...)` получает `creationTimestamp: Instant = lastSeenAt`.

```kotlin
@Test
fun `findActive finds a track whose sightings span the recording`() {
    runBlocking {
        val spanning = repository.save(track(creationTimestamp = baseTime.minusSeconds(600), lastSeenAt = baseTime.plusSeconds(600)))
        assertEquals(listOf(spanning.id), repository.findActive("front", baseTime.minusSeconds(120), baseTime.plusSeconds(120)).map { it.id })
    }
}

@Test
fun `findActive skips a track first seen more than ttl after the recording`() {
    runBlocking {
        repository.save(track(creationTimestamp = baseTime.plusSeconds(300), lastSeenAt = baseTime.plusSeconds(900)))
        assertTrue(repository.findActive("front", baseTime.minusSeconds(120), baseTime.plusSeconds(120)).isEmpty())
    }
}

@Test
fun `updateOnMatch moves the first sighting back for an older recording`() {
    // track(creationTimestamp = baseTime, lastSeenAt = baseTime); updateOnMatch(lastSeenAt = baseTime - 60 s, …)
    assertEquals(baseTime.minusSeconds(60), actual.creationTimestamp)
    assertEquals(baseTime, actual.lastSeenAt)
}

@Test
fun `updateOnMatch keeps the first sighting for a newer recording`() {
    // track(creationTimestamp = baseTime - 60 s, lastSeenAt = baseTime - 60 s); updateOnMatch(lastSeenAt = baseTime, …)
    assertEquals(baseTime.minusSeconds(60), actual.creationTimestamp)
    assertEquals(baseTime, actual.lastSeenAt)
}
```

`ObjectTrackerReverseOrderIntegrationTest : IntegrationTestBase()`:
- поля: `ObjectTrackerService`, `ObjectTrackRepository`, `RecordingEntityRepository`;
- в `@BeforeEach` — `deleteAll()` обоих репозиториев;
- запись — `RecordingEntity` как в `ObjectTrackRepositoryTest.recording(...)`, но камера `reverse-cam`,
  плюс `RecordingDto` с теми же полями;
- детекция — одна, `DetectionEntity(className = "car", confidence = 0.9f, x1 = 100f, y1 = 100f, x2 = 300f, y2 = 300f, …)`.

```kotlin
@Test
fun `a parked car drained newest-first over two hours stays one track`() = runBlocking {
    val newest = Instant.parse("2026-12-03T14:00:00Z")
    // 14:00 back to 12:00 every 10 minutes: four default TTLs (PT30M) of recording time
    val newTracks = (0..12).sumOf { step ->
        val recording = saveRecording(newest.minus(Duration.ofMinutes(10L * step)))
        tracker.evaluate(recording, listOf(car(recording.id))).newTracksCount
    }
    assertEquals(1, newTracks)
    val track = tracks.findAll().toList().single()
    assertEquals(newest.minus(Duration.ofHours(2)), track.creationTimestamp)
    assertEquals(newest, track.lastSeenAt)
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew :frigate-analyzer-core:test --tests 'ru.zinin.frigate.analyzer.core.repository.*'`
Expected: FAIL — `findActive` не находит промежуточный след, `creationTimestamp` не сдвигается, в
интеграционном тесте `newTracks` равно 4.

- [ ] **Step 3: Implement in `ObjectTrackRepository`**

- `findActive`:

  ```sql
  SELECT * FROM object_tracks
  WHERE cam_id = :camId
    AND last_seen_at >= :minLastSeen
    AND creation_timestamp <= :maxFirstSeen
  ```

  KDoc: след подходит записи `t`, если промежуток его встреч `[creation_timestamp, last_seen_at]`
  подходит к `t` ближе TTL с любой стороны. При разборе по порядку это то же, что прежнее окно вокруг
  `last_seen_at`; при разборе от новых к старым пачка продолжает один след.
- `updateOnMatch`: в SET добавить `creation_timestamp = LEAST(creation_timestamp, :lastSeenAt),`.
  Рамка и `last_recording_id` по-прежнему меняются только при `:lastSeenAt >= last_seen_at`.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew :frigate-analyzer-core:test --tests 'ru.zinin.frigate.analyzer.core.repository.*' --tests 'ru.zinin.frigate.analyzer.core.judge.*'`
и `./gradlew :frigate-analyzer-service:test`
Expected: PASS.

- [ ] **Step 5: Update the docs**

- `.claude/rules/database.md`, `object_tracks.creation_timestamp`: самое раннее время записи, где
  встречался след; при совпадении со старой записью сдвигается назад (`LEAST`). Поиск идёт по
  промежутку `[creation_timestamp, last_seen_at]`.
- `.claude/rules/configuration.md`, `NOTIFICATIONS_TRACK_TTL`: запись находит след, если промежуток его
  встреч подходит к ней ближе TTL с любой стороны, поэтому пачка, разобранная от новых к старым,
  продолжает один след.

- [ ] **Step 6: Commit**

```bash
git add <paths from Files>
git commit -m "fix(service): искать след трекера по всему промежутку его встреч" -- <paths from Files>
```

---

### Task 6: Финальные проверки

- [ ] **Step 1:** ревью всей ветки по правилу проекта — агент `general-purpose` на `opus` с шаблоном
  `code-reviewer.md`. Critical и Important исправить; Minor — по правилу владельца.
- [ ] **Step 2:** полная сборка через `build-runner`: `./gradlew build`. Expected: BUILD SUCCESSFUL.
  При ошибках ktlint — `./gradlew ktlintFormat`, `git add` изменённых файлов, коммит, повторная сборка.
- [ ] **Step 3:** `git log --stat master..HEAD -- .claude/skills` пуст: посторонний `SKILL.md` не
  попал ни в один коммит.
