package ru.zinin.frigate.analyzer.telegram.service.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import ru.zinin.frigate.analyzer.ai.description.api.DescriptionResult
import ru.zinin.frigate.analyzer.ai.description.ratelimit.DescriptionRateLimiter
import ru.zinin.frigate.analyzer.common.helper.UUIDGeneratorHelper
import ru.zinin.frigate.analyzer.model.dto.RecordingDto
import ru.zinin.frigate.analyzer.model.dto.VisualizedFrameData
import ru.zinin.frigate.analyzer.service.AppSettingKeys
import ru.zinin.frigate.analyzer.service.AppSettingsService
import ru.zinin.frigate.analyzer.telegram.config.TelegramProperties
import ru.zinin.frigate.analyzer.telegram.model.UserStatus
import ru.zinin.frigate.analyzer.telegram.queue.RecordingNotificationTask
import ru.zinin.frigate.analyzer.telegram.queue.SharedFrameIds
import ru.zinin.frigate.analyzer.telegram.queue.SimpleTextNotificationTask
import ru.zinin.frigate.analyzer.telegram.queue.TelegramNotificationQueue
import ru.zinin.frigate.analyzer.telegram.service.TelegramNotificationService
import ru.zinin.frigate.analyzer.telegram.service.TelegramUserService
import ru.zinin.frigate.analyzer.telegram.service.model.RecordingNotificationData
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private val logger = KotlinLogging.logger {}

