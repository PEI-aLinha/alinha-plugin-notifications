package pt.alinha.notifications.internal.events

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.assessment.events.AssessmentReturned
import pt.alinha.assessment.events.AssessmentSubmitted
import pt.alinha.assessment.events.ComplianceStateChanged
import pt.alinha.assessment.events.RoadmapValidated
import pt.alinha.core.aigateway.ConversationConsultantReplied
import pt.alinha.core.aigateway.ConversationHandedOff
import pt.alinha.core.aigateway.ConversationReviewed
import pt.alinha.core.aigateway.ConversationSubmittedForReview
import pt.alinha.core.identity.DisplayNameKind
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantMembership
import pt.alinha.notifications.internal.AsyncConfig
import pt.alinha.notifications.internal.inapp.InAppNotifications
import pt.alinha.notifications.internal.inapp.NotificationKind
import pt.alinha.organization.api.OrganizationApi
import pt.alinha.organization.api.TaskApi
import pt.alinha.organization.events.ConsultantAssigned
import pt.alinha.organization.events.TaskAssigned
import pt.alinha.organization.events.TaskReminderRequested
import pt.alinha.pluginapi.DomainEvent
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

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
    private val inApp: InAppNotifications,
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
     * The Designated Officer learns that the consultant gave the assessment back with a comment, in the bell only (no
     * new e-mail): the reason is read in the assessment, never copied here, and no consultant is named.
     */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: AssessmentReturned) = handle(
        event,
        key = "AssessmentReturned:${event.assessmentId}:${event.occurredAt}",
        lookup = { officers() },
    ) { officers ->
        officers.forEach {
            show(
                it, NotificationKind.ASSESSMENT, ASSESSMENT_RETURNED, ASSESSMENT_RETURNED_BODY,
                notices.clientLink(event.tenantId, "assessment"),
            )
        }
    }

    /**
     * The assignee learns that the task is being asked about, in the bell only. The reminder e-mail is another listener's
     * (notifications#23): this one uses its own key, so that one is never told "already handled".
     */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: TaskReminderRequested) = handle(
        event,
        key = "TaskReminderBell:${event.taskId}:${event.occurredAt}",
        lookup = { members.members().firstOrNull { it.subject == event.assigneeId }?.let { Person(it.subject, it.email) } },
    ) { assignee ->
        if (assignee == null) {
            log.warn("Task {} reminded to someone who is not a member: nobody told", event.taskId)
            return@handle
        }
        val task = tasks.tasks(event.type).firstOrNull { it.id == event.taskId }
        show(
            assignee, NotificationKind.TASK, "Lembrete: ${fit(task?.title ?: task?.typeLabel ?: UNNAMED_TASK)}",
            "${deadline(event.dueDate)}.", notices.clientLink(event.tenantId, task?.link ?: "tasks"),
        )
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

    /**
     * The Designated Officer learns that new evidence failed some controls: one notice in the bell per evaluation, not
     * one per control, and no e-mail. A recovery alone tells nobody.
     */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: ComplianceStateChanged) {
        val failing = event.newlyFailing.size
        if (failing == 0) return
        val title = if (failing == 1) {
            "1 medida de segurança deixou de estar cumprida"
        } else {
            "$failing medidas de segurança deixaram de estar cumpridas"
        }
        handle(
            event,
            key = "ComplianceStateChanged:${event.assessmentId}:${event.occurredAt}",
            lookup = { officers() },
        ) { officers ->
            officers.forEach {
                show(
                    it, NotificationKind.ASSESSMENT, title, COMPLIANCE_CHANGED_BODY,
                    notices.clientLink(event.tenantId, "assessment/results"),
                )
            }
        }
    }

    /** The assignee, and nobody else, learns about the work given to them or its new due date (FR06, FR18). */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: TaskAssigned) {
        // The tasks that fix failed controls are told once for all of them, by the ComplianceStateChanged notice.
        if (event.type != CONTROL_FIX_TASK) assigned(event)
    }

    private fun assigned(event: TaskAssigned) = handle(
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
     * The organization's consultants learn that an assistant reply waits for their review before the client sees it
     * (alinha#350, ADR 0016). The event carries ids only, and no conversation text is ever fetched here.
     */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: ConversationSubmittedForReview) = handle(
        event,
        key = "ConversationSubmittedForReview:${event.conversationId}:${event.occurredAt}",
        // Never the owner: a consultant does not review their own conversation (ADR 0016).
        lookup = {
            consultants.consultantEmails().filterKeys { it != event.ownerSub }.map { (subject, email) -> Person(subject, email) }
        },
    ) { recipients ->
        if (recipients.isEmpty()) log.warn("Conversation {} awaits review, but its organization has no consultant", event.conversationId)
        val organization = organizationName()
        recipients.forEach {
            tell(
                it, NotificationKind.ASSISTANT, CONVERSATION_SUBMITTED, params(organization),
                body = CONVERSATION_SUBMITTED_BODY,
                link = notices.portfolioLink(event.tenantId) + chat(event.conversationId),
            )
        }
    }

    /** The conversation's owner, and nobody else, learns that a consultant reviewed the assistant's replies. */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: ConversationReviewed) = handle(
        event,
        key = "ConversationReviewed:${event.conversationId}:${event.occurredAt}",
        lookup = { members.members().firstOrNull { it.subject == event.ownerSub }?.let { Person(it.subject, it.email) } },
    ) { owner ->
        if (owner == null) {
            log.warn("Conversation {} reviewed, but its owner is no longer a member: nobody told", event.conversationId)
            return@handle
        }
        tell(
            owner, NotificationKind.ASSISTANT, CONVERSATION_REVIEWED, params(organizationName()),
            body = CONVERSATION_REVIEWED_BODY,
            link = notices.clientLink(event.tenantId) + chat(event.conversationId),
        )
    }

    /**
     * The organization's consultants learn that a client asked for help in the assistant (alinha#379, ADR 0018). Never
     * the owner (a consultant who asks does not tell themselves). The event's reason and the conversation are not
     * read: the notice carries ids in its link only. A consultant's later reply or hand-back needs no notice here:
     * [ConversationHandedBack] is deliberately not consumed, since the owner already sees it in the chat.
     */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: ConversationHandedOff) = handle(
        event,
        key = "ConversationHandedOff:${event.conversationId}:${event.occurredAt}",
        lookup = {
            consultants.consultantEmails().filterKeys { it != event.ownerSub }.map { (subject, email) -> Person(subject, email) }
        },
    ) { recipients ->
        if (recipients.isEmpty()) log.warn("Conversation {} asked for help, but its organization has no consultant", event.conversationId)
        val organization = organizationName()
        recipients.forEach {
            tell(
                it, NotificationKind.ASSISTANT, CONVERSATION_HANDED_OFF, params(organization),
                body = CONVERSATION_HANDED_OFF_BODY,
                link = notices.portfolioLink(event.tenantId) + chat(event.conversationId),
            )
        }
    }

    /**
     * The conversation's owner, and nobody else, learns that the team wrote in the chat. No message text is read.
     * The core publishes one event per message, so while the owner has not read the notice of an earlier one (for
     * at most [REPLY_QUIET_PERIOD]) the next ones send nothing. Best-effort: two replies handled at the same
     * moment may both send, which is accepted (a lock is not worth it for one extra e-mail).
     */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: ConversationConsultantReplied) = handle(
        event,
        key = "${replyKeyPrefix(event.conversationId)}${event.occurredAt}",
        lookup = { members.members().firstOrNull { it.subject == event.ownerSub }?.let { Person(it.subject, it.email) } },
    ) { owner ->
        if (owner == null) {
            log.warn("Conversation {} answered by a consultant, but its owner is no longer a member: nobody told", event.conversationId)
            return@handle
        }
        val quietSince = Instant.now() - REPLY_QUIET_PERIOD
        if (inApp.hasUnread(owner.subject, replyKeyPrefix(event.conversationId), quietSince)) return@handle
        tell(
            owner, NotificationKind.ASSISTANT, CONVERSATION_REPLIED, params(organizationName()),
            body = CONVERSATION_REPLIED_BODY,
            link = notices.clientLink(event.tenantId) + chat(event.conversationId),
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

        fun show(person: Person, kind: NotificationKind, title: String, body: String, link: String) =
            notices.show(key, person, kind, title, body, link)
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

    private fun replyKeyPrefix(conversation: UUID) = "ConversationConsultantReplied:$conversation:"

    /** Opens the shell's assistant on that conversation, on any page of the area. */
    private fun chat(conversation: UUID) = "?chat=$conversation"

    private fun params(organization: String) = mapOf("organization" to organization)

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
        const val RESPONSIBLE = "responsible"
        const val CONSULTANT_ASSIGNED = "consultant-assigned"
        const val CONSULTANT_ASSIGNED_OFFICER = "consultant-assigned-officer"
        const val ASSESSMENT_SUBMITTED = "assessment-submitted"
        const val ROADMAP_VALIDATED = "roadmap-validated"
        const val TASK_ASSIGNED = "task-assigned"
        const val CONVERSATION_SUBMITTED = "conversation-submitted"
        const val CONVERSATION_REVIEWED = "conversation-reviewed"
        const val CONVERSATION_HANDED_OFF = "conversation-handed-off"
        const val CONVERSATION_REPLIED = "conversation-replied"
        const val CONVERSATION_HANDED_OFF_BODY = "Abra a conversa para responder ao cliente."
        const val CONVERSATION_REPLIED_BODY = "Abra a conversa para ler a mensagem."
        const val CONVERSATION_SUBMITTED_BODY = "Um pedido ao assistente de IA aguarda a sua revisão antes de chegar ao cliente."
        const val CONVERSATION_REVIEWED_BODY = "A resposta do assistente foi revista. Já a pode ver."
        /** Only before the organization registers its profile, which comes before both events. */
        const val UNNAMED_ORGANIZATION = "Organização sem nome"
        /** How long an unread reply notice stands in for the following replies of the same conversation. */
        val REPLY_QUIET_PERIOD: Duration = Duration.ofHours(1)
        const val UNNAMED_TASK = "Nova tarefa"
        /** The assessment plugin's task type for a control evidence now fails (its README, "Live state"). */
        const val CONTROL_FIX_TASK = "assessment-control-fix"
        const val COMPLIANCE_CHANGED_BODY =
            "Uma verificação automática encontrou um problema. Veja o estado atual nos resultados."
        const val ASSESSMENT_RETURNED = "A consultoria devolveu a avaliação para ser revista"
        const val ASSESSMENT_RETURNED_BODY = "Leia o comentário, ajuste as respostas e volte a submeter."
        const val CONSULTANCY_TEAM = "A equipa de consultoria"
        const val ROADMAP_VALIDATED_BODY = "O plano de ação foi validado. Já pode ver os riscos da empresa."
    }
}
