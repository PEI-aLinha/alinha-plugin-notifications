package pt.alinha.notifications.internal.events

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.assessment.events.AssessmentSubmitted
import pt.alinha.assessment.events.RoadmapValidated
import pt.alinha.core.identity.DisplayNameKind
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantMembership
import pt.alinha.notifications.internal.AsyncConfig
import pt.alinha.notifications.internal.inapp.NotificationKind
import pt.alinha.organization.api.OrganizationApi
import pt.alinha.organization.api.TaskApi
import pt.alinha.organization.events.ConsultantAssigned
import pt.alinha.organization.events.TaskAssigned
import pt.alinha.pluginapi.DomainEvent
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * The notices other plugins' events send (alinha#217; notifications#3, #4), by e-mail and in the app's bell, in
 * European Portuguese and with no AI-generated text. The recipe of docs/tenancy.md rule 4:
 * `@Async @TransactionalEventListener`, then `runAs(event)`, then the transactions.
 *
 * People are looked up when the event arrives (the core's [ConsultantContacts], [TenantMembership] and
 * [UserDirectory]; events carry `sub`s only), outside the transaction, since the identity provider may take seconds.
 * Addresses are never stored here: [EmailService] keeps the delivery log, the bell keeps the `sub`.
 *
 * Idempotent: each event is recorded in `event_email` in the transaction that queues its e-mails and adds its
 * notices ([Notices]), so a redelivery sends and shows nothing again, even when two deliveries run at once. A failure
 * (identity provider down) propagates: the publication stays incomplete and nothing is queued.
 */
