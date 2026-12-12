package pt.alinha.notifications.internal.events

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.tenant.TenantContext
import pt.alinha.notifications.api.EmailService
import pt.alinha.notifications.internal.EmailTemplates
import pt.alinha.notifications.internal.inapp.InAppNotifications
import pt.alinha.notifications.internal.inapp.NewNotification
import pt.alinha.notifications.internal.inapp.NotificationKind
import pt.alinha.notifications.internal.takeWhole
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID

/** Someone to tell: their token `sub` (for the bell) and their address, when they have one (for the e-mail). */
data class Person(val subject: String, val email: String?)

/**
 * How a notice reaches a person, by e-mail and in the bell, exactly once per key: shared by the notices of other
 * plugins' events ([EventNotifications]) and the deadline reminders (notifications#5). A key names what happened
 * with ids and dates only (e.g. `TaskAssigned:<taskId>:<occurredAt>`), never an address.
 *
 * The recipe: [alreadyHandled] outside a transaction to skip slow lookups on a repeat, then, in one transaction,
 * [claim] and only if it answers true, [tell] each person. A repeat, even a concurrent one, then sends nothing.
 */
@Component
class Notices(
    private val tenants: TenantContext,
    private val tx: TransactionTemplate,
    private val emails: EmailService,
    private val templates: EmailTemplates,
    private val inApp: InAppNotifications,
    private val handled: EventEmailRepository,
    @Value("\${ALINHA_PUBLIC_URL:http://localhost:5173}") publicUrl: String,
) {
    private val base = publicUrl.trimEnd('/')

    /** Only spares the calls to the identity provider on a repeat; [claim] is what decides. */
    fun alreadyHandled(key: String): Boolean = tx.execute { handled.existsByEventKey(key) } == true

    /** Takes [key] in the caller's transaction: false when another run already has. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun claim(key: String): Boolean = handled.claim(UUID.randomUUID(), tenants.current().value, key, Instant.now()) == 1

    /**
     * Queues [template] to [person]'s address, if any, and adds a notice to their bell with the e-mail's subject as
     * its title, so both say the same. The notice is keyed on [key], so it never shows twice. Joins the caller's
     * transaction, the one that [claim]ed [key].
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun tell(
        key: String, person: Person, kind: NotificationKind, template: String, params: Map<String, String>,
        body: String, link: String,
    ) {
        val linked = params + ("link" to base + link)
        person.email?.let { emails.send(it, template, linked) }
        inApp.notify(
            NewNotification(
                recipient = person.subject, kind = kind, title = templates.render(template, linked).subject,
                body = body, link = link, emailed = person.email != null, eventKey = key,
            ),
        )
    }

    /**
     * A notice in [person]'s bell only, no e-mail, keyed on [key]. Joins the caller's transaction, the one that
     * [claim]ed [key].
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun show(key: String, person: Person, kind: NotificationKind, title: String, body: String, link: String) {
        inApp.notify(
            NewNotification(
                recipient = person.subject, kind = kind, title = title, body = body, link = link, emailed = false,
                eventKey = key,
            ),
        )
    }

    /** The client in the consultant area (`/portfolio/:org`, whose slug is the tenant id, ADR 0006). */
    fun portfolioLink(tenant: TenantId) = "/portfolio/${tenant.value}"

    /** A page of the client area, from the app's root; [path] is relative to it (as `TaskView.link`). */
    fun clientLink(tenant: TenantId, path: String = "") =
        "/org/${tenant.value}" + path.trim('/').let { if (it.isEmpty()) "" else "/$it" }

    companion object {
        /** Any run of spaces, line breaks and other control characters. */
        private val BLANKS = Regex("[\\s\\p{Cc}\\p{Zl}\\p{Zp}]+")

        /** Leaves room for the rest of the longest subject within EmailTemplates' limit. */
        private const val MAX_NAME = 150

        /** Fit for a subject line, which takes no line break and has a length limit: a bad name must not lose the e-mail. */
        fun fit(text: String) = text.replace(BLANKS, " ").trim().takeWhole(MAX_NAME)
    }
}
