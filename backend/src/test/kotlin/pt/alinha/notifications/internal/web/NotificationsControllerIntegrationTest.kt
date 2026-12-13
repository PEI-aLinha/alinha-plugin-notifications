package pt.alinha.notifications.internal.web

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.postgresql.PostgreSQLContainer
import pt.alinha.core.access.internal.AccessWebConfig
import pt.alinha.core.access.internal.RequiresPermissionInterceptor
import pt.alinha.core.access.internal.RolePermissionRegistry
import pt.alinha.core.access.internal.SecurityConfig
import pt.alinha.core.audit.internal.AuditActor
import pt.alinha.core.audit.internal.JpaAuditTrail
import pt.alinha.core.registry.PluginRegistry
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.AssignedTenantReader
import pt.alinha.core.tenant.internal.CorrelationIdFilter
import pt.alinha.core.tenant.internal.HibernateTenantResolver
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.ScopedCorrelationContext
import pt.alinha.core.tenant.internal.TenantResolutionInterceptor
import pt.alinha.core.tenant.internal.TenantWebConfig
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.internal.AssistantActions
import pt.alinha.notifications.internal.assistant.NotificationAssistantActions
import pt.alinha.notifications.NotificationsPlugin
import pt.alinha.notifications.internal.assistant.ListMyNotificationsTool
import pt.alinha.notifications.internal.inapp.InAppNotifications
import pt.alinha.notifications.internal.inapp.NewNotification
import pt.alinha.notifications.internal.inapp.NotificationKind
import pt.alinha.notifications.internal.inapp.NotificationRepository
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

private const val NOTIFICATIONS = "/api/notifications"

/**
 * notifications#4: each person lists and marks only their own notices, inside the organization of their token; a
 * consultant also reads theirs across the organizations of their token (ADR 0006).
 */
@SpringBootTest(classes = [NotificationsWebTestApplication::class])
@AutoConfigureMockMvc
class NotificationsControllerIntegrationTest {
    companion object {
        private val postgres: PostgreSQLContainer = PostgreSQLContainer("postgres:17").apply { start() }

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
            registry.add("spring.jpa.open-in-view") { "false" }
            registry.add("spring.flyway.locations") { "classpath:db/migration/core,classpath:db/migration/notifications" }
            registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri") { "https://keycloak.test/realms/alinha" }
            registry.add("spring.security.oauth2.resourceserver.jwt.audiences") { "alinha-api" }
        }
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var inApp: InAppNotifications
    @Autowired private lateinit var repository: NotificationRepository
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var tool: ListMyNotificationsTool

    private val tenant = TenantId(UUID.randomUUID())
    private val rui = "rui-" + UUID.randomUUID()
    private val ana = "ana-" + UUID.randomUUID()

    /** On another thread: MockMvc leaves its request bound to the test thread, and runAs refuses inside a request. */
    private fun <T : Any> asTenant(tenantId: TenantId = tenant, block: () -> T): T =
        try {
            CompletableFuture.supplyAsync { tenants.runAs(tenantId) { tx.execute { block() }!! } }.join()
        } catch (e: CompletionException) {
            throw e.cause ?: e
        }

    private fun notify(recipient: String, title: String, tenantId: TenantId = tenant) = asTenant(tenantId) {
        inApp.notify(
            NewNotification(recipient, NotificationKind.TASK, title, "Registo de ativos.", "/org/${tenantId.value}/assets", true, "k-$title"),
        )
        repository.findByRecipientOrderByCreatedAtDescIdDesc(recipient, org.springframework.data.domain.PageRequest.of(0, 1))
            .content.single().id
    }

    private fun bearer(role: String, sub: String, tenantIds: List<TenantId> = listOf(tenant)) =
        "Bearer $role.$sub.${tenantIds.joinToString("~") { it.value.toString() }}"

    private fun titles(body: String, path: String = "items"): List<String> {
        val tree = JsonMapper().readTree(body)
        val items = if (path.isEmpty()) tree else tree.get(path)
        return (0 until items.size()).map { items.get(it).get("title").asString() }
    }

    private fun unread(sub: String, role: String = "analyst"): Int {
        val body = mvc.get("$NOTIFICATIONS/unread-count") { header("Authorization", bearer(role, sub)) }
            .andExpect { status { isOk() } }.andReturn().response.contentAsString
        return JsonMapper().readTree(body).get("unread").asInt()
    }

