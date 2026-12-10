package pt.alinha.notifications.internal.inapp

import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.tenant.TenantContext
import pt.alinha.notifications.internal.takeWhole
import java.time.Instant
import java.util.UUID

/** What a listener asks to show in one person's bell. Texts in European Portuguese, already fitted to their limits. */
data class NewNotification(
    val recipient: String,
    val kind: NotificationKind,
    val title: String,
    val body: String,
    /** From the app's root, e.g. `/org/<tenant>/tasks`; null when there is no page to open. */
    val link: String?,
    val emailed: Boolean,
    /** The event it comes from, so the same event never shows twice. */
    val eventKey: String,
)

/** What a notice is about; the page picks its icon from it. Stored lower-case, as the contract shows it. */
enum class NotificationKind { TASK, ASSESSMENT, ROADMAP, ORGANIZATION, ASSISTANT;

    val value: String get() = name.lowercase()
}

/** The in-app notices of the current organization (notifications#4). Every write is audited in its transaction. */
@Service
class InAppNotifications(
    private val notifications: NotificationRepository,
    private val audit: AuditTrail,
    private val tenants: TenantContext,
) {
    /** Adds [new] unless its recipient already has a notice of that event. Joins the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun notify(new: NewNotification) {
        if (notifications.existsByRecipientAndEventKey(new.recipient, new.eventKey)) return
        val saved = notifications.save(
            Notification(
                id = UUID.randomUUID(),
                recipient = new.recipient,
                kind = new.kind.value,
                title = new.title.takeWhole(MAX_TITLE),
                body = new.body.takeWhole(MAX_BODY),
                link = new.link?.takeIf { isAppPath(it) },
                emailed = new.emailed,
                eventKey = new.eventKey,
                createdAt = Instant.now(),
            ),
        )
        audit.record("notification.create", "notification", saved.id.toString(), mapOf("kind" to saved.kind))
    }

    /** Whether [recipient] has an unread notice, newer than [after], whose event key starts with [eventKeyPrefix]. */
    @Transactional(readOnly = true)
    fun hasUnread(recipient: String, eventKeyPrefix: String, after: Instant): Boolean =
        notifications.existsByRecipientAndEventKeyStartingWithAndReadAtIsNullAndCreatedAtAfter(recipient, eventKeyPrefix, after)

    @Transactional(readOnly = true)
    fun page(recipient: String, page: Int, size: Int): Page<Notification> =
        notifications.findByRecipientOrderByCreatedAtDescIdDesc(recipient, PageRequest.of(page, size))

    @Transactional(readOnly = true)
    fun unread(recipient: String): Long = notifications.countByRecipientAndReadAtIsNull(recipient)

    /** False when [id] is not one of [recipient]'s notices; reading one twice is fine. */
    @Transactional
    fun markRead(recipient: String, id: UUID): Boolean {
        if (!notifications.existsByIdAndRecipient(id, recipient)) return false
        if (notifications.markRead(id, recipient, tenants.current().value, Instant.now()) == 1) {
            audit.record("notification.read", "notification", id.toString())
        }
        return true
    }

    /** Marks every unread notice of [recipient] in the current organization as read; returns how many. */
    @Transactional
    fun markAllRead(recipient: String): Int {
        val count = notifications.markAllRead(recipient, tenants.current().value, Instant.now())
        if (count > 0) audit.record("notification.read-all", "notification", "all", mapOf("count" to count))
        return count
    }

    private companion object {
        const val MAX_TITLE = 200
        const val MAX_BODY = 500
        const val MAX_LINK = 500

        /** A path of this app from its root (`/org/...`): never `//host`, `/\host`, a scheme or a blank. */
        val APP_PATH = Regex("^/(?![/\\\\])[^\\s\\\\]*$")

        /** The bell navigates to it, so anything that could leave the app is dropped (the notice keeps no link). */
        fun isAppPath(link: String) = link.length <= MAX_LINK && APP_PATH.matches(link)
    }
}
