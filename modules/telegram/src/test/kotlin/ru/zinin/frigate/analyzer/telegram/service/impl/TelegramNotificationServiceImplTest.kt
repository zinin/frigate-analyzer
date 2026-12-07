package ru.zinin.frigate.analyzer.telegram.service.impl

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import ru.zinin.frigate.analyzer.ai.description.api.DescriptionResult
import ru.zinin.frigate.analyzer.ai.description.ratelimit.DescriptionRateLimiter
import ru.zinin.frigate.analyzer.common.helper.UUIDGeneratorHelper
import ru.zinin.frigate.analyzer.model.dto.RecordingDto
import ru.zinin.frigate.analyzer.model.dto.VisualizedFrameData
import ru.zinin.frigate.analyzer.service.AppSettingsService
import ru.zinin.frigate.analyzer.telegram.config.TelegramProperties
import ru.zinin.frigate.analyzer.telegram.dto.TelegramUserDto
import ru.zinin.frigate.analyzer.telegram.dto.UserZoneInfo
import ru.zinin.frigate.analyzer.telegram.model.UserStatus
import ru.zinin.frigate.analyzer.telegram.queue.RecordingNotificationTask
import ru.zinin.frigate.analyzer.telegram.queue.SimpleTextNotificationTask
import ru.zinin.frigate.analyzer.telegram.queue.TelegramNotificationQueue
import ru.zinin.frigate.analyzer.telegram.service.TelegramNotificationService
import ru.zinin.frigate.analyzer.telegram.service.TelegramUserService
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TelegramNotificationServiceImplTest {
    private val userService = mockk<TelegramUserService>()
    private val notificationQueue = mockk<TelegramNotificationQueue>()
    private val uuidGeneratorHelper = mockk<UUIDGeneratorHelper>()
    private val signalLossFormatter = mockk<SignalLossMessageFormatter>(relaxed = true)
    private val rateLimiterProvider = mockk<ObjectProvider<DescriptionRateLimiter>>(relaxed = true)
    private val appSettings = mockk<AppSettingsService>()
    private val telegramProperties = TelegramProperties(enabled = true, botToken = "test", owner = "test")
    private val service: TelegramNotificationService =
        TelegramNotificationServiceImpl(
            userService,
            notificationQueue,
            uuidGeneratorHelper,
            signalLossFormatter,
            rateLimiterProvider,
            appSettings,
            telegramProperties,
        )

    private val taskId = UUID.randomUUID()
    private val recordingId = UUID.randomUUID()
    private val chatId = 123L

    private fun createRecording(detectionsCount: Int = 1) =
        RecordingDto(
            id = recordingId,
            creationTimestamp = Instant.now(),
            filePath = "/recordings/camera1/2024-01-01/video.mp4",
            fileCreationTimestamp = Instant.now(),
            camId = "camera1",
            recordDate = LocalDate.of(2024, 1, 1),
            recordTime = LocalTime.of(12, 0),
            recordTimestamp = Instant.now(),
            startProcessingTimestamp = Instant.now(),
            processTimestamp = Instant.now(),
            processAttempts = 1,
            detectionsCount = detectionsCount,
            analyzeTime = 5,
            analyzedFramesCount = 10,
            errorMessage = null,
        )

    @Test
    fun `there are no recipients when every subscriber turned recording notifications off`() =
        runTest {
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(
                    UserZoneInfo(chatId = 100L, zone = ZoneId.of("UTC"), notificationsRecordingEnabled = false),
                    UserZoneInfo(chatId = 200L, zone = ZoneId.of("UTC"), notificationsRecordingEnabled = false),
                )

            assertFalse(service.hasRecordingRecipients())
        }

    @Test
    fun `there are recipients when one subscriber still wants recordings`() =
        runTest {
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(
                    UserZoneInfo(chatId = 100L, zone = ZoneId.of("UTC"), notificationsRecordingEnabled = false),
                    UserZoneInfo(chatId = 200L, zone = ZoneId.of("UTC"), notificationsRecordingEnabled = true),
                )

            assertTrue(service.hasRecordingRecipients())
        }

    @Test
    fun `sendRecordingNotification propagates recordingId to NotificationTask`() =
        runTest {
            val recording = createRecording()
            val visualizedFrames =
                listOf(
                    VisualizedFrameData(frameIndex = 0, visualizedBytes = byteArrayOf(1, 2, 3), detectionsCount = 1),
                )
            val taskSlot = slot<RecordingNotificationTask>()

            coEvery { uuidGeneratorHelper.generateV1() } returns taskId
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(UserZoneInfo(chatId = chatId, zone = ZoneId.of("UTC"), language = "ru"))
            coEvery { notificationQueue.enqueue(capture(taskSlot)) } returns Unit

            service.sendRecordingNotification(recording, visualizedFrames)

            coVerify(exactly = 1) { notificationQueue.enqueue(any()) }
            assertEquals(recordingId, taskSlot.captured.recordingId)
            assertEquals(taskId, taskSlot.captured.id)
            assertEquals(chatId, taskSlot.captured.chatId)
            assertEquals(visualizedFrames, taskSlot.captured.visualizedFrames)
            assertEquals("ru", taskSlot.captured.language)
            assertEquals("camera1", taskSlot.captured.data.camId, "task must carry the camera id as data")
        }

    @Test
    fun `all recipients of one recording share a single frame id holder`() =
        runTest {
            val recording = createRecording()
            val visualizedFrames =
                listOf(
                    VisualizedFrameData(frameIndex = 0, visualizedBytes = byteArrayOf(1), detectionsCount = 1),
                )
            val tasks = mutableListOf<RecordingNotificationTask>()

            coEvery { uuidGeneratorHelper.generateV1() } returnsMany listOf(UUID.randomUUID(), UUID.randomUUID())
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(
                    UserZoneInfo(chatId = 100L, zone = ZoneId.of("Europe/Moscow"), language = "ru"),
                    UserZoneInfo(chatId = 200L, zone = ZoneId.of("Asia/Tokyo"), language = "en"),
                )
            coEvery { notificationQueue.enqueue(capture(tasks)) } returns Unit

            service.sendRecordingNotification(recording, visualizedFrames, descriptionSupplier = null)

            assertEquals(2, tasks.size, "both subscribers must be enqueued")
            assertSame(
                tasks[0].frameIds,
                tasks[1].frameIds,
                "one upload must serve every recipient of the same recording",
            )
        }

    @Test
    fun `sendRecordingNotification skips notification when no detections`() =
        runTest {
            val recording = createRecording(detectionsCount = 0)
            val visualizedFrames = emptyList<VisualizedFrameData>()

            service.sendRecordingNotification(recording, visualizedFrames)

            coVerify(exactly = 0) { notificationQueue.enqueue(any()) }
        }

    @Test
    fun `sendRecordingNotification skips notification when no subscribers`() =
        runTest {
            val recording = createRecording()
            val visualizedFrames = emptyList<VisualizedFrameData>()

            coEvery { userService.getAuthorizedUsersWithZones() } returns emptyList()

            service.sendRecordingNotification(recording, visualizedFrames)

            coVerify(exactly = 0) { notificationQueue.enqueue(any()) }
        }

    @Test
    fun `sendRecordingNotification sends to all subscribers with correct recordingId`() =
        runTest {
            val recording = createRecording()
            val visualizedFrames =
                listOf(
                    VisualizedFrameData(frameIndex = 0, visualizedBytes = byteArrayOf(1), detectionsCount = 1),
                )
            val tasks = mutableListOf<RecordingNotificationTask>()
            val taskId1 = UUID.randomUUID()
            val taskId2 = UUID.randomUUID()

            coEvery { uuidGeneratorHelper.generateV1() } returnsMany listOf(taskId1, taskId2)
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(
                    UserZoneInfo(chatId = 100L, zone = ZoneId.of("Europe/Moscow"), language = "ru"),
                    UserZoneInfo(chatId = 200L, zone = ZoneId.of("Asia/Tokyo"), language = "en"),
                )
            coEvery { notificationQueue.enqueue(capture(tasks)) } returns Unit

            service.sendRecordingNotification(recording, visualizedFrames)

            assertEquals(2, tasks.size)
            tasks.forEach { task ->
                assertEquals(recordingId, task.recordingId)
            }
            assertEquals(taskId1, tasks[0].id)
            assertEquals(taskId2, tasks[1].id)
            assertEquals(100L, tasks[0].chatId)
            assertEquals(200L, tasks[1].chatId)
            assertEquals("ru", tasks[0].language)
            assertEquals("en", tasks[1].language)
        }

    @Test
    fun `sendRecordingNotification skips description when rate limit denies`() =
        runTest {
            val recording = createRecording()
            val visualizedFrames =
                listOf(
                    VisualizedFrameData(frameIndex = 0, visualizedBytes = byteArrayOf(1, 2, 3), detectionsCount = 1),
                )
            val taskSlot = slot<RecordingNotificationTask>()
            var supplierInvocations = 0
            val supplier: () -> Deferred<Result<DescriptionResult>> = {
                supplierInvocations++
                mockk()
            }

            val limiter = mockk<DescriptionRateLimiter>()
            coEvery { limiter.tryAcquire() } returns false
            every { rateLimiterProvider.getIfAvailable() } returns limiter

            coEvery { uuidGeneratorHelper.generateV1() } returns taskId
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(UserZoneInfo(chatId = chatId, zone = ZoneId.of("UTC"), language = "ru"))
            coEvery { notificationQueue.enqueue(capture(taskSlot)) } returns Unit

            service.sendRecordingNotification(recording, visualizedFrames, supplier)

            assertEquals(0, supplierInvocations, "supplier must not be invoked when rate-limit denies")
            assertEquals(null, taskSlot.captured.descriptionHandle)
            coVerify(exactly = 1) { limiter.tryAcquire() }
        }

    @Test
    fun `sendRecordingNotification invokes supplier exactly once below limit and shares handle`() =
        runTest {
            val recording = createRecording()
            val visualizedFrames =
                listOf(
                    VisualizedFrameData(frameIndex = 0, visualizedBytes = byteArrayOf(1, 2, 3), detectionsCount = 1),
                )
            var supplierInvocations = 0
            // Return a real (mock) Deferred so we can assert identity-sharing across recipients.
            val sharedHandle = mockk<Deferred<Result<DescriptionResult>>>()
            val supplier: () -> Deferred<Result<DescriptionResult>> = {
                supplierInvocations++
                sharedHandle
            }

            val limiter = mockk<DescriptionRateLimiter>()
            coEvery { limiter.tryAcquire() } returns true
            every { rateLimiterProvider.getIfAvailable() } returns limiter

            coEvery { uuidGeneratorHelper.generateV1() } returns taskId
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(
                    UserZoneInfo(chatId = 1L, zone = ZoneId.of("UTC"), language = "ru"),
                    UserZoneInfo(chatId = 2L, zone = ZoneId.of("UTC"), language = "ru"),
                    UserZoneInfo(chatId = 3L, zone = ZoneId.of("UTC"), language = "en"),
                )
            val captured = mutableListOf<RecordingNotificationTask>()
            coEvery { notificationQueue.enqueue(any()) } answers {
                captured.add(arg<RecordingNotificationTask>(0))
            }

            service.sendRecordingNotification(recording, visualizedFrames, supplier)

            assertEquals(1, supplierInvocations, "supplier must be invoked exactly once across all recipients")
            coVerify(exactly = 1) { limiter.tryAcquire() }
            coVerify(exactly = 3) { notificationQueue.enqueue(any()) }

            assertEquals(3, captured.size)
            captured.forEach { task ->
                assertSame(sharedHandle, task.descriptionHandle, "all recipients must share the same Deferred instance")
            }
        }

    @Test
    fun `sendRecordingNotification with null descriptionSupplier does not query rate limiter`() =
        runTest {
            // Models the case `application.ai.description.enabled=false` — RecordingProcessingFacade
            // passes a null supplier, the limiter must not be touched.
            val recording = createRecording()
            val visualizedFrames =
                listOf(
                    VisualizedFrameData(frameIndex = 0, visualizedBytes = byteArrayOf(1, 2, 3), detectionsCount = 1),
                )

            coEvery { uuidGeneratorHelper.generateV1() } returns taskId
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(UserZoneInfo(chatId = chatId, zone = ZoneId.of("UTC"), language = "ru"))
            val taskSlot = slot<RecordingNotificationTask>()
            coEvery { notificationQueue.enqueue(capture(taskSlot)) } returns Unit

            service.sendRecordingNotification(recording, visualizedFrames, descriptionSupplier = null)

            assertEquals(null, taskSlot.captured.descriptionHandle)
            verify(exactly = 0) { rateLimiterProvider.getIfAvailable() }
        }

    @Test
    fun `sendRecordingNotification calls supplier when rateLimiter bean is missing (fail-open)`() =
        runTest {
            // AI is enabled (supplier != null) but the limiter bean is somehow not in the context.
            // Per design §3.2, this is a fail-open path: supplier still fires.
            val recording = createRecording()
            val visualizedFrames =
                listOf(
                    VisualizedFrameData(frameIndex = 0, visualizedBytes = byteArrayOf(1, 2, 3), detectionsCount = 1),
                )
            var supplierInvocations = 0
            val supplier: () -> Deferred<Result<DescriptionResult>> = {
                supplierInvocations++
                mockk()
            }

            every { rateLimiterProvider.getIfAvailable() } returns null

            coEvery { uuidGeneratorHelper.generateV1() } returns taskId
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(UserZoneInfo(chatId = chatId, zone = ZoneId.of("UTC"), language = "ru"))
            coEvery { notificationQueue.enqueue(any()) } returns Unit

            service.sendRecordingNotification(recording, visualizedFrames, supplier)

            assertEquals(1, supplierInvocations, "supplier must fire when limiter is absent (fail-open)")
        }

    @Test
    fun `sendRecordingNotification with empty visualizedFrames skips supplier and rate limiter`() =
        runTest {
            // Defensive guard: if facade-side filters ever drift and yield supplier != null while
            // visualizedFrames is empty, the downstream sender cancels descriptionHandle anyway
            // (TelegramNotificationSender no-photo branch). Short-circuiting here keeps the slot.
            val recording = createRecording()
            val visualizedFrames = emptyList<VisualizedFrameData>()
            var supplierInvocations = 0
            val supplier: () -> Deferred<Result<DescriptionResult>> = {
                supplierInvocations++
                mockk()
            }

            coEvery { uuidGeneratorHelper.generateV1() } returns taskId
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(UserZoneInfo(chatId = chatId, zone = ZoneId.of("UTC"), language = "ru"))
            val taskSlot = slot<RecordingNotificationTask>()
            coEvery { notificationQueue.enqueue(capture(taskSlot)) } returns Unit

            service.sendRecordingNotification(recording, visualizedFrames, supplier)

            assertEquals(0, supplierInvocations, "supplier must not fire when visualizedFrames is empty")
            assertEquals(null, taskSlot.captured.descriptionHandle)
            verify(exactly = 0) { rateLimiterProvider.getIfAvailable() }
        }

    @Test
    fun `user with notificationsRecordingEnabled false is filtered out`() =
        runTest {
            every { uuidGeneratorHelper.generateV1() } returns taskId
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(
                    UserZoneInfo(111L, ZoneId.of("UTC"), "en", notificationsRecordingEnabled = false),
                    UserZoneInfo(222L, ZoneId.of("UTC"), "en", notificationsRecordingEnabled = true),
                )

            val captured = slot<RecordingNotificationTask>()
            coEvery { notificationQueue.enqueue(capture(captured)) } returns Unit

            service.sendRecordingNotification(createRecording(detectionsCount = 1), emptyList())

            coVerify(exactly = 1) { notificationQueue.enqueue(any()) }
            assertEquals(222L, captured.captured.chatId)
        }

    @Test
    fun `recording flow does not read global flag (decision service owns the gate)`() =
        runTest {
            coEvery { appSettings.getBoolean(any(), any()) } throws RuntimeException("settings db down")
            every { uuidGeneratorHelper.generateV1() } returns taskId
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(UserZoneInfo(111L, ZoneId.of("UTC"), "en", notificationsRecordingEnabled = true))
            coEvery { notificationQueue.enqueue(any()) } returns Unit

            service.sendRecordingNotification(createRecording(detectionsCount = 1), emptyList())

            coVerify(exactly = 1) { notificationQueue.enqueue(any()) }
            coVerify(exactly = 0) { appSettings.getBoolean(any(), any()) }
        }

    private fun ownerDto(
        languageCode: String?,
        status: UserStatus = UserStatus.ACTIVE,
        ownerChatId: Long? = 42L,
    ) = TelegramUserDto(
        id = UUID.randomUUID(),
        username = "test",
        chatId = ownerChatId,
        userId = 100L,
        firstName = "Owner",
        lastName = null,
        status = status,
        creationTimestamp = Instant.now(),
        activationTimestamp = if (status == UserStatus.ACTIVE) Instant.now() else null,
        languageCode = languageCode,
    )

    @Test
    fun `sendOwnerMessage invokes builder with owner languageCode and enqueues result`() =
        runTest {
            coEvery { userService.findByUsernameIgnoreCase("test") } returns ownerDto(languageCode = "ru")
            coEvery { uuidGeneratorHelper.generateV1() } returns taskId
            val taskSlot = slot<SimpleTextNotificationTask>()
            coEvery { notificationQueue.enqueue(capture(taskSlot)) } returns Unit
            val received = mutableListOf<String>()

            service.sendOwnerMessage { language ->
                received += language
                "hello-$language"
            }

            assertEquals(listOf("ru"), received)
            assertEquals("hello-ru", taskSlot.captured.text)
            assertEquals(42L, taskSlot.captured.chatId)
            assertEquals(taskId, taskSlot.captured.id)
        }

    @Test
    fun `sendOwnerMessage falls back to en when owner languageCode is null`() =
        runTest {
            coEvery { userService.findByUsernameIgnoreCase("test") } returns ownerDto(languageCode = null)
            coEvery { uuidGeneratorHelper.generateV1() } returns taskId
            val taskSlot = slot<SimpleTextNotificationTask>()
            coEvery { notificationQueue.enqueue(capture(taskSlot)) } returns Unit
            val received = mutableListOf<String>()

            service.sendOwnerMessage { language ->
                received += language
                "hello-$language"
            }

            assertEquals(listOf("en"), received)
            assertEquals("hello-en", taskSlot.captured.text)
        }

    @Test
    fun `sendOwnerMessage skips and does not invoke builder when owner not in database`() =
        runTest {
            coEvery { userService.findByUsernameIgnoreCase("test") } returns null
            var invocations = 0

            service.sendOwnerMessage {
                invocations++
                "should-not-be-built"
            }

            assertEquals(0, invocations)
            coVerify(exactly = 0) { notificationQueue.enqueue(any()) }
        }

    @Test
    fun `sendOwnerMessage skips and does not invoke builder when owner is not yet activated`() =
        runTest {
            coEvery { userService.findByUsernameIgnoreCase("test") } returns
                ownerDto(languageCode = "ru", status = UserStatus.INVITED)
            var invocations = 0

            service.sendOwnerMessage {
                invocations++
                "should-not-be-built"
            }

            assertEquals(0, invocations)
            coVerify(exactly = 0) { notificationQueue.enqueue(any()) }
        }

    @Test
    fun `sendOwnerMessage skips and does not invoke builder when owner has no chatId`() =
        runTest {
            coEvery { userService.findByUsernameIgnoreCase("test") } returns
                ownerDto(languageCode = "ru", ownerChatId = null)
            var invocations = 0

            service.sendOwnerMessage {
                invocations++
                "should-not-be-built"
            }

            assertEquals(0, invocations)
            coVerify(exactly = 0) { notificationQueue.enqueue(any()) }
        }

    @Test
    fun `task data carries the recording time in the recipient's zone`() =
        runTest {
            val recording = createRecording().copy(recordTimestamp = Instant.parse("2026-12-07T09:45:30Z"))
            val visualizedFrames =
                listOf(VisualizedFrameData(frameIndex = 0, visualizedBytes = byteArrayOf(1), detectionsCount = 1))
            val taskSlot = slot<RecordingNotificationTask>()
            coEvery { uuidGeneratorHelper.generateV1() } returns taskId
            coEvery { userService.getAuthorizedUsersWithZones() } returns
                listOf(UserZoneInfo(chatId = chatId, zone = ZoneId.of("Europe/Moscow"), language = "ru"))
            coEvery { notificationQueue.enqueue(capture(taskSlot)) } returns Unit

            service.sendRecordingNotification(recording, visualizedFrames)

            // 09:45:30 UTC is 12:45 in Moscow (UTC+3).
            assertEquals(Instant.parse("2026-12-07T09:45:30Z"), taskSlot.captured.data.recordedAt)
            assertEquals("12:45", taskSlot.captured.data.recordedAtTime)
            assertNull(taskSlot.captured.data.late, "the mark is decided when the queue sends, not at enqueue")
        }
}
