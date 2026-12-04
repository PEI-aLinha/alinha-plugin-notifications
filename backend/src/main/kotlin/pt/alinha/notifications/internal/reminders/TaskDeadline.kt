package pt.alinha.notifications.internal.reminders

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
import java.time.LocalDate
import java.util.UUID

/** One task's current deadline, as its latest event left it (notifications#5). Written by [TaskDeadlines] only. */
@Entity
@Table(schema = "notifications", name = "task_deadline")
class TaskDeadline(
    @Id @Column(name = "task_id") val taskId: UUID,
    @Column(name = "task_type", nullable = false) val taskType: String,
    @Column(nullable = false) val assignee: String,
    @Column(name = "due_date") val dueDate: LocalDate?,
    @Column(nullable = false) val open: Boolean,
    @Column(name = "changed_at", nullable = false) val changedAt: Instant,
) : TenantOwnedEntity()

/** HQL only (docs/tenancy.md), so every query and bulk change carries the tenant filter. */
interface TaskDeadlineRepository : Repository<TaskDeadline, UUID> {
    /** Open tasks whose deadline is between [from] and [to], both included, soonest first. */
    fun findByOpenTrueAndDueDateBetweenOrderByDueDateAscTaskIdAsc(from: LocalDate, to: LocalDate): List<TaskDeadline>

    /**
     * Adds the task unless the tenant already has it; 1 when added. An insert statement does not get the tenant
     * filled in like an entity, so [tenant] is passed explicitly (as `EventEmailRepository.claim`).
     */
    @Modifying
    @Query(
        """
        insert into TaskDeadline (taskId, tenantId, taskType, assignee, dueDate, open, changedAt)
        values (:taskId, :tenant, :type, :assignee, :dueDate, :open, :at)
        on conflict do nothing
        """,
    )
    fun insert(
        @Param("taskId") taskId: UUID,
        @Param("tenant") tenant: UUID,
        @Param("type") type: String,
        @Param("assignee") assignee: String,
        @Param("dueDate") dueDate: LocalDate?,
        @Param("open") open: Boolean,
        @Param("at") at: Instant,
    ): Int

    /** Applies a newer event to the task; 0 when the stored one is as new or newer. */
    @Modifying
    @Query(
        """
        update TaskDeadline d set d.assignee = :assignee, d.dueDate = :dueDate, d.open = :open, d.changedAt = :at
        where d.taskId = :taskId and d.changedAt < :at
        """,
    )
    fun update(
        @Param("taskId") taskId: UUID,
        @Param("assignee") assignee: String,
        @Param("dueDate") dueDate: LocalDate?,
        @Param("open") open: Boolean,
        @Param("at") at: Instant,
    ): Int

    /** Forgets the tasks whose deadline has passed: no reminder is ever sent for them. */
    @Modifying
    @Query("delete from TaskDeadline d where d.dueDate < :today")
    fun deletePast(@Param("today") today: LocalDate): Int
}
