package pt.alinha.notifications.internal.reminders

import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurationPackage
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.domain.PageRequest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import pt.alinha.core.audit.internal.AuditActor
import pt.alinha.core.audit.internal.JpaAuditTrail
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantJobs
import pt.alinha.core.tenant.internal.HibernateTenantResolver
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.ScopedCorrelationContext
import pt.alinha.core.tenant.internal.TenantJobRunner
import pt.alinha.notifications.internal.AsyncConfig
import pt.alinha.notifications.internal.EmailDelivery
import pt.alinha.notifications.internal.EmailDeliveryRepository
import pt.alinha.notifications.internal.EmailSecrets
import pt.alinha.notifications.internal.EmailSender
import pt.alinha.notifications.internal.EmailTemplates
import pt.alinha.notifications.internal.FakeMailSender
import pt.alinha.notifications.internal.OutboxEmailService
import pt.alinha.notifications.internal.events.FakeConsultantContacts
import pt.alinha.notifications.internal.events.FakeOrganizationApi
import pt.alinha.notifications.internal.events.FakeTaskApi
import pt.alinha.notifications.internal.events.FakeTenantMembership
import pt.alinha.notifications.internal.events.FakeUserDirectory
import pt.alinha.notifications.internal.events.Notices
import pt.alinha.notifications.internal.inapp.InAppNotifications
import pt.alinha.notifications.internal.inapp.Notification
import pt.alinha.notifications.internal.inapp.NotificationRepository
import pt.alinha.organization.api.TaskStatus
import pt.alinha.organization.api.TaskView
import pt.alinha.organization.events.TaskAssigned
import pt.alinha.organization.events.TaskCompleted
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** 15 December 2026, 09:00 in Lisbon: every test's "today". */
private val TODAY: LocalDate = LocalDate.of(2026, 12, 15)
private val EARLIEST: LocalDate = LocalDate.of(2000, 1, 1)
private val LATEST: LocalDate = LocalDate.of(2100, 1, 1)
private val FIXED: Clock = Clock.fixed(Instant.parse("2026-12-15T09:00:00Z"), ZoneId.of("UTC"))

/**
 * Deadline reminders (notifications#5) on the real notifications and core schemas: the task events fill the read
 * model, then the scheduler runs with a fixed clock, for every organization as itself, as in production.
 */
