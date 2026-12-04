package pt.alinha.notifications.internal.reminders

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import java.time.ZoneId

/** The lead time is configuration: a new value takes effect on the next start, with no code change. */
class ReminderPropertiesTest {
    private fun bind(vararg properties: Pair<String, String>): ReminderProperties =
        Binder(MapConfigurationPropertySource(properties.toMap()))
            .bindOrCreate("alinha.notifications.reminders", ReminderProperties::class.java)

    @Test
    fun `defaults to three days before, in Lisbon`() {
        val properties = bind()

        assertThat(properties.leadDays).isEqualTo(3)
        assertThat(properties.zone).isEqualTo(ZoneId.of("Europe/Lisbon"))
    }

    @Test
    fun `reads the lead time from configuration`() {
        val properties = bind("alinha.notifications.reminders.lead-days" to "7")

        assertThat(properties.leadDays).isEqualTo(7)
    }

    @Test
    fun `refuses a negative or too long lead time`() {
        assertThrows<BindException> { bind("alinha.notifications.reminders.lead-days" to "-1") }
        assertThrows<BindException> { bind("alinha.notifications.reminders.lead-days" to "32") }
    }
}
