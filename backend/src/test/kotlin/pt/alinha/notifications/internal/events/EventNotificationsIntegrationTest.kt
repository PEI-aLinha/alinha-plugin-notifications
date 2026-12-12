package pt.alinha.notifications.internal.events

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
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import pt.alinha.assessment.events.AssessmentReturned
import pt.alinha.assessment.events.AssessmentSubmitted
import pt.alinha.assessment.events.ComplianceStateChanged
import pt.alinha.core.aigateway.ConversationConsultantReplied
import pt.alinha.core.aigateway.ConversationHandedBack
import pt.alinha.core.aigateway.ConversationHandedOff
import pt.alinha.core.aigateway.ConversationReviewed
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.aigateway.ConversationSubmittedForReview
import pt.alinha.core.audit.internal.AuditActor
import pt.alinha.core.audit.internal.JpaAuditTrail
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.HibernateTenantResolver
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.ScopedCorrelationContext
import pt.alinha.notifications.internal.AsyncConfig
import pt.alinha.notifications.internal.EmailDelivery
import pt.alinha.notifications.internal.EmailDeliveryRepository
import pt.alinha.notifications.internal.EmailSecrets
import pt.alinha.notifications.internal.EmailSender
import pt.alinha.notifications.internal.EmailTemplates
import pt.alinha.notifications.internal.FakeMailSender
import pt.alinha.notifications.internal.OutboxEmailService
import pt.alinha.organization.events.ConsultantAssigned
import pt.alinha.pluginapi.TenantId
import org.springframework.data.domain.PageRequest
import pt.alinha.assessment.events.RoadmapValidated
import pt.alinha.notifications.internal.inapp.InAppNotifications
import pt.alinha.notifications.internal.inapp.Notification
import pt.alinha.notifications.internal.inapp.NotificationRepository
import pt.alinha.organization.api.TaskStatus
import pt.alinha.organization.api.TaskView
import pt.alinha.organization.events.TaskAssigned
import pt.alinha.organization.events.TaskReminderRequested
import java.time.Instant
import java.time.LocalDate
import java.time.Duration
import java.util.UUID

/**
 * The e-mails and in-app notices the platform's events send (alinha#217, notifications#3, #4): each test publishes the
 * real event in a committed transaction, as its plugin does, and waits for what it must queue.
 */
/** "ao/à" or "o/a" before a person's name: copy must say "a {nome}" or speak to the reader ("si"). */
private val GENDERED = Regex("(^|\\s)(?i:ao|à|o|a|do|da|pelo|pela)\\s+\\p{Lu}\\p{Ll}+\\s+\\p{Lu}")

