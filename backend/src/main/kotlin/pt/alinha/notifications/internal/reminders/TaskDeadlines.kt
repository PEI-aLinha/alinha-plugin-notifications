package pt.alinha.notifications.internal.reminders

import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.tenant.TenantContext
import pt.alinha.notifications.internal.AsyncConfig
import pt.alinha.organization.events.TaskAssigned
import pt.alinha.organization.events.TaskCompleted
import pt.alinha.pluginapi.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Keeps `task_deadline` up to date from organization's task events (notifications#5): what the reminder scheduler
 * scans, since organization's TaskApi lists tasks by type and not by deadline. Idempotent and order-proof: an event
 * only changes the row when it is newer than the last one applied, so a redelivery or a late one changes nothing.
 *
 * A read model, like `event_email`: rebuilt from events, holding no decision of its own, so it writes no audit entry.
 * Removing a task (`TaskApi.unassign`) publishes nothing; the scheduler checks each task again before it reminds.
 */
@Component
class TaskDeadlines(
    private val tenants: TenantContext,
    private val tx: TransactionTemplate,
    private val deadlines: TaskDeadlineRepository,
) {
    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: TaskAssigned) =
        apply(event, event.taskId, event.type, event.assigneeId, event.dueDate, open = true)

    @Async(AsyncConfig.EXECUTOR)
    @TransactionalEventListener
    fun on(event: TaskCompleted) =
        // Done: its deadline no longer matters; reopening the task publishes TaskAssigned, with the deadline again.
        apply(event, event.taskId, event.type, event.assigneeId, dueDate = null, open = false)

    private fun apply(event: DomainEvent, taskId: UUID, type: String, assignee: String, dueDate: LocalDate?, open: Boolean) =
        tenants.runAs(event) {
            tx.executeWithoutResult {
                // At the column's precision: compared with the event's nanoseconds, a stored instant always looks older.
                val at: Instant = event.occurredAt.truncatedTo(ChronoUnit.MICROS)
                if (deadlines.insert(taskId, tenants.current().value, type, assignee, dueDate, open, at) == 0) {
                    deadlines.update(taskId, assignee, dueDate, open, at)
                }
            }
        }
}
