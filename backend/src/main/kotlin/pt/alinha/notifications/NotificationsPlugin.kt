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
        // E-mails about these events (alinha#217): EventEmails.
        consumes = setOf("ConsultantAssigned", "AssessmentSubmitted"),
        permissions = setOf(),
    )
}
