package pt.alinha.notifications.internal.events

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.assessment.events.AssessmentSubmitted
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantMembership
import pt.alinha.notifications.api.EmailService
import pt.alinha.notifications.internal.AsyncConfig
import pt.alinha.organization.api.OrganizationApi
import pt.alinha.organization.events.ConsultantAssigned
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID

/**
 * The e-mails other plugins' events send (alinha#217; notifications#3, #4), in European Portuguese. The recipe of
 * docs/tenancy.md rule 4: `@Async @TransactionalEventListener`, then `runAs(event)`, then the transactions.
 *
 * Addresses are read when the event arrives (the core's [ConsultantContacts] and [TenantMembership]; events carry
 * `sub`s only) and are never stored here: [EmailService] keeps the delivery log. The identity provider is called
 * outside the transaction, since it may take seconds.
 *
 * Idempotent: each event is recorded in `event_email` in the transaction that queues its e-mails, so a redelivery
 * sends nothing, even when two deliveries run at once. A failure (identity provider down) propagates: the
 * publication stays incomplete and nothing is queued.
 */
@Component
class EventEmails(
    private val tenants: TenantContext,
    private val tx: TransactionTemplate,
    private val emails: EmailService,
    private val handled: EventEmailRepository,
    private val consultants: ConsultantContacts,
    private val members: TenantMembership,
    private val organizations: OrganizationApi,
    @Value("\${ALINHA_PUBLIC_URL:http://localhost:5173}") publicUrl: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val base = publicUrl.trimEnd('/')

    /** The new client's consultant learns about it; its Designated Officer learns it has a consultant. */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: ConsultantAssigned) = tenants.runAs(event) {
        val key = "ConsultantAssigned:${event.organizationId}:${event.consultantId}:${event.occurredAt}"
        if (alreadyHandled(key)) return@runAs
        val consultant = consultants.consultantEmails()[event.consultantId]
        val officers = members.members().filter { it.role == RESPONSIBLE }.mapNotNull { it.email }
        tx.executeWithoutResult {
            if (!claim(key)) return@executeWithoutResult
            val organization = organizationName()
            if (consultant == null) log.info("Consultant {} has no e-mail: assignment not sent", event.consultantId)
            consultant?.let { emails.send(it, CONSULTANT_ASSIGNED, params(organization, clientLink(event.tenantId))) }
            officers.forEach { emails.send(it, CONSULTANT_ASSIGNED_OFFICER, params(organization, "$base/")) }
        }
    }

    /** The organization's consultants learn that its answers wait for their review (FR10, FR11). */
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: AssessmentSubmitted) = tenants.runAs(event) {
        val key = "AssessmentSubmitted:${event.assessmentId}:${event.occurredAt}"
        if (alreadyHandled(key)) return@runAs
        val recipients = consultants.consultantEmails().values
        tx.executeWithoutResult {
            if (!claim(key)) return@executeWithoutResult
            if (recipients.isEmpty()) log.info("Assessment {} submitted, but its organization has no consultant e-mail", event.assessmentId)
            val organization = organizationName()
            recipients.forEach { emails.send(it, ASSESSMENT_SUBMITTED, params(organization, clientLink(event.tenantId))) }
        }
    }

    /** Only spares the calls to the identity provider on a redelivery; [claim] is what decides. */
    private fun alreadyHandled(key: String): Boolean = tx.execute { handled.existsByEventKey(key) } == true

    /** Takes the event, in the transaction that queues its e-mails: false when another delivery already has. */
    private fun claim(key: String): Boolean =
        handled.claim(UUID.randomUUID(), tenants.current().value, key, Instant.now()) == 1

    /** Fit for a subject line, which takes no line break and has a length limit: a bad name must not lose the e-mail. */
    private fun organizationName(): String =
        organizations.currentProfile()?.name?.replace(BLANKS, " ")?.trim()?.take(MAX_NAME) ?: UNNAMED_ORGANIZATION

    /** The client in the consultant area (`/portfolio/:org`, whose slug is the tenant id, ADR 0006). */
    private fun clientLink(tenant: TenantId) = "$base/portfolio/${tenant.value}"

    private fun params(organization: String, link: String) = mapOf("organization" to organization, "link" to link)

    private companion object {
        /** Any run of spaces, line breaks and other control characters. */
        val BLANKS = Regex("[\\s\\p{Cc}\\p{Zl}\\p{Zp}]+")
        /** Leaves room for the rest of the longest subject within EmailTemplates' limit. */
        const val MAX_NAME = 150
        const val RESPONSIBLE = "responsible"
        const val CONSULTANT_ASSIGNED = "consultant-assigned"
        const val CONSULTANT_ASSIGNED_OFFICER = "consultant-assigned-officer"
        const val ASSESSMENT_SUBMITTED = "assessment-submitted"
        /** Only before the organization registers its profile, which comes before both events. */
        const val UNNAMED_ORGANIZATION = "Organização sem nome"
    }
}
