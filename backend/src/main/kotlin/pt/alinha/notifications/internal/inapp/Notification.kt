package pt.alinha.notifications.internal.inapp

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository
import org.springframework.data.repository.query.Param
import pt.alinha.core.tenant.TenantOwnedEntity
import java.time.Instant
import java.util.UUID

/** One notice to one person ([recipient], a token `sub`) in the app's bell (notifications#4). */
@Entity
@Table(schema = "notifications", name = "notification")
class Notification(
    @Id val id: UUID,
    @Column(nullable = false, updatable = false) val recipient: String,
    @Column(nullable = false, updatable = false) val kind: String,
    @Column(nullable = false, updatable = false) val title: String,
    @Column(nullable = false, updatable = false) val body: String,
    @Column(updatable = false) val link: String?,
    @Column(nullable = false, updatable = false) val emailed: Boolean,
    @Column(name = "event_key", nullable = false, updatable = false) val eventKey: String,
    @Column(name = "created_at", nullable = false, updatable = false) val createdAt: Instant,
    @Column(name = "read_at") val readAt: Instant? = null,
) : TenantOwnedEntity()

/**
 * Every query names the recipient, so a person only ever reads or changes their own notices; the tenant filter
 * (TenantOwnedEntity) keeps them inside the current organization. The bulk updates also name the tenant themselves,
 * so they never rely on Hibernate adding its tenant restriction to a JPQL `update`.
 */
interface NotificationRepository : Repository<Notification, UUID> {
    fun save(notification: Notification): Notification

    fun findByRecipientOrderByCreatedAtDescIdDesc(recipient: String, pageable: Pageable): Page<Notification>

    fun countByRecipientAndReadAtIsNull(recipient: String): Long

    fun existsByRecipientAndEventKey(recipient: String, eventKey: String): Boolean

    /**
     * 1 when [id] is the recipient's in [tenant] and was unread, 0 otherwise (already read, someone else's, another
     * organization's or unknown).
     */
    @Modifying
    @Query(
        "update Notification n set n.readAt = :now " +
            "where n.id = :id and n.recipient = :recipient and n.tenantId = :tenant and n.readAt is null",
    )
    fun markRead(
        @Param("id") id: UUID,
        @Param("recipient") recipient: String,
        @Param("tenant") tenant: UUID,
        @Param("now") now: Instant,
    ): Int

    fun existsByRecipientAndEventKeyStartingWithAndReadAtIsNullAndCreatedAtAfter(
        recipient: String,
        eventKeyPrefix: String,
        after: Instant,
    ): Boolean

    fun existsByIdAndRecipient(id: UUID, recipient: String): Boolean

    /** Only the recipient's unread notices in [tenant]: a consultant's other clients keep theirs. */
    @Modifying
    @Query(
        "update Notification n set n.readAt = :now " +
            "where n.recipient = :recipient and n.tenantId = :tenant and n.readAt is null",
    )
    fun markAllRead(@Param("recipient") recipient: String, @Param("tenant") tenant: UUID, @Param("now") now: Instant): Int
}
