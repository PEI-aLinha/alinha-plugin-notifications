package pt.alinha.notifications.internal.invitations

import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurationPackage
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import pt.alinha.core.audit.internal.AuditActor
import pt.alinha.core.audit.internal.JpaAuditTrail
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.HibernateTenantResolver
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.ScopedCorrelationContext
import pt.alinha.notifications.internal.AsyncConfig
import pt.alinha.notifications.internal.EmailSecrets
import pt.alinha.notifications.internal.EmailSender
import pt.alinha.notifications.internal.EmailTemplates
import pt.alinha.notifications.internal.OutboxEmailService
import pt.alinha.notifications.internal.events.FakeOrganizationApi
import pt.alinha.organization.api.AnalystInvitation
import pt.alinha.organization.api.InvitationMailer
import pt.alinha.pluginapi.TenantId
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The invitation e-mail goes out over real SMTP (Mailpit), so the test reads what the invitee would receive. */
@Testcontainers
// No web environment: runAs refuses inside a request.
@ExtendWith(OutputCaptureExtension::class)
@SpringBootTest(classes = [AnalystInvitationTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
class AnalystInvitationEmailIntegrationTest {
    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:17")

        @Container
        @JvmStatic
        val mailpit: GenericContainer<*> = GenericContainer("axllent/mailpit:v1.33.1").withExposedPorts(1025, 8025)

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
            registry.add("spring.flyway.locations") { "classpath:db/migration/core,classpath:db/migration/notifications" }
            registry.add("spring.mail.host") { mailpit.host }
            registry.add("spring.mail.port") { mailpit.getMappedPort(1025) }
            registry.add("ALINHA_PUBLIC_URL") { "https://alinha.test" }
        }
    }

    @Autowired private lateinit var mailer: InvitationMailer
    @Autowired private lateinit var organizations: FakeOrganizationApi
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val tenant = TenantId(UUID.randomUUID())
    private val http = HttpClient.newHttpClient()

    private fun <T> asTenant(block: () -> T): T = tenants.runAs(tenant) { tx.execute { block() } as T }

    private class Received(val recipients: List<String>, val cc: List<String>, val bcc: List<String>, val subject: String, val html: String)

    private fun mailpit(path: String): String = http.send(
        HttpRequest.newBuilder(URI("http://${mailpit.host}:${mailpit.getMappedPort(8025)}$path")).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    ).body()

    /** Mailpit is shared by the tests of this class: find the message by its unique recipient, never by position. */
    private fun awaitMailpitMessageTo(to: String): Received {
        var id: String? = null
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(200)).until {
            id = JsonPath.parse(mailpit("/api/v1/messages")).read<List<String>>("$.messages[?(@.To[0].Address == '$to')].ID").firstOrNull()
            id != null
        }
        val json = JsonPath.parse(mailpit("/api/v1/message/$id"))
        return Received(
            recipients = json.read("$.To[*].Address"), cc = json.read("$.Cc[*].Address"), bcc = json.read("$.Bcc[*].Address"),
            subject = json.read("$.Subject"), html = json.read("$.HTML"),
        )
    }

    @Test
    fun `the invitee receives a Portuguese e-mail with the onboarding link`(output: CapturedOutput) {
        val token = "tok-${UUID.randomUUID()}"
        val to = "convidado-${UUID.randomUUID()}@empresa.test"
        organizations.names[tenant.value] = "Metalúrgica Exemplo"
        asTenant { mailer.send(AnalystInvitation(UUID.randomUUID(), to, token, Instant.parse("2026-12-17T10:00:00Z"))) }

        val message = awaitMailpitMessageTo(to)
        assertThat(message.subject).isEqualTo("Convite para a equipa de Metalúrgica Exemplo na aLinha")
        assertThat(message.html).contains("""href="https://alinha.test/onboarding/invitation#$token"""")
        assertThat(message.html).contains("válido até 17/12/2026").contains("lang=\"pt-PT\"")
        // Only the invited address gets it: exactly one recipient, no copies.
        assertThat(message.recipients).containsExactly(to)
        assertThat(message.cc).isEmpty()
        assertThat(message.bcc).isEmpty()
        assertThat(message.subject).doesNotContain(token)

        // The token is in the delivered message only: not in the outbox row, the audit trail, the events nor the logs.
        val row = jdbc.queryForList("select cast(t as text) from notifications.email_delivery t", String::class.java).joinToString()
        val audit = jdbc.queryForList("select cast(details as text) from audit.audit_event", String::class.java).joinToString()
        val events = jdbc.queryForList("select cast(serialized_event as text) from public.event_publication", String::class.java).joinToString()
        assertThat(row).contains(to) // the whole table is scanned, so the row is really there
        assertThat(row + audit + events + output.all).doesNotContain(token)
    }

    @Test
    fun `an organization name with line breaks still gets the invitation sent`() {
        organizations.names[tenant.value] = "Metalúrgica\nExemplo " + "x".repeat(300)
        val to = "quebra-${UUID.randomUUID()}@empresa.test"
        asTenant { mailer.send(AnalystInvitation(UUID.randomUUID(), to, "tok", Instant.now().plusSeconds(3600))) }
        assertThat(awaitMailpitMessageTo(to).subject).startsWith("Convite para a equipa de Metalúrgica Exemplo")
    }
}

@SpringBootConfiguration
@EnableAutoConfiguration
@AutoConfigurationPackage(basePackages = ["pt.alinha.core", "pt.alinha.notifications"])
@Import(
    JwtTenantContext::class, HibernateTenantResolver::class, ScopedCorrelationContext::class,
    AuditActor::class, JpaAuditTrail::class,
    AsyncConfig::class, EmailTemplates::class, OutboxEmailService::class, EmailSender::class, EmailSecrets::class,
    AnalystInvitationEmails::class,
)
class AnalystInvitationTestApplication {
    @Bean fun organizationApi(tenants: TenantContext) = FakeOrganizationApi(tenants)
}
