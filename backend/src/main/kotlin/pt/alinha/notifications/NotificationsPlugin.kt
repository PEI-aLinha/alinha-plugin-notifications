package pt.alinha.notifications

import org.springframework.stereotype.Component
import pt.alinha.pluginapi.AlinhaPlugin
import pt.alinha.pluginapi.PluginKind
import pt.alinha.pluginapi.PluginManifest

/** Registers the plugin in the core's Module Registry. Keep in sync with plugin.yaml. */
@Component
class NotificationsPlugin : AlinhaPlugin {
    override val manifest = PluginManifest(
        id = "notifications",
        name = "Notifications",
        kind = PluginKind.FEATURE,
        version = "0.1.0",
        publishes = setOf(),
        // E-mails and in-app notices about these events (alinha#217, notifications#4): EventNotifications. Task
        // deadlines for the reminders (notifications#5): TaskDeadlines.
        consumes = setOf(
            "ConsultantAssigned", "AssessmentSubmitted", "TaskAssigned", "TaskCompleted", "RoadmapValidated",
            "ConversationSubmittedForReview", "ConversationReviewed", "ConversationHandedOff",
            "ConversationConsultantReplied", "ComplianceStateChanged", "AssessmentReturned", "TaskReminderRequested",
        ),
        permissions = setOf(READ, EDIT),
        // Everyone with an organization reads only their own notices: the queries filter by the caller, not the role.
        rolePermissions = mapOf(
            "responsible" to setOf(READ, EDIT),
            "analyst" to setOf(READ, EDIT),
            "consultant" to setOf(READ, EDIT),
        ),
    )

    companion object {
        /** The caller's own notices (the bell). */
        const val READ = "notification:read"
        /** Marking the caller's own notices as read. */
        const val EDIT = "notification:edit"
    }
}
