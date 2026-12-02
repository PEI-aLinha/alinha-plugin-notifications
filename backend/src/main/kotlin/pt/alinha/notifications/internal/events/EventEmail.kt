package pt.alinha.notifications.internal.events

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository
import org.springframework.data.repository.query.Param
import pt.alinha.core.tenant.TenantOwnedEntity
import java.time.Instant
import java.util.UUID

/** An event already turned into e-mails, so a redelivery sends nothing twice. Ids and its instant only in [eventKey]. */
@Entity
@Table(schema = "notifications", name = "event_email")
class EventEmail(
    @Column(name = "event_key", nullable = false, updatable = false) val eventKey: String,
    @Id val id: UUID,
    @Column(name = "created_at", nullable = false, updatable = false) val createdAt: Instant,
) : TenantOwnedEntity()

/** Plain Repository: every lookup is a derived query, so it carries the tenant filter. */
interface EventEmailRepository : Repository<EventEmail, UUID> {
    fun existsByEventKey(eventKey: String): Boolean

    /**
     * Records [eventKey] unless the tenant already has it (`event_email_uq`): 1 when recorded, 0 when another delivery
     * got there first (it waits for a concurrent one to commit). HQL, so it stays inside JPA (docs/tenancy.md); an
     * insert statement does not get the tenant filled in like an entity, so [tenant] is passed explicitly.
     */
    @Modifying
    @Query(
        """
        insert into EventEmail (id, tenantId, eventKey, createdAt) values (:id, :tenant, :eventKey, :createdAt)
        on conflict do nothing
        """,
    )
    fun claim(
        @Param("id") id: UUID,
        @Param("tenant") tenant: UUID,
        @Param("eventKey") eventKey: String,
        @Param("createdAt") createdAt: Instant,
    ): Int
}
