package pt.alinha.notifications.internal.reminders

import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.identity.DisplayNameKind
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantJobs
import pt.alinha.core.tenant.TenantMember
import pt.alinha.core.tenant.TenantMembership
import pt.alinha.notifications.internal.events.Notices
import pt.alinha.notifications.internal.events.Person
import pt.alinha.notifications.internal.inapp.NotificationKind
import pt.alinha.organization.api.TaskApi
import pt.alinha.organization.api.TaskStatus
import pt.alinha.organization.api.TaskView
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Reminds the assignee of a task whose deadline approaches (notifications#5, FR28, US26), by e-mail and in the bell,
 * once per deadline: the time actor. Each organization runs as itself ([TenantJobs], `runAs`), so one tenant's
 * deadlines never reach another tenant's people.
 *
 * A deadline is due when it falls between today and [ReminderProperties.leadDays] ahead, both included. Each reminder
 * is keyed on the task, its deadline and its assignee in `event_email` ([Notices]), so running again (every hour by
 * default, or on two instances) sends nothing twice, while a new deadline or a new assignee gets a reminder of its own.
 * Before sending, the task is checked again through organization's TaskApi: a task done, removed or changed since the
 * last event is not reminded.
 *
 * Every reminder gives the client the emergency phone of their consultant (FR34), from the core's [ConsultantContacts].
 */
@Component
@EnableConfigurationProperties(ReminderProperties::class)
class DeadlineReminders(
    private val jobs: TenantJobs,
    private val tenants: TenantContext,
    private val tx: TransactionTemplate,
    private val notices: Notices,
    private val deadlines: TaskDeadlineRepository,
    private val tasks: TaskApi,
    private val members: TenantMembership,
    private val consultants: ConsultantContacts,
    private val directory: UserDirectory,
    private val properties: ReminderProperties,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Every hour of the working day by default: a run that fails (identity provider down) is retried an hour later.
     * The schedule's zone is the same setting as [ReminderProperties.zone], so "the working day" and "today" agree.
     */
    @Scheduled(
        cron = "\${alinha.notifications.reminders.cron:0 0 8-20 * * *}",
        zone = "\${alinha.notifications.reminders.zone:Europe/Lisbon}",
    )
    fun run() {
        val failed = jobs.forEachTenant { remindDue() }
        if (failed.isNotEmpty()) log.warn("Deadline reminders failed for {} organizations; retried on the next run", failed.size)
    }

    /** Sends the current tenant's due reminders (inside `runAs`, outside a transaction); returns how many were sent. */
    fun remindDue(): Int {
        val today = LocalDate.now(clock.withZone(properties.zone))
        val pending = tx.execute {
            deadlines.deletePast(today, clock.instant().minus(KEEP_SETTLED))
            deadlines.findByOpenTrueAndDueDateBetweenOrderByDueDateAscTaskIdAsc(today, today.plusDays(properties.leadDays))
        }.orEmpty().filterNot { notices.alreadyHandled(key(it)) }
        if (pending.isEmpty()) return 0
        // Looked up once per organization, outside any transaction: the identity provider may take seconds.
        val people = members.members().associateBy(TenantMember::subject)
        val emergency = emergencyContact()
        val current = CurrentTasks()
        return pending.count { deadline -> remind(deadline, current.of(deadline), people[deadline.assignee], today, emergency) }
    }

    private fun remind(deadline: TaskDeadline, task: TaskView?, member: TenantMember?, today: LocalDate, emergency: String): Boolean {
        val due = deadline.dueDate ?: return false
        if (task == null || task.status != TaskStatus.OPEN || task.assigneeId != deadline.assignee || task.dueDate != due) {
            log.debug("Task {} changed since its last event: no reminder", deadline.taskId)
            return false
        }
        if (member == null) {
            log.warn("Task {} is due, but its assignee is not a member: no reminder", deadline.taskId)
            return false
        }
        val key = key(deadline)
        val title = Notices.fit(task.title)
        val days = ChronoUnit.DAYS.between(today, due)
        val params = mapOf(
            "task" to title, "kind" to task.typeLabel, "deadline" to due.format(DAY), "when" to whenText(days),
            "emergency" to emergency,
        )
        return tx.execute {
            notices.claim(key).also { claimed ->
                if (claimed) {
                    notices.tell(
                        key, Person(member.subject, member.email), NotificationKind.TASK, TEMPLATE, params,
                        body = "Prazo: ${due.format(DAY)} (${whenText(days)}).",
                        link = notices.clientLink(tenants.current(), task.link ?: "tasks"),
                    )
                }
            }
        } == true
    }

    /** The organization's tasks by type, read once per type in a run: the truth the read model is checked against. */
    private inner class CurrentTasks {
        private val byType = mutableMapOf<String, List<TaskView>>()

        fun of(deadline: TaskDeadline): TaskView? =
            byType.getOrPut(deadline.taskType) { tx.execute { tasks.tasks(deadline.taskType) }.orEmpty() }
                .firstOrNull { it.id == deadline.taskId }
    }

    /**
     * Who to call in an emergency (FR34): each consultant of the organization with an emergency phone, by name. A name
     * the directory cannot give is left out, never shown as an id; with no phone at all, a plain pointer to the team.
     */
    private fun emergencyContact(): String {
        val reachable = consultants.consultants().mapNotNull { c -> c.emergencyPhone?.let { c.subject to it } }
        if (reachable.isEmpty()) return NO_EMERGENCY_PHONE
        val names = directory.names(reachable.map { it.first })
        val contacts = reachable.map { (subject, phone) ->
            names[subject]?.takeIf { it.kind == DisplayNameKind.PERSON }?.let { "${Notices.fit(it.name)}, $phone" } ?: phone
        }
        return "Em caso de emergência, contacte quem acompanha a sua organização: ${contacts.joinToString("; ")}."
    }

    private fun whenText(days: Long) = when (days) {
        0L -> "hoje"
        1L -> "amanhã"
        else -> "daqui a $days dias"
    }

    /** Ids and the date only, never an address; a Keycloak `sub` keeps it far below `event_key`'s 200 characters. */
    private fun key(deadline: TaskDeadline) = "DeadlineReminder:${deadline.taskId}:${deadline.dueDate}:${deadline.assignee}"

    private companion object {
        const val TEMPLATE = "deadline-reminder"
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
        const val NO_EMERGENCY_PHONE = "Em caso de emergência, contacte a equipa de consultoria que acompanha a sua organização."

        /** How long a done task, or one without a deadline, is kept: far longer than any late redelivery of its events. */
        val KEEP_SETTLED: Duration = Duration.ofDays(7)
    }
}
