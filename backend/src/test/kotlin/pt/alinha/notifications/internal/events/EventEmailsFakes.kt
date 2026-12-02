package pt.alinha.notifications.internal.events

import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.IssuedInvitation
import pt.alinha.core.tenant.PendingInvitation
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantMember
import pt.alinha.core.tenant.TenantMembership
import pt.alinha.organization.api.AddressView
import pt.alinha.organization.api.ContactsView
import pt.alinha.organization.api.OrganizationApi
import pt.alinha.organization.api.OrganizationProfileView
import pt.alinha.organization.api.PermanentContactView
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Answers for the current tenant only, as the core does: the tenant comes from [TenantContext], never the caller. */
class FakeConsultantContacts(private val tenants: TenantContext) : ConsultantContacts {
    val byTenant: MutableMap<UUID, Map<String, String>> = ConcurrentHashMap()

    override fun consultantEmails(): Map<String, String> = byTenant[tenants.current().value].orEmpty()
}

/** Only [members] is used by the e-mails; the rest belongs to the organization plugin's endpoints. */
class FakeTenantMembership(private val tenants: TenantContext) : TenantMembership {
    val byTenant: MutableMap<UUID, List<TenantMember>> = ConcurrentHashMap()

    override fun members(): List<TenantMember> = byTenant[tenants.current().value].orEmpty()

    override fun invite(email: String): IssuedInvitation = throw UnsupportedOperationException()
    override fun pendingInvitations(): List<PendingInvitation> = throw UnsupportedOperationException()
    override fun revokeInvitation(invitationId: UUID) = throw UnsupportedOperationException()
    override fun acceptForCurrentUser(token: String): TenantId = throw UnsupportedOperationException()
    override fun removeAnalyst(subject: String) = throw UnsupportedOperationException()

    companion object {
        fun member(subject: String, email: String?, role: String) = TenantMember(subject, email, null, role)
    }
}

class FakeOrganizationApi(private val tenants: TenantContext) : OrganizationApi {
    val names: MutableMap<UUID, String> = ConcurrentHashMap()

    override fun currentProfile(): OrganizationProfileView? = names[tenants.current().value]?.let { name ->
        val now = Instant.now()
        OrganizationProfileView(
            id = UUID.randomUUID(), version = 0, name = name, nif = "500000000", cae = "25110", sector = "industria",
            subsector = null, sectorAnnex = "II", services = "Metalomecânica", employees = 60, turnover = 12_000_000,
            address = AddressView("Rua A, 1", "3800-000", "Aveiro"), contacts = ContactsView("234000000", "geral@empresa.test"),
            permanentContact = PermanentContactView("Ana", "910000000"), domain = null, registeredAt = now, updatedAt = now,
        )
    }
}
