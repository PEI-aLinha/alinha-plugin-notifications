package pt.alinha.notifications.internal.assistant

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.aigateway.AssistantActionKind
import pt.alinha.notifications.internal.web.NotificationsController

/** The assistant's proposal for notices (ADR 0019): the spec must describe the endpoint it calls, exactly. */
class NotificationAssistantActionsTest {
    private val specs = NotificationAssistantActions().actions()
    private val spec = specs.single()

    @Test
    fun `the only action is mark-notification-read, a write, and its id is free in the catalogue`() {
        assertThat(spec.id).isEqualTo("mark-notification-read")
        assertThat(spec.kind).isEqualTo(AssistantActionKind.WRITE)
        assertThat(Regex("^[a-z][a-z0-9-]{0,63}$").matches(spec.id)).isTrue()
        assertThat(spec.id).isNotIn(
            "open-page", "create-asset", "create-service", "create-risk", "start-assessment", "invite-analyst", "mark-notifications-read",
        )
    }

    @Test
    fun `it calls the existing read endpoint with the permission that endpoint requires`() {
        val base = NotificationsController::class.java.getAnnotation(RequestMapping::class.java).value.single().removePrefix("/api")
        val method = NotificationsController::class.java.methods.single { m ->
            m.getAnnotation(PostMapping::class.java)?.value?.contains("/{id}/read") == true
        }
        val required = method.getAnnotation(RequiresPermission::class.java)

        assertThat(spec.request!!.method).isEqualTo("POST")
        assertThat(spec.request!!.path).isEqualTo("$base/{id}/read")
        assertThat(spec.permission!!.resource to spec.permission!!.action).isEqualTo(required.resource to required.action)
        assertThat(method.parameters.count { it.getAnnotation(PathVariable::class.java) != null }).isEqualTo(1)
    }

    @Test
    fun `the path param is a required, non-personal record of the notification type, and the texts are in the right language`() {
        val param = spec.params.single()
        assertThat(param.name).isEqualTo("id")
        assertThat(param.required).isTrue()
        assertThat(param.personal).isFalse()
        assertThat(param.entity).isEqualTo("notification")
        assertThat(param.maxLength).isEqualTo(36)
        assertThat(spec.label).matches("[A-Z].*").hasSizeLessThanOrEqualTo(120)
        assertThat(spec.description).contains("notification").hasSizeLessThanOrEqualTo(400)
        assertThat(spec.summary).contains("{id}").contains("notificação")
        assertThat(param.description.length).isLessThanOrEqualTo(200)
    }
}