@Testcontainers
// No web environment: runAs refuses inside a request.
@SpringBootTest(classes = [EventNotificationsTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
class EventNotificationsIntegrationTest {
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
        }
    }

    @Autowired private lateinit var events: ApplicationEventPublisher
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var deliveries: EmailDeliveryRepository
    @Autowired private lateinit var consultants: FakeConsultantContacts
    @Autowired private lateinit var members: FakeTenantMembership
    @Autowired private lateinit var organizations: FakeOrganizationApi
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var notifications: NotificationRepository
    @Autowired private lateinit var taskApi: FakeTaskApi
    @Autowired private lateinit var directory: FakeUserDirectory

    private val tenant = TenantId(UUID.randomUUID())
    private val consultant = "consultant-${UUID.randomUUID()}"
    private val consultantEmail = "marta-${UUID.randomUUID()}@alinha.test"
    private val officerEmail = "ana-${UUID.randomUUID()}@empresa.test"
    private val analystEmail = "rui-${UUID.randomUUID()}@empresa.test"

    @BeforeEach
    fun organizationWithPeople() {
        consultants.byTenant[tenant.value] = mapOf(consultant to consultantEmail)
        members.byTenant[tenant.value] = listOf(
            FakeTenantMembership.member("ana", officerEmail, "responsible"),
            FakeTenantMembership.member("rui", analystEmail, "analyst"),
        )
        organizations.names[tenant.value] = "Metalúrgica Exemplo"
    }

    @Autowired private lateinit var inApp: InAppNotifications

    private fun publish(event: Any) = tx.executeWithoutResult { events.publishEvent(event) }

    private fun deliveries(): List<EmailDelivery> = tenants.runAs(tenant) { tx.execute { deliveries.findAll() }!! }

    private fun awaitDelivery(to: String, template: String): EmailDelivery {
        await().atMost(Duration.ofSeconds(10)).until { deliveries().any { it.recipient == to && it.template == template } }
        return deliveries().single { it.recipient == to && it.template == template }
    }

    private fun inbox(subject: String, tenant: TenantId = this.tenant): List<Notification> = tenants.runAs(tenant) {
        tx.execute { notifications.findByRecipientOrderByCreatedAtDescIdDesc(subject, PageRequest.of(0, 50)).content }!!
    }

    private fun awaitNotice(subject: String): Notification {
        await().atMost(Duration.ofSeconds(10)).until { inbox(subject).isNotEmpty() }
        return inbox(subject).single()
    }

    private fun task(id: UUID, title: String = "Registar os ativos da empresa", link: String? = "assets") = TaskView(
        id = id, type = "risk-assets-asset", typeLabel = "Registo de ativos", reference = "r-1", title = title,
        link = link, assigneeId = "rui", dueDate = LocalDate.of(2026, 12, 18), status = TaskStatus.OPEN,
        assignedAt = Instant.now(), completedAt = null,
    )

    private fun taskAssigned(id: UUID, assignee: String = "rui") =
        TaskAssigned(tenant, UUID.randomUUID(), id, "risk-assets-asset", "r-1", assignee, LocalDate.of(2026, 12, 18))

    private fun consultantAssigned() =
        ConsultantAssigned(tenant, UUID.randomUUID(), UUID.randomUUID(), consultant)

    @Test
    fun `a consultant assignment tells the consultant and the Designated Officer, in Portuguese`() {
        // Act
        publish(consultantAssigned())

        // Assert
        val toConsultant = awaitDelivery(consultantEmail, "consultant-assigned")
        assertThat(toConsultant.subject).isEqualTo("Nova organização atribuída: Metalúrgica Exemplo")
        val toOfficer = awaitDelivery(officerEmail, "consultant-assigned-officer")
        assertThat(toOfficer.subject).isEqualTo("A sua organização já tem acompanhamento de consultoria")
        assertThat(deliveries().none { it.recipient == analystEmail }).isTrue()
    }

    @Test
    fun `a consultant assignment e-mails that consultant only, not the organization's other consultants`() {
        // Arrange
        val colleague = "joana-${UUID.randomUUID()}"
        val colleagueEmail = "joana-${UUID.randomUUID()}@alinha.test"
        consultants.byTenant[tenant.value] = mapOf(consultant to consultantEmail, colleague to colleagueEmail)

        // Act
        publish(consultantAssigned())

        // Assert
        val toConsultant = awaitDelivery(consultantEmail, "consultant-assigned")
        assertThat(toConsultant.subject).isEqualTo("Nova organização atribuída: Metalúrgica Exemplo")
        awaitDelivery(officerEmail, "consultant-assigned-officer")
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(deliveries().filter { it.template == "consultant-assigned" }.map { it.recipient }).containsExactly(consultantEmail)
            assertThat(deliveries().none { it.recipient == colleagueEmail || it.recipient == analystEmail }).isTrue()
            assertThat(inbox(colleague)).isEmpty()
        }
    }

    @Test
    fun `the same assignment delivered twice sends each e-mail once`() {
        val event = consultantAssigned()

        publish(event)
        awaitDelivery(officerEmail, "consultant-assigned-officer")
        publish(event)

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(deliveries().count { it.recipient == consultantEmail }).isEqualTo(1)
            assertThat(deliveries().count { it.recipient == officerEmail }).isEqualTo(1)
        }
    }

    @Test
    fun `assigning the same consultant again later tells them again`() {
        val first = consultantAssigned()

        publish(first)
        publish(first.copy(occurredAt = first.occurredAt.plusSeconds(60)))

        await().atMost(Duration.ofSeconds(10)).until { deliveries().count { it.recipient == consultantEmail } == 2 }
    }

    @Test
    fun `the same submission delivered twice sends the e-mail once`() {
        val event = AssessmentSubmitted(tenant, UUID.randomUUID(), UUID.randomUUID())

        publish(event)
        awaitDelivery(consultantEmail, "assessment-submitted")
        publish(event)

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
            .untilAsserted { assertThat(deliveries()).hasSize(1) }
    }

    @Test
    fun `two deliveries of one event at once send each e-mail once`() {
        val event = consultantAssigned()

        // One transaction, two publications: both listeners run in parallel.
        tx.executeWithoutResult { repeat(2) { events.publishEvent(event) } }

        awaitDelivery(officerEmail, "consultant-assigned-officer")
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
            .untilAsserted { assertThat(deliveries()).hasSize(2) }
    }

    @Test
    fun `an event whose e-mails fail to queue is not recorded, so its redelivery sends them`() {
        val event = consultantAssigned()
        val working = members.byTenant.getValue(tenant.value)
        members.byTenant[tenant.value] = listOf(FakeTenantMembership.member("ana", "not an address", "responsible"))
        publish(event)
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
            .untilAsserted { assertThat(deliveries()).isEmpty() }

        members.byTenant[tenant.value] = working
        publish(event)

        awaitDelivery(officerEmail, "consultant-assigned-officer")
        awaitDelivery(consultantEmail, "consultant-assigned")
    }

    @Test
    fun `a consultant without an address does not stop the Designated Officer's e-mail`() {
        consultants.byTenant[tenant.value] = emptyMap()

        publish(consultantAssigned())

        awaitDelivery(officerEmail, "consultant-assigned-officer")
        assertThat(deliveries()).hasSize(1)
    }

    @Test
    fun `a name with line breaks or too long for a subject still gets its e-mail`() {
        organizations.names[tenant.value] = "Metalúrgica\r\nExemplo " + "x".repeat(200)

        publish(AssessmentSubmitted(tenant, UUID.randomUUID(), UUID.randomUUID()))

        val email = awaitDelivery(consultantEmail, "assessment-submitted")
        assertThat(email.subject).startsWith("Metalúrgica Exemplo xxx").endsWith(" submeteu a avaliação")
        assertThat(email.subject.length).isLessThanOrEqualTo(200)
    }

    @Test
    fun `a conversation awaiting review tells the consultants, with a link that opens it, and no conversation text`() {
        // Arrange
        val conversation = UUID.randomUUID()

        // Act
        publish(ConversationSubmittedForReview(tenant, UUID.randomUUID(), Instant.now(), conversation, "rui"))

        // Assert
        val email = awaitDelivery(consultantEmail, "conversation-submitted")
        assertThat(email.subject).isEqualTo("Resposta do assistente para rever")
        val notice = awaitNotice(consultant)
        assertThat(notice.title).isEqualTo("Resposta do assistente para rever")
        assertThat(notice.body).isEqualTo("Um pedido ao assistente de IA aguarda a sua revisão antes de chegar ao cliente.")
        assertThat(notice.link).isEqualTo("/portfolio/${tenant.value}?chat=$conversation")
        assertThat(notice.kind).isEqualTo("assistant")
        assertThat(deliveries().map { it.recipient }).containsExactly(consultantEmail)
        assertThat(inbox("rui")).isEmpty()
    }

    @Test
    fun `a conversation awaiting review never tells its owner, even when the owner is a consultant`() {
        val other = "joana-${UUID.randomUUID()}"
        consultants.byTenant[tenant.value] = mapOf(consultant to consultantEmail, other to "joana@alinha.test")

        publish(ConversationSubmittedForReview(tenant, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), consultant))

        awaitNotice(other)
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(inbox(consultant)).isEmpty()
            assertThat(deliveries().map { it.recipient }).containsExactly("joana@alinha.test")
        }
    }

    @Test
    fun `a reviewed conversation tells its owner only, by e-mail and in the app`() {
        // Arrange
        val conversation = UUID.randomUUID()

        // Act
        publish(ConversationReviewed(tenant, UUID.randomUUID(), Instant.now(), conversation, "rui"))

        // Assert
        val email = awaitDelivery(analystEmail, "conversation-reviewed")
        assertThat(email.subject).isEqualTo("A sua conversa foi revista")
        val notice = awaitNotice("rui")
        assertThat(notice.title).isEqualTo("A sua conversa foi revista")
        assertThat(notice.body).isEqualTo("A resposta do assistente foi revista. Já a pode ver.")
        assertThat(notice.link).isEqualTo("/org/${tenant.value}?chat=$conversation")
        assertThat(notice.kind).isEqualTo("assistant")
        assertThat(deliveries().map { it.recipient }).containsExactly(analystEmail)
        assertThat(inbox("ana")).isEmpty()
        assertThat(inbox(consultant)).isEmpty()
    }

    @Test
    fun `the same review events delivered twice send one e-mail and one notice each`() {
        val submitted = ConversationSubmittedForReview(tenant, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), "rui")
        val reviewed = ConversationReviewed(tenant, UUID.randomUUID(), Instant.now(), submitted.conversationId, "rui")

        publish(submitted)
        publish(reviewed)
        awaitNotice(consultant)
        awaitNotice("rui")
        publish(submitted)
        publish(reviewed)

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(deliveries()).hasSize(2)
            assertThat(inbox(consultant)).hasSize(1)
            assertThat(inbox("rui")).hasSize(1)
        }
    }

    @Test
    fun `a conversation reviewed for someone no longer in the organization tells nobody`() {
        publish(ConversationReviewed(tenant, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), "gone"))

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(deliveries()).isEmpty()
            assertThat(inbox("gone")).isEmpty()
            assertThat(inbox("rui")).isEmpty()
            assertThat(inbox("ana")).isEmpty()
        }
    }

    @Test
    fun `a handed-off conversation tells the consultants, with a link that opens it, and no conversation text`() {
        val conversation = UUID.randomUUID()

        publish(ConversationHandedOff(tenant, UUID.randomUUID(), Instant.now(), conversation, "rui", HandoffReason.REQUESTED))

        val email = awaitDelivery(consultantEmail, "conversation-handed-off")
        assertThat(email.subject).isEqualTo("Um cliente pediu ajuda no assistente")
        val notice = awaitNotice(consultant)
        assertThat(notice.title).isEqualTo("Um cliente pediu ajuda no assistente")
        assertThat(notice.body).isEqualTo("Abra a conversa para responder ao cliente.")
        assertThat(notice.link).isEqualTo("/portfolio/${tenant.value}?chat=$conversation")
        assertThat(notice.kind).isEqualTo("assistant")
        assertThat(deliveries().map { it.recipient }).containsExactly(consultantEmail)
        assertThat(inbox("rui")).isEmpty()
    }

    @Test
    fun `a handed-off conversation never tells its owner, even when the owner is a consultant`() {
        val other = "joana-${UUID.randomUUID()}"
        consultants.byTenant[tenant.value] = mapOf(consultant to consultantEmail, other to "joana@alinha.test")

        publish(ConversationHandedOff(tenant, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), consultant, HandoffReason.REQUESTED))

        awaitNotice(other)
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(inbox(consultant)).isEmpty()
            assertThat(deliveries().map { it.recipient }).containsExactly("joana@alinha.test")
        }
    }

    @Test
    fun `a consultant's reply tells the conversation's owner only, linking to the chat in the client area`() {
        val conversation = UUID.randomUUID()

        publish(ConversationConsultantReplied(tenant, UUID.randomUUID(), Instant.now(), conversation, "rui"))

        val email = awaitDelivery(analystEmail, "conversation-replied")
        assertThat(email.subject).isEqualTo("A equipa respondeu no assistente")
        val notice = awaitNotice("rui")
        assertThat(notice.title).isEqualTo("A equipa respondeu no assistente")
        assertThat(notice.body).isEqualTo("Abra a conversa para ler a mensagem.")
        assertThat(notice.link).isEqualTo("/org/${tenant.value}?chat=$conversation")
        assertThat(notice.kind).isEqualTo("assistant")
        assertThat(deliveries().map { it.recipient }).containsExactly(analystEmail)
        assertThat(inbox("ana")).isEmpty()
        assertThat(inbox(consultant)).isEmpty()
    }

    @Test
    fun `further replies send nothing while the owner has not read the first, and notify again once read`() {
        val conversation = UUID.randomUUID()
        fun reply() = ConversationConsultantReplied(tenant, UUID.randomUUID(), Instant.now(), conversation, "rui")

        publish(reply())
        val first = awaitNotice("rui")
        val second = reply()
        publish(second)
        await().atMost(Duration.ofSeconds(10)).until { handled("ConversationConsultantReplied:$conversation:${second.occurredAt}") }
        assertThat(inbox("rui")).hasSize(1)
        assertThat(deliveries()).hasSize(1)

        tenants.runAs(tenant) { inApp.markRead("rui", first.id) }
        publish(reply())

        await().atMost(Duration.ofSeconds(10)).until { inbox("rui").size == 2 }
        assertThat(deliveries()).hasSize(2)
    }

    @Test
    fun `handoff events delivered twice send one e-mail and one notice each`() {
        val conversation = UUID.randomUUID()
        val handedOff = ConversationHandedOff(tenant, UUID.randomUUID(), Instant.now(), conversation, "rui", HandoffReason.REQUESTED)
        val replied = ConversationConsultantReplied(tenant, UUID.randomUUID(), Instant.now(), conversation, "rui")

        publish(handedOff)
        publish(replied)
        awaitNotice(consultant)
        awaitNotice("rui")
        publish(handedOff)
        publish(replied)

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(deliveries()).hasSize(2)
            assertThat(inbox(consultant)).hasSize(1)
            assertThat(inbox("rui")).hasSize(1)
        }
    }

    @Test
    fun `a conversation handed back tells nobody`() {
        val handedBack = ConversationHandedBack(tenant, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), "rui")
        val marker = ConversationReviewed(tenant, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), "rui")

        publish(handedBack)
        publish(marker)

        // Only the marker's own notice exists: events are handled in order of arrival, and the hand-back adds none.
        awaitNotice("rui")
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(deliveries()).hasSize(1)
            assertThat(inbox("rui")).hasSize(1)
            assertThat(inbox(consultant)).isEmpty()
        }
    }

    @Test
    fun `a reply for someone no longer in the organization tells nobody`() {
        publish(ConversationConsultantReplied(tenant, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), "gone"))

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(deliveries()).isEmpty()
            assertThat(inbox("gone")).isEmpty()
        }
    }

    private fun handled(key: String) = jdbc.queryForObject(
        "select count(*) from notifications.event_email where event_key = ?", Int::class.java, key,
    ) == 1

    @Test
    fun `a conversation awaiting review in an organization without a consultant sends nothing and does not fail`() {
        consultants.byTenant[tenant.value] = emptyMap()
        val event = ConversationSubmittedForReview(tenant, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), "rui")

        publish(event)

        // Handled (recorded) without a crash, and nobody told.
        await().atMost(Duration.ofSeconds(10)).until { handled("ConversationSubmittedForReview:${event.conversationId}:${event.occurredAt}") }
        assertThat(deliveries()).isEmpty()
        assertThat(inbox(consultant)).isEmpty()
        assertThat(inbox("rui")).isEmpty()
    }

    @Test
    fun `a conversation awaiting review in another organization does not tell this organization's consultants`() {
        val other = TenantId(UUID.randomUUID())
        val otherConsultant = "other-consultant-${UUID.randomUUID()}"
        val otherEmail = "joao-${UUID.randomUUID()}@alinha.test"
        consultants.byTenant[other.value] = mapOf(otherConsultant to otherEmail)
        organizations.names[other.value] = "Outra Empresa"

        publish(ConversationSubmittedForReview(other, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), "rui"))

        await().atMost(Duration.ofSeconds(10)).until { inbox(otherConsultant, other).isNotEmpty() }
        val seenByOther = tenants.runAs(other) { tx.execute { deliveries.findAll() }!! }
        assertThat(seenByOther.map { it.recipient }).containsExactly(otherEmail)
        assertThat(deliveries()).isEmpty()
        assertThat(inbox(consultant)).isEmpty()
        assertThat(inbox(consultant, other)).isEmpty()
    }

    @Test
    fun `a conversation reviewed in another organization for this organization's member stays silent`() {
        val other = TenantId(UUID.randomUUID())
        members.byTenant[other.value] = emptyList()
        organizations.names[other.value] = "Outra Empresa"

        // "rui" is a member of this tenant only; the event is the other tenant's.
        val event = ConversationReviewed(other, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), "rui")
        publish(event)

        await().atMost(Duration.ofSeconds(10)).until {
            tenants.runAs(other) { handled("ConversationReviewed:${event.conversationId}:${event.occurredAt}") }
        }
        assertThat(deliveries()).isEmpty()
        assertThat(inbox("rui")).isEmpty()
        assertThat(inbox("rui", other)).isEmpty()
        assertThat(tenants.runAs(other) { tx.execute { deliveries.findAll() }!! }).isEmpty()
    }

    @Test
    fun `a submitted assessment tells the organization's consultants`() {
        publish(AssessmentSubmitted(tenant, UUID.randomUUID(), UUID.randomUUID()))

        val email = awaitDelivery(consultantEmail, "assessment-submitted")
        assertThat(email.subject).isEqualTo("Metalúrgica Exemplo submeteu a avaliação")
        assertThat(deliveries().none { it.recipient == officerEmail }).isTrue()
    }

    @Test
    fun `an organization without a consultant e-mail queues nothing and does not fail`() {
        consultants.byTenant[tenant.value] = emptyMap()
        val assessment = UUID.randomUUID()

        val event = AssessmentSubmitted(tenant, UUID.randomUUID(), assessment)

        publish(event)

        // Marked as handled: a retry later would not send it twice either.
        await().atMost(Duration.ofSeconds(10)).until {
            jdbc.queryForObject(
                "select count(*) from notifications.event_email where event_key = ?", Int::class.java,
                "AssessmentSubmitted:$assessment:${event.occurredAt}",
            ) == 1
        }
        assertThat(deliveries()).isEmpty()
    }

    @Test
    fun `each organization's event reaches its own consultant only`() {
        val other = TenantId(UUID.randomUUID())
        val otherEmail = "joao-${UUID.randomUUID()}@alinha.test"
        consultants.byTenant[other.value] = mapOf("other-consultant" to otherEmail)
        organizations.names[other.value] = "Outra Empresa"

        publish(AssessmentSubmitted(tenant, UUID.randomUUID(), UUID.randomUUID()))
        publish(AssessmentSubmitted(other, UUID.randomUUID(), UUID.randomUUID()))

        awaitDelivery(consultantEmail, "assessment-submitted")
        val seenByOther = { tenants.runAs(other) { tx.execute { deliveries.findAll() }!! } }
        await().atMost(Duration.ofSeconds(10)).until { seenByOther().isNotEmpty() }
        assertThat(seenByOther().map { it.recipient }).containsExactly(otherEmail)
        assertThat(deliveries().map { it.recipient }).containsExactly(consultantEmail)
    }

    @Test
    fun `the e-mails of one organization are queued under that organization only`() {
        publish(consultantAssigned())
        awaitDelivery(officerEmail, "consultant-assigned-officer")

        val other = TenantId(UUID.randomUUID())
        val seenByOther = tenants.runAs(other) { tx.execute { deliveries.findAll() }!! }
        assertThat(seenByOther.none { it.recipient == officerEmail }).isTrue()
    }

    @Test
    fun `a task assigned to an analyst tells that analyst only, by e-mail and in the app`() {
        // Arrange
        val id = UUID.randomUUID()
        taskApi.byTenant[tenant.value] = listOf(task(id))

        // Act
        publish(taskAssigned(id))

        // Assert
        val email = awaitDelivery(analystEmail, "task-assigned")
        assertThat(email.subject).isEqualTo("Pedido a si: Registar os ativos da empresa")
        val notice = awaitNotice("rui")
        assertThat(notice.title).isEqualTo("Pedido a si: Registar os ativos da empresa")
        assertThat(notice.body).isEqualTo("Registo de ativos. Prazo: 18/12/2026.")
        assertThat(notice.link).isEqualTo("/org/${tenant.value}/assets")
        assertThat(notice.kind).isEqualTo("task")
        assertThat(notice.emailed).isTrue()
        assertThat(deliveries().map { it.recipient }).containsExactly(analystEmail)
        assertThat(inbox("ana")).isEmpty()
        assertThat(inbox(consultant)).isEmpty()
    }

    @Test
    fun `the same task assignment delivered twice sends one e-mail and one notice`() {
        val id = UUID.randomUUID()
        taskApi.byTenant[tenant.value] = listOf(task(id))
        val event = taskAssigned(id)

        publish(event)
        awaitNotice("rui")
        publish(event)

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(deliveries()).hasSize(1)
            assertThat(inbox("rui")).hasSize(1)
        }
    }

    @Test
    fun `a task given to someone outside the organization tells nobody`() {
        val id = UUID.randomUUID()
        taskApi.byTenant[tenant.value] = listOf(task(id))
        val event = taskAssigned(id, assignee = "stranger")

        publish(event)

        await().atMost(Duration.ofSeconds(10)).until {
            jdbc.queryForObject(
                "select count(*) from notifications.event_email where event_key = ?", Int::class.java,
                "TaskAssigned:$id:${event.occurredAt}",
            ) == 1
        }
        assertThat(deliveries()).isEmpty()
        assertThat(inbox("stranger")).isEmpty()
    }

    @Test
    fun `a validated roadmap tells the Designated Officer, naming who validated it only in the e-mail`() {
        directory.names[consultant] = "Marta Ferreira"

        publish(RoadmapValidated(tenant, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), consultant))

        val email = awaitDelivery(officerEmail, "roadmap-validated")
        assertThat(email.subject).isEqualTo("Plano de ação e riscos validados")
        val notice = awaitNotice("ana")
        assertThat(notice.body).isEqualTo("O plano de ação foi validado. Já pode ver os riscos da empresa.")
        assertThat(notice.title + notice.body).doesNotContain("Marta Ferreira")
        assertThat(notice.link).isEqualTo("/org/${tenant.value}/risks")
        assertThat(deliveries().map { it.recipient }).containsExactly(officerEmail)
        assertThat(inbox("rui")).isEmpty()
        assertThat(inbox(consultant)).isEmpty()
    }

    @Test
    fun `a roadmap validated by someone the directory cannot name still tells the Designated Officer`() {
        publish(RoadmapValidated(tenant, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "gone"))

        awaitDelivery(officerEmail, "roadmap-validated")
        assertThat(awaitNotice("ana").body).isEqualTo("O plano de ação foi validado. Já pode ver os riscos da empresa.")
    }

    @Test
    fun `a returned assessment shows in the Designated Officer's bell only, with no e-mail`() {
        publish(AssessmentReturned(tenant, UUID.randomUUID(), UUID.randomUUID(), consultant))

        val notice = awaitNotice("ana")
        assertThat(notice.title).isEqualTo("A consultoria devolveu a avaliação para ser revista")
        assertThat(notice.body).isEqualTo("Leia o comentário, ajuste as respostas e volte a submeter.")
        assertThat(notice.link).isEqualTo("/org/${tenant.value}/assessment")
        assertThat(notice.emailed).isFalse()
        assertThat(inbox("rui")).isEmpty()
        assertThat(inbox(consultant)).isEmpty()
        assertThat(deliveries()).isEmpty()
    }

    @Test
    fun `a reminder shows in the assignee's bell only, naming the task and no e-mail`() {
        val id = UUID.randomUUID()
        taskApi.byTenant[tenant.value] = listOf(task(id))

        publish(TaskReminderRequested(tenant, UUID.randomUUID(), id, "risk-assets-asset", "r-1", "rui", LocalDate.of(2026, 12, 18)))

        val notice = awaitNotice("rui")
        assertThat(notice.title).isEqualTo("Lembrete: Registar os ativos da empresa")
        assertThat(notice.link).isEqualTo("/org/${tenant.value}/assets")
        assertThat(notice.emailed).isFalse()
        assertThat(inbox("ana")).isEmpty()
        assertThat(deliveries()).isEmpty()
    }

    @Test
    fun `a submitted assessment shows in each consultant's bell`() {
        publish(AssessmentSubmitted(tenant, UUID.randomUUID(), UUID.randomUUID()))

        val notice = awaitNotice(consultant)
        assertThat(notice.title).isEqualTo("Metalúrgica Exemplo submeteu a avaliação")
        assertThat(notice.link).isEqualTo("/portfolio/${tenant.value}")
        assertThat(inbox("ana")).isEmpty()
    }

    @Test
    fun `a consultant assignment shows in the consultant's and the Designated Officer's bells`() {
        publish(consultantAssigned())

        assertThat(awaitNotice(consultant).title).isEqualTo("Nova organização atribuída: Metalúrgica Exemplo")
        assertThat(awaitNotice("ana").link).isEqualTo("/org/${tenant.value}")
        assertThat(inbox("rui")).isEmpty()
    }

    @Test
    fun `a person without an address still gets the notice in the app`() {
        members.byTenant[tenant.value] = listOf(FakeTenantMembership.member("ana", null, "responsible"))

        publish(RoadmapValidated(tenant, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), consultant))

        assertThat(awaitNotice("ana").emailed).isFalse()
        assertThat(deliveries()).isEmpty()
    }

    @Test
    fun `no notice speaks to a person with a gendered article`() {
        val id = UUID.randomUUID()
        taskApi.byTenant[tenant.value] = listOf(task(id))
        directory.names[consultant] = "Marta Ferreira"

        publish(taskAssigned(id))
        publish(RoadmapValidated(tenant, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), consultant))
        publish(consultantAssigned())

        await().atMost(Duration.ofSeconds(10)).until { inbox("rui").isNotEmpty() && inbox("ana").size == 2 }
        val texts = (inbox("rui") + inbox("ana") + inbox(consultant)).flatMap { listOf(it.title, it.body) }
        assertThat(texts).noneMatch { GENDERED.containsMatchIn(it) }
    }

    private fun stateChanged(newlyFailing: Set<String>, recovered: Set<String> = emptySet()) = ComplianceStateChanged(
        tenant, UUID.randomUUID(), Instant.now(), UUID.randomUUID(), "nis2-qnrcs", newlyFailing, recovered,
    )

    @Test
    fun `controls that new evidence fails give the Designated Officer one notice for the run, and no e-mail`() {
        val event = stateChanged(setOf("PR.AA-1-B", "PR.PS-1-B", "PR.DS-1-B"))

        publish(event)
        val notice = awaitNotice("ana")
        publish(event)

        assertThat(notice.title).isEqualTo("3 medidas de segurança deixaram de estar cumpridas")
        assertThat(notice.link).isEqualTo("/org/${tenant.value}/assessment/results")
        assertThat(notice.kind).isEqualTo("assessment")
        assertThat(notice.emailed).isFalse()
        assertThat(notice.title + notice.body).doesNotContain("PR.AA")
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(inbox("ana")).hasSize(1)
            assertThat(inbox("rui")).isEmpty()
            assertThat(deliveries()).isEmpty()
        }
    }

    @Test
    fun `one failed control is told in the singular, and a recovery alone tells nobody`() {
        publish(stateChanged(emptySet(), recovered = setOf("PR.AA-1-B")))
        publish(stateChanged(setOf("PR.AA-1-B")))

        assertThat(awaitNotice("ana").title).isEqualTo("1 medida de segurança deixou de estar cumprida")
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
            .untilAsserted { assertThat(inbox("ana")).hasSize(1) }
    }

    @Test
    fun `the tasks to fix those controls send no notice of their own`() {
        publish(
            TaskAssigned(
                tenant, UUID.randomUUID(), UUID.randomUUID(), "assessment-control-fix", "nis2-qnrcs/PR.AA-1-B", "ana", null,
            ),
        )

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted {
            assertThat(inbox("ana")).isEmpty()
            assertThat(deliveries()).isEmpty()
        }
    }
}

@SpringBootConfiguration
@EnableAutoConfiguration
@AutoConfigurationPackage(basePackages = ["pt.alinha.core", "pt.alinha.notifications"])
@Import(
    JwtTenantContext::class, HibernateTenantResolver::class, ScopedCorrelationContext::class,
    AuditActor::class, JpaAuditTrail::class,
    AsyncConfig::class, EmailTemplates::class, OutboxEmailService::class, EmailSender::class, EmailSecrets::class, FakeMailSender::class,
    Notices::class, EventNotifications::class, InAppNotifications::class,
)
class EventNotificationsTestApplication {
    @Bean fun consultantContacts(tenants: TenantContext) = FakeConsultantContacts(tenants)
    @Bean fun tenantMembership(tenants: TenantContext) = FakeTenantMembership(tenants)
    @Bean fun organizationApi(tenants: TenantContext) = FakeOrganizationApi(tenants)
    @Bean fun taskApi(tenants: TenantContext) = FakeTaskApi(tenants)
    @Bean fun userDirectory() = FakeUserDirectory()
}
