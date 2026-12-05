package pt.alinha.notifications.internal.web

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.tenant.AssignedTenantReads
import pt.alinha.core.tenant.TenantAgnostic
import pt.alinha.notifications.internal.inapp.InAppNotifications
import pt.alinha.notifications.internal.inapp.Notification
import java.security.Principal
import java.time.Instant
import java.util.UUID

/** A notice as the bell shows it. [organizationId] tells a consultant which client it is about. */
data class NotificationResponse(
    val id: UUID,
    val organizationId: UUID,
    /** `task`, `assessment`, `roadmap` or `organization`. */
    val kind: String,
    val title: String,
    val body: String,
    val link: String?,
    val emailed: Boolean,
    val read: Boolean,
    val createdAt: Instant,
)

data class NotificationPage(val items: List<NotificationResponse>, val page: Int, val pageSize: Int, val total: Long)

data class UnreadCount(val unread: Long)

private fun Notification.toResponse() = NotificationResponse(
    id, requireNotNull(tenantId) { "A stored notice has a tenant" }, kind, title, body, link, emailed, readAt != null, createdAt,
)

/**
 * The caller's own notices (notifications#4). Every query names the caller (the token's `sub`, the principal's name),
 * so nobody ever reads or marks someone else's; the organization comes from the token (TenantContext filter).
 */
@RestController
@RequestMapping("/api/notifications")
class NotificationsController(
    private val notifications: InAppNotifications,
    private val portfolio: AssignedTenantReads,
) {

    /** Walking skeleton: proves the plugin is wired end to end. Every role may call it (`plugins:read`). */
    @RequiresPermission("plugins")
    @GetMapping("/ping")
    fun ping() = mapOf("plugin" to "notifications", "status" to "ok")

    /** The caller's notices in the current organization, newest first. */
    @RequiresPermission("notification", "read")
    @GetMapping
    fun list(
        principal: Principal,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") pageSize: Int,
    ): NotificationPage {
        val size = pageSize.coerceIn(1, MAX_PAGE_SIZE)
        // Clamped like pageSize: a page past the last one is just empty, and the offset stays far from overflowing.
        val found = notifications.page(principal.name, page.coerceIn(0, MAX_PAGE), size)
        return NotificationPage(found.content.map { it.toResponse() }, found.number, size, found.totalElements)
    }

    @RequiresPermission("notification", "read")
    @GetMapping("/unread-count")
    fun unread(principal: Principal) = UnreadCount(notifications.unread(principal.name))

    /** 204 also when it was already read; 404 when it is not one of the caller's notices in this organization. */
    @RequiresPermission("notification", "edit")
    @PostMapping("/{id}/read")
    fun markRead(principal: Principal, @PathVariable id: UUID): ResponseEntity<Void> {
        if (!notifications.markRead(principal.name, id)) throw ResponseStatusException(HttpStatus.NOT_FOUND)
        return ResponseEntity.noContent().build()
    }

    @RequiresPermission("notification", "edit")
    @PostMapping("/read-all")
    fun markAllRead(principal: Principal): ResponseEntity<Void> {
        notifications.markAllRead(principal.name)
        return ResponseEntity.noContent().build()
    }

    /**
     * A consultant's newest notices across their clients (ADR 0006): each organization in the token is read as
     * itself. Empty for anyone without assigned organizations. A notice is marked read through its organization.
     */
    @TenantAgnostic
    @RequiresPermission("notification", "read")
    @GetMapping("/portfolio")
    fun portfolio(principal: Principal): List<NotificationResponse> =
        portfolio.readEach { notifications.page(principal.name, 0, MAX_PAGE_SIZE).content.map { it.toResponse() } }
            .values.flatten()
            .sortedByDescending { it.createdAt }
            .take(MAX_PAGE_SIZE)

    @TenantAgnostic
    @RequiresPermission("notification", "read")
    @GetMapping("/portfolio/unread-count")
    fun portfolioUnread(principal: Principal) =
        UnreadCount(portfolio.readEach { notifications.unread(principal.name) }.values.sum())

    private companion object {
        const val MAX_PAGE_SIZE = 100

        /** Highest page read: with [MAX_PAGE_SIZE], an offset of one million notices, well within an `int`. */
        const val MAX_PAGE = 10_000
    }
}