@Testcontainers
// No web environment: runAs refuses inside a request.
@SpringBootTest(classes = [DeadlineRemindersTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
class DeadlineRemindersIntegrationTest {
    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:17")

        @DynamicPropertySource
        @JvmStatic
        fun datasource(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
            registry.add("spring.flyway.locations") { "classpath:db/migration/core,classpath:db/migration/notifications" }
            registry.add("ALINHA_PUBLIC_URL") { "https://app.alinha.test/" }
            // Never fires during the tests: they run it themselves, with a fixed clock.
            registry.add("alinha.notifications.reminders.cron") { "-" }
        }
    }

    @Autowired private lateinit var events: ApplicationEventPublisher
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var jobs: TenantJobs
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var notices: Notices
    @Autowired private lateinit var deadlineRepository: TaskDeadlineRepository
    @Autowired private lateinit var deliveries: EmailDeliveryRepository
    @Autowired private lateinit var notifications: NotificationRepository
    @Autowired private lateinit var consultants: FakeConsultantContacts
    @Autowired private lateinit var members: FakeTenantMembership
    @Autowired private lateinit var taskApi: FakeTaskApi
    @Autowired private lateinit var directory: FakeUserDirectory
    @Autowired private lateinit var configured: ReminderProperties

    private val tenant = newTenant()
    private val analystEmail = "rui-${UUID.randomUUID()}@empresa.test"
    private val consultant = "marta-${UUID.randomUUID()}"

    private fun newTenant() = TenantId(UUID.randomUUID())

    @BeforeEach
    fun organizationWithPeople() = organization(tenant, "rui", analystEmail)

    /** An organization in `core.tenant` with one analyst and one consultant who has an emergency phone. */
    private fun organization(tenant: TenantId, analyst: String, email: String) {
        jdbc.update("insert into core.tenant (id, owner_subject) values (?, ?)", tenant.value, "test:" + tenant.value)
        members.byTenant[tenant.value] = listOf(FakeTenantMembership.member(analyst, email, "analyst"))
        consultants.byTenant[tenant.value] = mapOf(consultant to "$consultant@alinha.test")
        consultants.phones[tenant.value] = mapOf(consultant to "+351210000101")
        directory.names[consultant] = "Marta Ferreira"
    }

    private fun reminders(leadDays: Long = configured.leadDays) = DeadlineReminders(
        jobs, tenants, tx, notices, deadlineRepository, taskApi, members, consultants, directory,
        ReminderProperties(leadDays = leadDays), FIXED,
    )

    private fun task(id: UUID, due: LocalDate?, assignee: String = "rui", status: TaskStatus = TaskStatus.OPEN) = TaskView(
        id = id, type = "risk-assets-asset", typeLabel = "Registo de ativos", reference = "r-$id",
        title = "Registar os ativos da empresa", link = "assets", assigneeId = assignee, dueDate = due, status = status,
        assignedAt = Instant.now(), completedAt = null,
    )

    /** A task, as organization holds it and as its TaskAssigned event left it in the read model. */
    private fun given(vararg tasks: TaskView, tenant: TenantId = this.tenant) {
        taskApi.byTenant[tenant.value] = taskApi.byTenant[tenant.value].orEmpty() + tasks
        tasks.forEach { project(it, tenant) }
    }

    private fun project(task: TaskView, tenant: TenantId = this.tenant, at: Instant = Instant.now()) = tenants.runAs(tenant) {
        tx.executeWithoutResult {
            deadlineRepository.insert(task.id, tenant.value, task.type, task.assigneeId, task.dueDate, open = true, at = at)
        }
    }

    private fun remind(reminders: DeadlineReminders = reminders(), tenant: TenantId = this.tenant) =
        tenants.runAs(tenant) { reminders.remindDue() }

    private fun deliveries(tenant: TenantId = this.tenant): List<EmailDelivery> =
        tenants.runAs(tenant) { tx.execute { deliveries.findAll() }!! }.filter { it.template == "deadline-reminder" }

    private fun inbox(subject: String, tenant: TenantId = this.tenant): List<Notification> = tenants.runAs(tenant) {
        tx.execute { notifications.findByRecipientOrderByCreatedAtDescIdDesc(subject, PageRequest.of(0, 50)).content }!!
    }

    private fun deadline(taskId: UUID, tenant: TenantId = this.tenant): TaskDeadline? = tenants.runAs(tenant) {
        tx.execute { deadlineRepository.findByOpenTrueAndDueDateBetweenOrderByDueDateAscTaskIdAsc(EARLIEST, LATEST) }
            ?.firstOrNull { it.taskId == taskId }
    }

    @Test
    fun `a deadline inside the lead time sends one reminder, by e-mail and in the app`() {
        // Arrange: due in 3 days, the default lead time
        val id = UUID.randomUUID()
        given(task(id, TODAY.plusDays(3)))

        // Act
        val sent = remind()

        // Assert
        assertThat(sent).isEqualTo(1)
        val email = deliveries().single()
        assertThat(email.recipient).isEqualTo(analystEmail)
        assertThat(email.subject).isEqualTo("Prazo a aproximar-se: Registar os ativos da empresa")
        assertThat(email.html).contains("18/12/2026", "daqui a 3 dias", "https://app.alinha.test/org/${tenant.value}/assets")
        val notice = inbox("rui").single()
        assertThat(notice.title).isEqualTo(email.subject)
        assertThat(notice.body).isEqualTo("Prazo: 18/12/2026 (daqui a 3 dias).")
        assertThat(notice.link).isEqualTo("/org/${tenant.value}/assets")
        assertThat(notice.kind).isEqualTo("task")
    }

    @Test
    fun `a deadline outside the lead time, or already past, sends nothing`() {
        given(task(UUID.randomUUID(), TODAY.plusDays(4)), task(UUID.randomUUID(), TODAY.minusDays(1)))
        given(task(UUID.randomUUID(), due = null))

        assertThat(remind()).isZero()
        assertThat(deliveries()).isEmpty()
        assertThat(inbox("rui")).isEmpty()
    }

    @Test
    fun `a deadline today says so`() {
        given(task(UUID.randomUUID(), TODAY))

        remind()

        assertThat(inbox("rui").single().body).isEqualTo("Prazo: 15/12/2026 (hoje).")
    }

    @Test
    fun `the lead time comes from configuration`() {
        // Arrange: due in 7 days, outside the default 3 but inside a configured 10
        val id = UUID.randomUUID()
        given(task(id, TODAY.plusDays(7)))

        // Act and assert
        assertThat(configured.leadDays).isEqualTo(ReminderProperties.DEFAULT_LEAD_DAYS)
        assertThat(remind(reminders())).isZero()
        assertThat(remind(reminders(leadDays = 10))).isEqualTo(1)
        assertThat(deliveries()).hasSize(1)
    }

    @Test
    fun `a reminder is sent once per deadline, however often the scheduler runs`() {
        given(task(UUID.randomUUID(), TODAY.plusDays(2)))

        val first = remind()
        val second = remind()
        val third = remind(reminders(leadDays = 5))

        assertThat(listOf(first, second, third)).containsExactly(1, 0, 0)
        assertThat(deliveries()).hasSize(1)
        assertThat(inbox("rui")).hasSize(1)
    }

    @Test
    fun `a new deadline gets a reminder of its own`() {
        val id = UUID.randomUUID()
        given(task(id, TODAY.plusDays(3)))
        remind()

        // The task moves to the day after; its TaskAssigned event updates the read model
        taskApi.byTenant[tenant.value] = listOf(task(id, TODAY.plusDays(1)))
        tenants.runAs(tenant) {
            tx.executeWithoutResult {
                deadlineRepository.update(id, "rui", TODAY.plusDays(1), open = true, at = Instant.now().plusSeconds(1))
            }
        }

        assertThat(remind()).isEqualTo(1)
        assertThat(inbox("rui").map { it.body })
            .containsExactlyInAnyOrder("Prazo: 16/12/2026 (amanhã).", "Prazo: 18/12/2026 (daqui a 3 dias).")
    }

    @Test
    fun `alert e-mails give the consultant's emergency contact`() {
        given(task(UUID.randomUUID(), TODAY.plusDays(1)))

        remind()

        assertThat(deliveries().single().html)
            .contains("Em caso de emergência, contacte quem acompanha a sua organização: Marta Ferreira, +351210000101.")
    }

    @Test
    fun `without an emergency phone the e-mail points to the consultancy team and still goes`() {
        consultants.phones.remove(tenant.value)
        given(task(UUID.randomUUID(), TODAY.plusDays(1)))

        remind()

        assertThat(deliveries().single().html)
            .contains("Em caso de emergência, contacte a equipa de consultoria que acompanha a sua organização.")
    }

    @Test
    fun `a consultant the directory cannot name is given by phone only, never by id`() {
        directory.names.remove(consultant)
        given(task(UUID.randomUUID(), TODAY.plusDays(1)))

        remind()

        assertThat(deliveries().single().html).contains("organização: +351210000101.").doesNotContain(consultant)
    }

    @Test
    fun `a task done, reassigned or moved since its last event is not reminded`() {
        // Arrange: the read model still has the old state of each task
        val done = UUID.randomUUID()
        val reassigned = UUID.randomUUID()
        val moved = UUID.randomUUID()
        val removed = UUID.randomUUID()
        listOf(done, reassigned, moved, removed).forEach { project(task(it, TODAY.plusDays(1))) }
        taskApi.byTenant[tenant.value] = listOf(
            task(done, TODAY.plusDays(1), status = TaskStatus.DONE),
            task(reassigned, TODAY.plusDays(1), assignee = "ana"),
            task(moved, TODAY.plusDays(20)),
        )

        assertThat(remind()).isZero()
        assertThat(deliveries()).isEmpty()
    }

    @Test
    fun `a task assigned to someone who is not a member reminds nobody`() {
        given(task(UUID.randomUUID(), TODAY.plusDays(1), assignee = "stranger"))

        assertThat(remind()).isZero()
        assertThat(inbox("stranger")).isEmpty()
    }

    @Test
    fun `the scheduler runs per organization, and one organization's deadlines never reach another's people`() {
        // Arrange: two organizations, each with a task due tomorrow, and the same analyst sub in both
        val other = newTenant()
        val otherEmail = "rui-${UUID.randomUUID()}@outra.test"
        organization(other, "rui", otherEmail)
        val mine = UUID.randomUUID()
        val theirs = UUID.randomUUID()
        given(task(mine, TODAY.plusDays(1)))
        given(task(theirs, TODAY.plusDays(2)), tenant = other)

        // Act: the real scheduled entry point, over every organization
        reminders().run()

        // Assert
        assertThat(deliveries().map { it.recipient }).containsExactly(analystEmail)
        assertThat(deliveries(other).map { it.recipient }).containsExactly(otherEmail)
        assertThat(inbox("rui").map { it.body }).containsExactly("Prazo: 16/12/2026 (amanhã).")
        assertThat(inbox("rui", other).map { it.body }).containsExactly("Prazo: 17/12/2026 (daqui a 2 dias).")
    }

    @Test
    fun `an organization whose lookups fail does not stop the others`() {
        val broken = newTenant()
        organization(broken, "ines", "ines-${UUID.randomUUID()}@empresa.test")
        given(task(UUID.randomUUID(), TODAY.plusDays(1), assignee = "ines"), tenant = broken)
        given(task(UUID.randomUUID(), TODAY.plusDays(1)))
        members.failFor += broken.value

        reminders().run()

        assertThat(deliveries()).hasSize(1)
        assertThat(deliveries(broken)).isEmpty()
        members.failFor -= broken.value
    }

    @Test
    fun `task events keep the read model, and an older event delivered late changes nothing`() {
        // Arrange
        val id = UUID.randomUUID()
        val assigned = TaskAssigned(tenant, UUID.randomUUID(), id, "risk-assets-asset", "r-1", "rui", TODAY.plusDays(2))
        val completed =
            TaskCompleted(tenant, UUID.randomUUID(), id, "risk-assets-asset", "r-1", "rui", assigned.occurredAt.plusSeconds(5))

        // Act and assert: assigned, then done, then the assignment again (late)
        tx.executeWithoutResult { events.publishEvent(assigned) }
        await().atMost(Duration.ofSeconds(10)).until { deadline(id)?.dueDate == TODAY.plusDays(2) }
        tx.executeWithoutResult { events.publishEvent(completed) }
        await().atMost(Duration.ofSeconds(10)).until { deadline(id) == null }
        tx.executeWithoutResult { events.publishEvent(assigned) }
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(3)).until { deadline(id) == null }
    }

    @Test
    fun `an older event within the same microsecond changes nothing`() {
        // Arrange: stored to the microsecond, the assignment looks older than an event 1 ns before it
        val id = UUID.randomUUID()
        val at = Instant.parse("2026-12-01T10:00:00.123456789Z")
        val assigned = TaskAssigned(tenant, UUID.randomUUID(), id, "risk-assets-asset", "r-1", "rui", TODAY.plusDays(2), at)
        val older = TaskCompleted(tenant, UUID.randomUUID(), id, "risk-assets-asset", "r-1", "rui", at.minusNanos(1))
        tx.executeWithoutResult { events.publishEvent(assigned) }
        await().atMost(Duration.ofSeconds(10)).until { deadline(id)?.dueDate == TODAY.plusDays(2) }

        // Act
        tx.executeWithoutResult { events.publishEvent(older) }

        // Assert
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(3)).until { deadline(id)?.dueDate == TODAY.plusDays(2) }
    }

    @Test
    fun `past deadlines are forgotten`() {
        val past = UUID.randomUUID()
        given(task(past, TODAY.minusDays(3)))

        remind()

        val left = jdbc.queryForObject("select count(*) from notifications.task_deadline where task_id = ?", Long::class.java, past)
        assertThat(left).isZero()
    }

    @Test
    fun `done tasks and tasks without a deadline are forgotten once settled, not before`() {
        // Arrange: last event 8 days before the run (settled) or 1 day before (a late redelivery may still come)
        val old = FIXED.instant().minus(Duration.ofDays(8))
        val recent = FIXED.instant().minus(Duration.ofDays(1))
        val doneOld = UUID.randomUUID()
        val noDeadlineOld = UUID.randomUUID()
        val doneRecent = UUID.randomUUID()
        val noDeadlineRecent = UUID.randomUUID()
        tenants.runAs(tenant) {
            tx.executeWithoutResult {
                deadlineRepository.insert(doneOld, tenant.value, "risk-assets-asset", "rui", null, open = false, at = old)
                deadlineRepository.insert(noDeadlineOld, tenant.value, "risk-assets-asset", "rui", null, open = true, at = old)
                deadlineRepository.insert(doneRecent, tenant.value, "risk-assets-asset", "rui", null, open = false, at = recent)
                deadlineRepository.insert(noDeadlineRecent, tenant.value, "risk-assets-asset", "rui", null, open = true, at = recent)
            }
        }

        // Act
        remind()

        // Assert
        val left = jdbc.queryForList(
            "select task_id from notifications.task_deadline where task_id in (?, ?, ?, ?)", UUID::class.java,
            doneOld, noDeadlineOld, doneRecent, noDeadlineRecent,
        )
        assertThat(left).containsExactlyInAnyOrder(doneRecent, noDeadlineRecent)
    }
}

@SpringBootConfiguration
@EnableAutoConfiguration
@AutoConfigurationPackage(basePackages = ["pt.alinha.core", "pt.alinha.notifications"])
@Import(
    JwtTenantContext::class, HibernateTenantResolver::class, ScopedCorrelationContext::class, TenantJobRunner::class,
    AuditActor::class, JpaAuditTrail::class,
    AsyncConfig::class, EmailTemplates::class, OutboxEmailService::class, EmailSender::class, EmailSecrets::class, FakeMailSender::class,
    Notices::class, InAppNotifications::class, TaskDeadlines::class, DeadlineReminders::class,
)
class DeadlineRemindersTestApplication {
    @Bean fun consultantContacts(tenants: TenantContext) = FakeConsultantContacts(tenants)
    @Bean fun tenantMembership(tenants: TenantContext) = FakeTenantMembership(tenants)
    @Bean fun organizationApi(tenants: TenantContext) = FakeOrganizationApi(tenants)
    @Bean fun taskApi(tenants: TenantContext) = FakeTaskApi(tenants)
    @Bean fun userDirectory() = FakeUserDirectory()
}
