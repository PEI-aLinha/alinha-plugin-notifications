package pt.alinha.notifications.internal.events

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.repository.Repository
import pt.alinha.core.tenant.TenantOwnedEntity
import java.time.Instant
import java.util.UUID

/** An event already turned into e-mails, so a redelivery sends nothing twice. Ids and its instant only in [eventKey]. */
@Entity
@Table(schema = "notifications", name = "event_email")
class EventEmail(
    @Column(name = "event_key", nullable = false, updatable = false) val eventKey: String,
    @Id val id: UUID = UUID.randomUUID(),
    @Column(name = "created_at", nullable = false, updatable = false) val createdAt: Instant = Instant.now(),
) : TenantOwnedEntity()

/** Plain Repository: every lookup is a derived query, so it carries the tenant filter. */
interface EventEmailRepository : Repository<EventEmail, UUID> {
    fun save(entity: EventEmail): EventEmail
    fun existsByEventKey(eventKey: String): Boolean
}