    @Test
    fun `a person lists only their own notices, newest first`() {
        // Arrange
        notify(rui, "Pedido a si: primeira")
        notify(rui, "Pedido a si: segunda")
        notify(ana, "Plano de ação e riscos validados")
        notify(rui, "Noutra organização", TenantId(UUID.randomUUID()))

        // Act
        val body = mvc.get(NOTIFICATIONS) { header("Authorization", bearer("analyst", rui)) }
            .andExpect {
                status { isOk() }
                jsonPath("$.total") { value(2) }
                jsonPath("$.items[0].read") { value(false) }
                jsonPath("$.items[0].kind") { value("task") }
                jsonPath("$.items[0].organizationId") { value(tenant.value.toString()) }
            }.andReturn().response.contentAsString

        // Assert
        assertThat(titles(body)).containsExactly("Pedido a si: segunda", "Pedido a si: primeira")
    }

    @Test
    fun `marking a notice as read lowers the unread count, and is audited`() {
        val id = notify(rui, "Pedido a si: ler")
        notify(rui, "Pedido a si: outra")
        assertThat(unread(rui)).isEqualTo(2)

        mvc.post("$NOTIFICATIONS/$id/read") { header("Authorization", bearer("analyst", rui)) }
            .andExpect { status { isNoContent() } }
        mvc.post("$NOTIFICATIONS/$id/read") { header("Authorization", bearer("analyst", rui)) }
            .andExpect { status { isNoContent() } }

        assertThat(unread(rui)).isEqualTo(1)
        val audited = jdbc.queryForObject(
            "select count(*) from audit.audit_event where tenant_id = ? and action = 'notification.read'", Int::class.java,
            tenant.value,
        )
        assertThat(audited).isEqualTo(1)
    }

    @Test
    fun `nobody can mark someone else's notice`() {
        val id = notify(ana, "Plano de ação e riscos validados")

        mvc.post("$NOTIFICATIONS/$id/read") { header("Authorization", bearer("analyst", rui)) }
            .andExpect { status { isNotFound() } }

        assertThat(unread(ana, "responsible")).isEqualTo(1)
    }

    @Test
    fun `marking all as read clears only the caller's`() {
        notify(rui, "Pedido a si: a")
        notify(rui, "Pedido a si: b")
        notify(ana, "Plano de ação e riscos validados")

        mvc.post("$NOTIFICATIONS/read-all") { header("Authorization", bearer("analyst", rui)) }
            .andExpect { status { isNoContent() } }

        assertThat(unread(rui)).isZero()
        assertThat(unread(ana, "responsible")).isEqualTo(1)
    }

    @Test
    fun `a consultant marking all as read in one client leaves another client's unread`() {
        // Arrange
        val marta = "marta-" + UUID.randomUUID()
        val second = TenantId(UUID.randomUUID())
        val both = listOf(tenant, second)
        notify(marta, "Primeira submeteu a avaliação")
        val other = notify(marta, "Segunda submeteu a avaliação", second)

        // Act
        mvc.post("$NOTIFICATIONS/read-all") {
            header("Authorization", bearer("consultant", marta, both))
            header("X-Alinha-Tenant", tenant.value.toString())
        }.andExpect { status { isNoContent() } }
        mvc.post("$NOTIFICATIONS/$other/read") {
            header("Authorization", bearer("consultant", marta, both))
            header("X-Alinha-Tenant", tenant.value.toString())
        }.andExpect { status { isNotFound() } }

        // Assert
        val count = mvc.get("$NOTIFICATIONS/portfolio/unread-count") { header("Authorization", bearer("consultant", marta, both)) }
            .andExpect { status { isOk() } }.andReturn().response.contentAsString
        assertThat(JsonMapper().readTree(count).get("unread").asInt()).isEqualTo(1)
        assertThat(asTenant(second) { repository.countByRecipientAndReadAtIsNull(marta) }).isEqualTo(1)
    }

    @Test
    fun `a page far past the last one is an empty page, not an error`() {
        notify(rui, "Pedido a si: única")

        mvc.get("$NOTIFICATIONS?page=${Int.MAX_VALUE}&pageSize=100") { header("Authorization", bearer("analyst", rui)) }
            .andExpect {
                status { isOk() }
                jsonPath("$.items.length()") { value(0) }
                jsonPath("$.total") { value(1) }
            }
    }

    @Test
    fun `a link that leaves the app is not stored`() {
        listOf("https://evil.example", "//evil.example", "javascript:alert(1)", "/org/x/" + "a".repeat(600)).forEachIndexed { i, link ->
            asTenant {
                inApp.notify(NewNotification(rui, NotificationKind.TASK, "Externa $i", "Corpo.", link, false, "ext-$i"))
            }
        }

        val body = mvc.get(NOTIFICATIONS) { header("Authorization", bearer("analyst", rui)) }
            .andExpect { status { isOk() } }.andReturn().response.contentAsString

        val items = JsonMapper().readTree(body).get("items")
        assertThat(items.size()).isEqualTo(4)
        assertThat((0 until items.size()).map { items.get(it).get("link").isNull }).containsOnly(true)
    }

