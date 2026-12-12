package pt.alinha.notifications.internal

import jakarta.mail.internet.InternetAddress
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.tenant.CorrelationContext
import pt.alinha.core.tenant.TenantContext
import pt.alinha.notifications.api.EmailService
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID

/** Internal: tells [EmailSender] that a delivery was committed. Ids only (docs/events.md). */
data class EmailQueued(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    val deliveryId: UUID,
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

@Service
class OutboxEmailService(
    private val templates: EmailTemplates,
    private val deliveries: EmailDeliveryRepository,
    private val audit: AuditTrail,
    private val events: ApplicationEventPublisher,
    private val tenants: TenantContext,
    private val correlation: CorrelationContext,
    private val secrets: EmailSecrets,
) : EmailService {

    // Rendered now, in the caller's thread, so a bad template or a missing param fails the caller's change.
    @Transactional(propagation = Propagation.MANDATORY)
    override fun send(to: String, template: String, params: Map<String, String>) = sendWithSecrets(to, template, params, emptyMap())

    /**
     * Like [send], but [secretParams] never reach the row: it stores [EmailSecrets.placeholder]s and the values
     * are held in memory until [EmailSender] substitutes them in the outgoing message. Internal: not in the api.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun sendWithSecrets(to: String, template: String, params: Map<String, String>, secrets: Map<String, String>) {
        require(secrets.keys.none { it in params }) { "A param cannot be both plain and secret" }
        // Store the normalised address, so "Ana <a@b.pt>" becomes "a@b.pt". The message omits it: personal data.
        val address = runCatching { InternetAddress(to, true).address }.getOrNull()
        require(address != null) { "Invalid email address" }
        // Plain values may be user text: defuse anything that looks like a placeholder, so a stored "{{secret:" only comes from a real secret.
        val plain = params.mapValues { it.value.replace("{{secret:", "{\u200B{secret:") }
        val placeholders = secrets.keys.map(EmailSecrets::placeholder)
        val email = templates.render(template, plain + secrets.keys.associateWith(EmailSecrets::placeholder))
        require(placeholders.none { email.subject.contains(it) }) { "A secret cannot go in an email subject" }
        val delivery = deliveries.save(EmailDelivery(recipient = address, template = template, subject = email.subject, html = email.html))
        if (secrets.isNotEmpty()) this.secrets.hold(delivery.id, secrets)
        audit.record("email.queue", "email", delivery.id.toString(), mapOf("template" to template))
        events.publishEvent(EmailQueued(tenants.current(), correlation.current(), delivery.id))
    }
}
