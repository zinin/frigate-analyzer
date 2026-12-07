package ru.zinin.frigate.analyzer.telegram.service.model

import java.time.Instant

/**
 * Метаданные обработанной записи для уведомления. Даты приходят уже отформатированными
 * в зоне и локали получателя — форматирование остаётся в `TelegramNotificationServiceImpl`,
 * который единственный знает про `UserZone`.
 */
data class RecordingNotificationData(
    val camId: String,
    val fileName: String,
    val detectionsCount: Int,
    val analyzedFramesCount: Int,
    val analyzeTimeSeconds: Int,
    val recordTimestamp: String,
    /** "N/A", когда запись ещё не обработана — как и в прежнем текстовом формате, без локализации. */
    val processTimestamp: String,
    /** Начало записи; по нему отправитель меряет опоздание. `null` — не мерить. */
    val recordedAt: Instant? = null,
    /** Время начала записи «ЧЧ:мм» в поясе получателя — для заголовка запоздавшего уведомления. */
    val recordedAtTime: String? = null,
    /**
     * Пометка о запоздании. Ставит отправитель в момент, когда очередь берёт сообщение в отправку;
     * рендерер по ней заменяет заголовок. `null` — уведомление обычное.
     */
    val late: LateMark? = null,
)

/**
 * Значения заголовка запоздавшего уведомления, уже отформатированные для получателя: [time] — время
 * записи «ЧЧ:мм» в его поясе, [age] — сколько прошло с записи («2 ч 5 мин»).
 */
data class LateMark(
    val time: String,
    val age: String,
)