    @Test
    fun `a consultant reads their notices across the organizations of their token only`() {
        val marta = "marta-" + UUID.randomUUID()
        val second = TenantId(UUID.randomUUID())
        val notAssigned = TenantId(UUID.randomUUID())
        notify(marta, "Primeira submeteu a avaliação")
        notify(marta, "Segunda submeteu a avaliação", second)
        notify(marta, "Sem acesso", notAssigned)

        val body = mvc.get("$NOTIFICATIONS/portfolio") { header("Authorization", bearer("consultant", marta, listOf(tenant, second))) }
            .andExpect { status { isOk() } }.andReturn().response.contentAsString
        val count = mvc.get("$NOTIFICATIONS/portfolio/unread-count") {
            header("Authorization", bearer("consultant", marta, listOf(tenant, second)))
        }.andExpect { status { isOk() } }.andReturn().response.contentAsString

        assertThat(titles(body, path = "")).containsExactly("Segunda submeteu a avaliação", "Primeira submeteu a avaliação")
        assertThat(JsonMapper().readTree(count).get("unread").asInt()).isEqualTo(2)
    }

    @Test
    fun `a person with no organization cannot read notices`() {
        mvc.get(NOTIFICATIONS) { header("Authorization", "Bearer registrant.${UUID.randomUUID()}") }
            .andExpect { status { isForbidden() } }
    }

    private fun caller(sub: String?, tenantId: TenantId = tenant, vararg granted: String) =
        AssistantCaller(
            tenantId,
            object : Permissions {
                override fun has(resource: String, action: String) = "$resource:$action" in granted
            },
            sub,
        )

    private fun listed(sub: String?, args: Map<String, Any?> = emptyMap(), requestTenant: TenantId = tenant, callerTenant: TenantId = tenant,
                       granted: Array<String> = arrayOf("notification:read")) =
        asTenant(requestTenant) { java.util.Optional.ofNullable((tool as AssistantTool).call(caller(sub, callerTenant, *granted), args)?.facts) }.orElse(null)

    private fun List<pt.alinha.core.aigateway.AssistantFact>?.text() = orEmpty().joinToString("\n") { "${it.label}: ${it.value}" }

    @Test
    fun `list_my_notifications gives only the caller's own notices, unread first, by kind and date and never title, body or link`() {
        // Arrange
        val read = notify(rui, "Pedido a si: SEGREDO-lido")
        notify(rui, "Pedido a si: SEGREDO-novo")
        notify(ana, "Plano de ação e riscos validados")
        asTenant { repository.markRead(read, rui, tenant.value, java.time.Instant.now()) }

        // Act
        val facts = listed(rui)

        // Assert
        assertThat(facts!!.first().value).isEqualTo("2 (1 por ler)")
        assertThat(facts.drop(1)).hasSize(2)
        assertThat(facts[1].value).startsWith("por ler")
        assertThat(facts[2].value).startsWith("lida").doesNotContain("id=")
        assertThat(facts.text()).contains("Tarefa").doesNotContain("SEGREDO").doesNotContain("/org/").doesNotContain("Registo de ativos")
    }

    @Test
    fun `list_my_notifications filters by status and keeps to the limit`() {
        val read = notify(rui, "Pedido a si: a")
        notify(rui, "Pedido a si: b")
        notify(rui, "Pedido a si: c")
        asTenant { repository.markRead(read, rui, tenant.value, java.time.Instant.now()) }

        assertThat(listed(rui, mapOf("status" to "unread"))!!.drop(1)).hasSize(2)
        assertThat(listed(rui, mapOf("status" to "read"))!!.drop(1)).hasSize(1)
        assertThat(listed(rui, mapOf("limit" to 1))!!.drop(1)).hasSize(1)
    }

    @Test
    fun `list_my_notifications is null without permission, without a person, for another organization and with no notices`() {
        notify(rui, "Pedido a si: x")
        val other = TenantId(UUID.randomUUID())

        assertThat(listed(rui, granted = emptyArray())).isNull()
        assertThat(listed(null)).isNull()
        assertThat(listed(rui, requestTenant = other, callerTenant = tenant)).isNull()
        assertThat(listed(rui, requestTenant = other, callerTenant = other)).isNull()
        assertThat(listed("nobody-" + UUID.randomUUID())).isNull()
    }

