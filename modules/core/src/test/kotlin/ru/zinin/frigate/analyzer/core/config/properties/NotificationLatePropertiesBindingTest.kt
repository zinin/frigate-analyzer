package ru.zinin.frigate.analyzer.core.config.properties

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import ru.zinin.frigate.analyzer.service.config.NotificationLateProperties
import java.time.Duration

/**
 * Binds `application.notifications.late` out of the production yaml via [ProductionYamlBinder]: the
 * default and the `0` that turns the mark off both go through the yaml placeholder and Spring's
 * Duration conversion, which a constructor call would skip.
 */
class NotificationLatePropertiesBindingTest {
    @Test
    fun `with nothing set the late threshold is ten minutes`() {
        val props = bind()

        assertThat(props.threshold).isEqualTo(Duration.ofMinutes(10))
        assertThat(props.enabled).isTrue()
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

    private fun bind(env: Map<String, Any> = emptyMap()): NotificationLateProperties =
        ProductionYamlBinder.bind(PREFIX, NotificationLateProperties::class.java, env)

    private companion object {
        const val PREFIX = "application.notifications.late"
    }
}
