package pt.alinha.notifications.internal.assistant

import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AssistantActionKind
import pt.alinha.core.aigateway.AssistantActionProvider
import pt.alinha.core.aigateway.AssistantActionSpec
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantRequestSpec

private const val UUID_LENGTH = 36

/**
 * What the assistant may propose on notices (ADR 0019, 0023): mark one unread notice of the caller's as read. The notice
 * is a record `list_my_notifications` showed in the same question, so the model never chooses which one. The endpoint
 * only ever touches the caller's own notices. (Marking all of them read is the core catalogue's `mark-notifications-read`.)
 */
@Component
class NotificationAssistantActions : AssistantActionProvider {
    override fun actions() = listOf(
        AssistantActionSpec(
            id = "mark-notification-read",
            kind = AssistantActionKind.WRITE,
            label = "Marcar uma notificação como lida",
            description = "Marks one unread notification of the signed-in person as read. Look it up with " +
                "list_my_notifications first.",
            permission = AssistantPermissionSpec("notification", "edit"),
            request = AssistantRequestSpec("POST", "/notifications/{id}/read"),
            params = listOf(
                AssistantParamSpec(
                    "id", AssistantParamType.STRING, required = true, label = "Notificação", maxLength = UUID_LENGTH,
                    entity = NOTIFICATION_ENTITY, description = "Id of an unread notification. Look it up with list_my_notifications first.",
                ),
            ),
            summary = "Marcar a notificação «{id}» como lida.",
        ),
    )
}
