package pt.alinha.notifications.internal.invitations

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import pt.alinha.notifications.internal.OutboxEmailService
import pt.alinha.notifications.internal.events.Notices
import pt.alinha.organization.api.AnalystInvitation
import pt.alinha.organization.api.InvitationMailer
import pt.alinha.organization.api.OrganizationApi
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * E-mails the link of a new analyst invitation (FR05, ADR 0007). The link carries the token, so it is a secret param:
 * held in memory until sent, never in the outbox row, the audit trail or the logs. The token goes in the URL
 * fragment, which browsers do not send to servers.
 */
@Component
class AnalystInvitationEmails(
    private val outbox: OutboxEmailService,
    private val organizations: OrganizationApi,
    @Value("\${ALINHA_PUBLIC_URL:http://localhost:5173}") publicUrl: String,
) : InvitationMailer {
    private val base = publicUrl.trimEnd('/')

    @Transactional(propagation = Propagation.MANDATORY)
    override fun send(invitation: AnalystInvitation) {
        // Fitted for the subject: a name with a line break or too long would fail the queueing and lose the e-mail.
        val organization = organizations.currentProfile()?.name?.let(Notices::fit)?.ifBlank { null } ?: "Organização sem nome"
        outbox.sendWithSecrets(
            to = invitation.email,
            template = "analyst-invitation",
            params = mapOf("organization" to organization, "expires" to EXPIRY.format(invitation.expiresAt)),
            secrets = mapOf("link" to "$base/onboarding/invitation#${invitation.token}"),
        )
    }

    private companion object {
        val EXPIRY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(ZoneId.of("Europe/Lisbon"))
    }
}