@Component
class EventNotifications(
    private val tenants: TenantContext,
    private val tx: TransactionTemplate,
    private val notices: Notices,
    private val consultants: ConsultantContacts,
    private val members: TenantMembership,
    private val directory: UserDirectory,
    private val organizations: OrganizationApi,
    private val tasks: TaskApi,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** The new client's consultant learns about it; its Designated Officer learns it has someone from consultancy. */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: ConsultantAssigned) = handle(
        event,
        key = "ConsultantAssigned:${event.organizationId}:${event.consultantId}:${event.occurredAt}",
        lookup = { Person(event.consultantId, consultants.consultantEmails()[event.consultantId]) to officers() },
    ) { (consultant, officers) ->
        val organization = organizationName()
        if (consultant.email == null) log.warn("Consultant {} has no e-mail: assignment not sent", event.consultantId)
        tell(
            consultant, NotificationKind.ORGANIZATION, CONSULTANT_ASSIGNED, params(organization),
            body = "Já a encontra na sua carteira de clientes.", link = notices.portfolioLink(event.tenantId),
        )
        officers.forEach {
            tell(
                it, NotificationKind.ORGANIZATION, CONSULTANT_ASSIGNED_OFFICER, params(organization),
                body = "Quem a acompanha vai rever as suas respostas e validar o plano de ação.", link = notices.clientLink(event.tenantId),
            )
        }
    }

    /** The organization's consultants learn that its answers wait for their review (FR10, FR11). */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: AssessmentSubmitted) = handle(
        event,
        key = "AssessmentSubmitted:${event.assessmentId}:${event.occurredAt}",
        lookup = { consultants.consultantEmails().map { (subject, email) -> Person(subject, email) } },
    ) { recipients ->
        if (recipients.isEmpty()) log.warn("Assessment {} submitted, but its organization has no consultant e-mail", event.assessmentId)
        val organization = organizationName()
        recipients.forEach {
            tell(
                it, NotificationKind.ASSESSMENT, ASSESSMENT_SUBMITTED, params(organization),
                body = "Reveja os resultados, registe os riscos e valide o plano de ação.", link = notices.portfolioLink(event.tenantId),
            )
        }
    }

    /**
     * The Designated Officer learns that the consultant validated the action plan, so the client now sees it. Only
     * the e-mail names the validator: notices are kept with no end date, so the bell stores no one's name.
     */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: RoadmapValidated) = handle(
        event,
        key = "RoadmapValidated:${event.roadmapId}:${event.occurredAt}",
        lookup = { officers() to validatorName(event.validatedBy) },
    ) { (officers, validator) ->
        val organization = organizationName()
        officers.forEach {
            tell(
                it, NotificationKind.ROADMAP, ROADMAP_VALIDATED, params(organization) + ("validator" to validator),
                body = ROADMAP_VALIDATED_BODY,
                link = notices.clientLink(event.tenantId, "risks"),
            )
        }
    }

    /** The assignee, and nobody else, learns about the work given to them or its new due date (FR06, FR18). */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: TaskAssigned) = handle(
        event,
        key = "TaskAssigned:${event.taskId}:${event.occurredAt}",
        lookup = { members.members().firstOrNull { it.subject == event.assigneeId }?.let { Person(it.subject, it.email) } },
    ) { assignee ->
        if (assignee == null) {
            log.warn("Task {} assigned to someone who is not a member: nobody told", event.taskId)
            return@handle
        }
        val task = tasks.tasks(event.type).firstOrNull { it.id == event.taskId }
        val title = fit(task?.title ?: task?.typeLabel ?: UNNAMED_TASK)
        val deadline = deadline(event.dueDate)
        tell(
            assignee, NotificationKind.TASK, TASK_ASSIGNED,
            mapOf("task" to title, "deadline" to deadline, "kind" to (task?.typeLabel ?: "Tarefa")),
            body = listOfNotNull(task?.typeLabel, deadline).joinToString(". ", postfix = "."),
            link = notices.clientLink(event.tenantId, task?.link ?: "tasks"),
        )
    }

    /**
     * Takes [event] once: [lookup] runs outside any transaction (it may call the identity provider), then [deliver]
     * runs in the transaction that records the event, so its e-mails and notices exist only if it is recorded.
     */
    private fun <T> handle(event: DomainEvent, key: String, lookup: () -> T, deliver: Delivery.(T) -> Unit) =
        tenants.runAs(event) {
            if (notices.alreadyHandled(key)) return@runAs
            val people = lookup()
            tx.executeWithoutResult { if (notices.claim(key)) Delivery(key).deliver(people) }
        }

    /** What one event sends, inside the transaction that records it under [key]. */
    private inner class Delivery(private val key: String) {
        fun tell(
            person: Person, kind: NotificationKind, template: String, params: Map<String, String>, body: String, link: String,
        ) = notices.tell(key, person, kind, template, params, body, link)
    }

    private fun officers(): List<Person> =
        members.members().filter { it.role == RESPONSIBLE }.map { Person(it.subject, it.email) }

    /** The validator's name, or a plain fallback: a removed account or the system is never named here. */
    private fun validatorName(subject: String): String =
        directory.names(listOf(subject))[subject]?.takeIf { it.kind == DisplayNameKind.PERSON }?.name?.let(::fit)
            ?: CONSULTANCY_TEAM

    /** Fit for a subject line, which takes no line break and has a length limit: a bad name must not lose the e-mail. */
    private fun organizationName(): String = organizations.currentProfile()?.name?.let(::fit) ?: UNNAMED_ORGANIZATION

    private fun fit(text: String) = Notices.fit(text)

    private fun deadline(due: LocalDate?) = due?.let { "Prazo: ${it.format(DAY)}" } ?: "Sem prazo definido"

    private fun params(organization: String) = mapOf("organization" to organization)

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
        const val RESPONSIBLE = "responsible"
        const val CONSULTANT_ASSIGNED = "consultant-assigned"
        const val CONSULTANT_ASSIGNED_OFFICER = "consultant-assigned-officer"
        const val ASSESSMENT_SUBMITTED = "assessment-submitted"
        const val ROADMAP_VALIDATED = "roadmap-validated"
        const val TASK_ASSIGNED = "task-assigned"
        /** Only before the organization registers its profile, which comes before both events. */
        const val UNNAMED_ORGANIZATION = "Organização sem nome"
        const val UNNAMED_TASK = "Nova tarefa"
        const val CONSULTANCY_TEAM = "A equipa de consultoria"
        const val ROADMAP_VALIDATED_BODY = "O plano de ação foi validado. Já pode ver os riscos da empresa."
    }
}
