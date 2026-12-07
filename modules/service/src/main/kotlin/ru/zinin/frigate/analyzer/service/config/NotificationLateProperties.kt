package ru.zinin.frigate.analyzer.service.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated
import java.time.Duration

/**
 * When a recording notification counts as late.
 *
 * Late means that at the moment the Telegram queue picks a recipient's task up, more than [threshold]
 * has passed since the recording's own timestamp. The cause does not matter — a backlog after a
 * restart, a slow detector or judge, recordings copied into the Frigate tree afterwards, tasks that
 * waited in the queue — the recipient gets the late heading either way, so an old event is not
 * mistaken for something happening now. The age is measured once, at pick-up: send retries do not
 * re-measure it, so the one message already in flight when Telegram stops answering arrives, after the
 * outage, with the heading it was given at pick-up.
 *
 * Defaults to ten minutes: a live notification normally leaves one to three minutes after its
 * recording (a ten-second segment, Frigate's cache, detection, the judge). [Duration.ZERO] turns the
 * mark off.
 */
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

    /** `false` for [Duration.ZERO]: no notification is ever marked late. */
    val enabled: Boolean
        get() = !threshold.isZero
}
