package pt.alinha.notifications.internal.assistant

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantEntity
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.AssistantToolResult
import pt.alinha.core.aigateway.AssistantToolSpec
import pt.alinha.core.tenant.TenantContext
import pt.alinha.notifications.internal.inapp.InAppNotifications
import pt.alinha.notifications.internal.inapp.Notification
import java.time.LocalDate
import java.time.ZoneId

/** The record a notice is for the assistant's actions (mark-notification-read). */
internal const val NOTIFICATION_ENTITY = "notification"
private const val MAX_NOTIFICATIONS = 20
private const val WINDOW = 100
private val LISBON: ZoneId = ZoneId.of("Europe/Lisbon")
private val NOTIFICATION_READ = AssistantPermissionSpec("notification", "read")

private val KIND_LABELS = mapOf(
    "task" to "Tarefa",
    "assessment" to "Avaliação",
    "roadmap" to "Plano de ação",
    "organization" to "Organização",
    "assistant" to "Assistente",
)

/**
 * The caller's own notices (ADR 0023), as `GET /api/notifications` lists them (`notification:read`): only those addressed
 * to the caller (their token's `sub`) in this organization, unread first and then newest first, among the newest
 * [WINDOW]. Only the kind (a fixed label), the date and whether it was read: never the title (it may carry a task or
 * organization name someone else wrote), the body or the link.
 */
@Component
class ListMyNotificationsTool(
    private val notifications: InAppNotifications,
    private val tenants: TenantContext,
) : AssistantTool {
    override val spec = AssistantToolSpec(
        name = "list_my_notifications",
        label = "As minhas notificações",
        description = "Lists the signed-in person's own notifications in this organization, unread first: the kind " +
            "(task, assessment, action plan, organization, assistant), the date and whether each was read. Never their " +
            "text and never other people's notifications.",
        permission = NOTIFICATION_READ,
        params = listOf(
            AssistantParamSpec("status", AssistantParamType.ENUM, description = "Only notifications in this state.", values = listOf("unread", "read")),
            AssistantParamSpec(
                "limit", AssistantParamType.INTEGER,
                description = "How many notifications to return; $MAX_NOTIFICATIONS when absent.", minimum = 1, maximum = MAX_NOTIFICATIONS,
            ),
        ),
    )

    @Transactional(readOnly = true)
    override fun call(caller: AssistantCaller, args: Map<String, Any?>): AssistantToolResult? {
        if (!caller.can(NOTIFICATION_READ.resource, NOTIFICATION_READ.action)) return null
        if (runCatching { tenants.current() }.getOrNull() != caller.tenant) return null
        val subject = caller.subject ?: return null
        val status = args["status"] as String?
        val found = notifications.page(subject, 0, WINDOW).content
            .filter { status == null || (status == "unread") == (it.readAt == null) }
            .sortedBy { it.readAt != null }
        if (found.isEmpty()) return null
        val unread = found.count { it.readAt == null }
        val limit = args["limit"] as Int? ?: MAX_NOTIFICATIONS
        return AssistantToolResult(
            listOf(AssistantFact("Notificações encontradas", "${found.size} ($unread por ler)")) + found.take(limit).map(::fact),
            // The records mark-notification-read may name: unread ones only, by kind and date (never their text).
            found.take(limit).filter { it.readAt == null }.map { AssistantEntity(NOTIFICATION_ENTITY, it.id.toString(), label(it)) },
        )
    }

    private fun fact(notification: Notification): AssistantFact {
        val state = if (notification.readAt == null) "por ler" else "lida"
        return AssistantFact(KIND_LABELS[notification.kind] ?: "Notificação", "$state, de ${day(notification)}${idSuffix(notification)}")
    }

    /** Only unread notices can be marked as read, so only they carry the id the action's `id` param needs. */
    private fun idSuffix(notification: Notification) = if (notification.readAt == null) "; id=${notification.id}" else ""

    private fun label(notification: Notification) = "${KIND_LABELS[notification.kind] ?: "Notificação"} de ${day(notification)}"

    private fun day(notification: Notification): LocalDate = LocalDate.ofInstant(notification.createdAt, LISBON)
}