    @Test
    fun `list_my_notifications is offered with notification read`() {
        assertThat(tool.spec.permission.resource).isEqualTo("notification")
        assertThat(tool.spec.permission.action).isEqualTo("read")
        assertThat(tool.spec.name).isEqualTo("list_my_notifications")
    }
    private fun listedResult(sub: String, args: Map<String, Any?> = emptyMap()) =
        asTenant { java.util.Optional.ofNullable((tool as AssistantTool).call(caller(sub, tenant, "notification:read"), args)) }.orElse(null)

    @Test
    fun `list_my_notifications names only the unread ones as records, by kind and date, with no text`() {
        val read = notify(rui, "Pedido a si: SEGREDO-lido")
        val unread = notify(rui, "Pedido a si: SEGREDO-novo")
        notify(ana, "Plano de ação e riscos validados")
        asTenant { repository.markRead(read, rui, tenant.value, java.time.Instant.now()) }

        val entities = listedResult(rui)!!.entities

        assertThat(entities).hasSize(1)
        assertThat(entities.single().type).isEqualTo("notification")
        assertThat(entities.single().id).isEqualTo(unread.toString())
        assertThat(listedResult(rui)!!.facts.single { it.value.startsWith("por ler") }.value).endsWith("id=$unread")
        assertThat(entities.single().label).startsWith("Tarefa de ").doesNotContain("SEGREDO")
        assertThat(listedResult(rui, mapOf("status" to "read"))!!.entities).isEmpty()
    }

    @Test
    fun `a mark-notification-read card needs a notice the tool showed and its endpoint marks only the caller's own`() {
        val mine = notify(rui, "Pedido a si: ler")
        val others = notify(ana, "Plano de ação e riscos validados")
        val permissions = object : Permissions {
            override fun has(resource: String, action: String) = resource == "notification"
        }
        val actions = AssistantActions(listOf(NotificationAssistantActions()), permissions)
        fun propose(id: UUID, shown: List<pt.alinha.core.aigateway.AssistantEntity>) = actions.validate(
            listOf(mapOf("actionId" to "mark-notification-read", "params" to mapOf("id" to id.toString()))),
            listOf("mark-notification-read"), shown,
        )
        val shown = listedResult(rui)!!.entities

        assertThat(propose(others, shown)).isEmpty()
        assertThat(propose(mine, emptyList())).isEmpty()
        val card = propose(mine, shown).single()
        assertThat(card.summary).startsWith("Marcar a notificação «Tarefa de ").endsWith("» como lida.")
        assertThat(card.request!!.method to card.request!!.path).isEqualTo("POST" to "/notifications/$mine/read")
        mvc.post("/api" + card.request!!.path) { header("Authorization", bearer("analyst", rui)) }.andExpect { status { isNoContent() } }
        assertThat(unread(rui)).isEqualTo(0)
        mvc.post("/api" + propose(mine, shown).single().request!!.path) { header("Authorization", bearer("analyst", ana)) }
            .andExpect { status { isNotFound() } }
        assertThat(unread(ana, "responsible")).isEqualTo(1)
    }
}

@SpringBootConfiguration
@EnableAutoConfiguration
@EntityScan(basePackages = ["pt.alinha.notifications", "pt.alinha.core.audit"])
@EnableJpaRepositories(basePackageClasses = [NotificationRepository::class])
@Import(
    SecurityConfig::class, AccessWebConfig::class, RequiresPermissionInterceptor::class,
    RolePermissionRegistry::class, PluginRegistry::class,
    TenantWebConfig::class, TenantResolutionInterceptor::class, JwtTenantContext::class, AssignedTenantReader::class,
    HibernateTenantResolver::class, CorrelationIdFilter::class, ScopedCorrelationContext::class, AuditActor::class, JpaAuditTrail::class,
    NotificationsPlugin::class, InAppNotifications::class, NotificationsController::class, ListMyNotificationsTool::class,
)
class NotificationsWebTestApplication {
    /** `role.sub.tenant[~tenant…]` (a Bearer token takes no comma): a consultant gets the `tenants` claim, anyone else `tenant_id`. */
    @Bean
    @Primary
    fun testJwtDecoder(): JwtDecoder = JwtDecoder { token ->
        val (role, sub, tenant) = (token.split(".") + listOf("", "")).take(3)
        val builder = Jwt.withTokenValue(token).header("alg", "none").subject(sub).claim("email_verified", true)
            .claim("email", "$sub@empresa.pt")
            .claim("realm_access", mapOf("roles" to listOf(role)))
        when {
            tenant.isEmpty() -> Unit
            role == "consultant" -> builder.claim("tenants", tenant.split("~"))
            else -> builder.claim("tenant_id", tenant)
        }
        builder.build()
    }
}
