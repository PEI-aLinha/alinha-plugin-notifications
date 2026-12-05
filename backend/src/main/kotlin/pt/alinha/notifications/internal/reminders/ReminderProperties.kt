package pt.alinha.notifications.internal.reminders

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.ZoneId

/**
 * Deadline reminders (notifications#5), from `alinha.notifications.reminders.*`: a change takes effect on the next
 * start, with no code change. When the scheduler runs is `alinha.notifications.reminders.cron` (read by `@Scheduled`
 * directly; `-` turns the reminders off).
 */
@ConfigurationProperties("alinha.notifications.reminders")
data class ReminderProperties(
    /**
     * How many days before a deadline its reminder goes, the deadline's own day included: with 3, a task due on the
     * 18th is reminded from the 15th. 0 reminds on the day only.
     */
    val leadDays: Long = DEFAULT_LEAD_DAYS,
    /** Where "today" is, for the deadlines' dates; the scheduler's cron runs in the same zone. */
    val zone: ZoneId = ZoneId.of("Europe/Lisbon"),
) {
    init {
        require(leadDays in 0..MAX_LEAD_DAYS) { "alinha.notifications.reminders.lead-days must be between 0 and $MAX_LEAD_DAYS" }
    }

    companion object {
        const val DEFAULT_LEAD_DAYS = 3L
        /** A month: further ahead, a "deadline approaching" e-mail is noise. */
        const val MAX_LEAD_DAYS = 31L
    }
}
