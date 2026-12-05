package pt.alinha.notifications.internal.web

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.RequiresPermission

@RestController
@RequestMapping("/api/notifications")
class NotificationsController {

    /**
     * Walking skeleton: proves the plugin is wired end to end. Any role with an organization may call it
     * (`plugins:read`). It is not `@TenantAgnostic`, so a registrant with no organization gets 403.
     */
    @RequiresPermission("plugins")
    @GetMapping("/ping")
    fun ping() = mapOf("plugin" to "notifications", "status" to "ok")
}
