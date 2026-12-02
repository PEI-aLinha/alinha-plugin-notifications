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
import pt.alinha.assessment.events.AssessmentSubmitted
import pt.alinha.core.audit.internal.AuditActor
import pt.alinha.core.audit.internal.JpaAuditTrail
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.HibernateTenantResolver
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.ScopedCorrelationContext
import pt.alinha.notifications.internal.AsyncConfig
import pt.alinha.notifications.internal.EmailDelivery
import pt.alinha.notifications.internal.EmailDeliveryRepository
import pt.alinha.notifications.internal.EmailSender
import pt.alinha.notifications.internal.EmailTemplates
import pt.alinha.notifications.internal.FakeMailSender
import pt.alinha.notifications.internal.OutboxEmailService
import pt.alinha.organization.events.ConsultantAssigned
import pt.alinha.pluginapi.TenantId
import java.time.Duration
import java.util.UUID

/**
 * The e-mails the platform's events send (alinha#217, notifications#3, #4): each test publishes the real event in a
 * committed transaction, as its plugin does, and waits for the e-mail it must queue.
 */
@Testcontainers
// No web environment: runAs refuses inside a request.
@SpringBootTest(classes = [EventEmailsTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
class EventEmailsIntegrationTest {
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

    private fun publish(event: Any) = tx.executeWithoutResult { events.publishEvent(event) }

    private fun deliveries(): List<EmailDelivery> = tenants.runAs(tenant) { tx.execute { deliveries.findAll() }!! }

    private fun awaitDelivery(to: String, template: String): EmailDelivery {
        await().atMost(Duration.ofSeconds(10)).until { deliveries().any { it.recipient == to && it.template == template } }
        return deliveries().single { it.recipient == to && it.template == template }
    }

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
        assertThat(toOfficer.subject).isEqualTo("A sua organização já tem um consultor")
        assertThat(deliveries().none { it.recipient == analystEmail }).isTrue()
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
}

@SpringBootConfiguration
@EnableAutoConfiguration
@AutoConfigurationPackage(basePackages = ["pt.alinha.core", "pt.alinha.notifications"])
@Import(
    JwtTenantContext::class, HibernateTenantResolver::class, ScopedCorrelationContext::class,
    AuditActor::class, JpaAuditTrail::class,
    AsyncConfig::class, EmailTemplates::class, OutboxEmailService::class, EmailSender::class, FakeMailSender::class,
    EventEmails::class,
)
class EventEmailsTestApplication {
    @Bean fun consultantContacts(tenants: TenantContext) = FakeConsultantContacts(tenants)
    @Bean fun tenantMembership(tenants: TenantContext) = FakeTenantMembership(tenants)
    @Bean fun organizationApi(tenants: TenantContext) = FakeOrganizationApi(tenants)
}