@Service
@ConditionalOnProperty(prefix = "application.telegram", name = ["enabled"], havingValue = "true")
class TelegramNotificationServiceImpl(
    private val userService: TelegramUserService,
    private val notificationQueue: TelegramNotificationQueue,
    private val uuidGeneratorHelper: UUIDGeneratorHelper,
    private val signalLossFormatter: SignalLossMessageFormatter,
    private val rateLimiterProvider: ObjectProvider<DescriptionRateLimiter>,
    private val appSettings: AppSettingsService,
    private val telegramProperties: TelegramProperties,
) : TelegramNotificationService {
    override suspend fun hasRecordingRecipients(): Boolean =
        userService.getAuthorizedUsersWithZones().any { it.notificationsRecordingEnabled }

    override suspend fun sendRecordingNotification(
        recording: RecordingDto,
        visualizedFrames: List<VisualizedFrameData>,
        descriptionSupplier: (() -> Deferred<Result<DescriptionResult>>)?,
    ) {
        if (recording.detectionsCount == 0) {
            logger.debug { "No detections found, skipping notification for ${recording.filePath}" }
            return
        }

        val usersWithZones = userService.getAuthorizedUsersWithZones()
        if (usersWithZones.isEmpty()) {
            logger.debug { "No active subscribers found, skipping notification" }
            return
        }

        val recipients = usersWithZones.filter { it.notificationsRecordingEnabled }
        if (recipients.isEmpty()) {
            logger.debug { "No subscribers with recording-notifications enabled" }
            return
        }

        // Lazy start of describe-job: invoked ONCE, shared across all recipients of the same recording.
        // Rate limiter (when AI description is enabled) gates the invocation: if the sliding-window
        // limit is exceeded, the recording goes out as a plain notification — no placeholder, no
        // second message, no edit job, no Claude call. ObjectProvider is used because the limiter
        // bean only exists when application.ai.description.enabled=true.
        //
        // When visualizedFrames is empty, TelegramNotificationSender takes the no-photo branch
        // and would cancel descriptionHandle anyway. Short-circuiting here avoids a wasted slot
        // in the rate limiter (defensive against future drift between visualizeFrames and
        // selectTopFrames filters in the facade).
        val descriptionHandle =
            when {
                descriptionSupplier == null || visualizedFrames.isEmpty() -> {
                    null
                }

                else -> {
                    val limiter = rateLimiterProvider.getIfAvailable()
                    when {
                        limiter == null -> {
                            descriptionSupplier.invoke()
                        }

                        limiter.tryAcquire() -> {
                            descriptionSupplier.invoke()
                        }

                        else -> {
                            logger.warn {
                                "AI description rate limit reached, skipping description for recording " +
                                    "${recording.id} (cam=${recording.camId})"
                            }
                            null
                        }
                    }
                }
            }

        // Один держатель на запись: первый получатель грузит кадры байтами, остальные ссылаются
        // на его file_id.
        val frameIds = SharedFrameIds()
        recipients.forEach { userZone ->
            val lang = userZone.language ?: "en"
            val task =
                RecordingNotificationTask(
                    id = uuidGeneratorHelper.generateV1(),
                    chatId = userZone.chatId,
                    data = buildNotificationData(recording, userZone.zone, lang),
                    visualizedFrames = visualizedFrames,
                    recordingId = recording.id,
                    frameIds = frameIds,
                    language = userZone.language,
                    descriptionHandle = descriptionHandle,
                )
            notificationQueue.enqueue(task)
        }

        logger.debug { "Enqueued notification for ${recipients.size} subscribers" }
    }

    /**
     * Метаданные записи для рендерера. Даты форматируются здесь — только этот класс знает
     * про зону и язык получателя.
     */
    private fun buildNotificationData(
        recording: RecordingDto,
        zone: ZoneId,
        language: String,
    ): RecordingNotificationData {
        val formatter =
            DateTimeFormatter
                .ofLocalizedDateTime(FormatStyle.LONG)
                .withLocale(Locale.forLanguageTag(language))

        return RecordingNotificationData(
            camId = recording.camId,
            fileName = recording.filePath.substringAfterLast("/"),
            detectionsCount = recording.detectionsCount,
            analyzedFramesCount = recording.analyzedFramesCount,
            analyzeTimeSeconds = recording.analyzeTime,
            recordTimestamp = recording.recordTimestamp.atZone(zone).format(formatter),
            processTimestamp = recording.processTimestamp?.atZone(zone)?.format(formatter) ?: "N/A",
            // Опоздание меряет отправитель, когда очередь возьмёт задачу; здесь — только то, что
            // ему для этого нужно и что знает лишь этот класс: пояс получателя.
            recordedAt = recording.recordTimestamp,
            recordedAtTime = recording.recordTimestamp.atZone(zone).format(RECORDED_AT_TIME),
        )
    }

    override suspend fun sendCameraSignalLost(
        camId: String,
        lastSeenAt: Instant,
        now: Instant,
    ) {
        if (!signalNotificationsGloballyEnabled(camId, eventType = "loss")) {
            logger.debug { "Signal-loss notifications globally disabled — skipping cam=$camId" }
            return
        }
        val usersWithZones = userService.getAuthorizedUsersWithZones()
        if (usersWithZones.isEmpty()) {
            logger.debug { "No active subscribers for signal-loss alert (cam=$camId)" }
            return
        }
        val recipients = usersWithZones.filter { it.notificationsSignalEnabled }
        if (recipients.isEmpty()) {
            logger.debug { "No subscribers with signal-loss notifications enabled (cam=$camId)" }
            return
        }
        recipients.forEach { userZone ->
            val lang = userZone.language ?: "en"
            val text =
                signalLossFormatter.buildLossMessage(
                    camId = camId,
                    lastSeenAt = lastSeenAt,
                    now = now,
                    zone = userZone.zone,
                    language = lang,
                )
            notificationQueue.enqueue(
                SimpleTextNotificationTask(
                    id = uuidGeneratorHelper.generateV1(),
                    chatId = userZone.chatId,
                    text = text,
                ),
            )
        }
        logger.info { "Enqueued signal-loss alert for camera $camId to ${recipients.size} recipients" }
    }

    override suspend fun sendCameraSignalRecovered(
        camId: String,
        downtime: Duration,
    ) {
        if (!signalNotificationsGloballyEnabled(camId, eventType = "recovery")) {
            logger.debug { "Signal-recovery notifications globally disabled — skipping cam=$camId" }
            return
        }
        val usersWithZones = userService.getAuthorizedUsersWithZones()
        if (usersWithZones.isEmpty()) {
            logger.debug { "No active subscribers for signal-recovery alert (cam=$camId)" }
            return
        }
        val recipients = usersWithZones.filter { it.notificationsSignalEnabled }
        if (recipients.isEmpty()) {
            logger.debug { "No subscribers with signal-recovery notifications enabled (cam=$camId)" }
            return
        }
        recipients.forEach { userZone ->
            val lang = userZone.language ?: "en"
            val text =
                signalLossFormatter.buildRecoveryMessage(
                    camId = camId,
                    downtime = downtime,
                    language = lang,
                )
            notificationQueue.enqueue(
                SimpleTextNotificationTask(
                    id = uuidGeneratorHelper.generateV1(),
                    chatId = userZone.chatId,
                    text = text,
                ),
            )
        }
        logger.info { "Enqueued signal-recovery alert for camera $camId to ${recipients.size} recipients" }
    }

    override suspend fun sendOwnerMessage(textBuilder: (language: String) -> String) {
        // Case-insensitive lookup so an owner whose DB-stored username differs in case from
        // TELEGRAM_OWNER (or vice versa) still receives owner-targeted notifications. Done once
        // here so the caller doesn't need a parallel TelegramUserService lookup for the owner's
        // language.
        val owner =
            userService
                .findByUsernameIgnoreCase(telegramProperties.owner)
                ?.takeIf { it.status == UserStatus.ACTIVE }
        if (owner == null) {
            logger.warn {
                "Cannot send owner message: owner '${telegramProperties.owner}' has not activated the bot yet"
            }
            return
        }
        val chatId = owner.chatId
        if (chatId == null) {
            logger.warn {
                "Cannot send owner message: owner '${telegramProperties.owner}' has no chatId (bot not started yet?)"
            }
            return
        }
        val text = textBuilder(owner.languageCode ?: DEFAULT_OWNER_LANGUAGE)
        notificationQueue.enqueue(
            SimpleTextNotificationTask(
                id = uuidGeneratorHelper.generateV1(),
                chatId = chatId,
                text = text,
            ),
        )
        logger.info { "Enqueued owner message to chat $chatId" }
    }

    private suspend fun signalNotificationsGloballyEnabled(
        camId: String,
        eventType: String,
    ): Boolean =
        try {
            appSettings.getBoolean(AppSettingKeys.NOTIFICATIONS_SIGNAL_GLOBAL_ENABLED, default = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) {
                "Failed to read global signal-notification setting for $eventType cam=$camId; failing open"
            }
            true
        }

    private companion object {
        const val DEFAULT_OWNER_LANGUAGE: String = "en"

        /** Время записи в заголовке запоздавшего уведомления; дата видна в таблице под ним. */
        val RECORDED_AT_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}
