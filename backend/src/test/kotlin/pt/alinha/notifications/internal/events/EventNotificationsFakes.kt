package pt.alinha.notifications.internal.events

import pt.alinha.core.identity.DisplayName
import pt.alinha.core.identity.DisplayNameKind
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.tenant.ConsultantContact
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
import pt.alinha.organization.api.TaskApi
import pt.alinha.organization.api.TaskAssignment
import pt.alinha.organization.api.TaskView
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Answers for the current tenant only, as the core does: the tenant comes from [TenantContext], never the caller. */
class FakeConsultantContacts(private val tenants: TenantContext) : ConsultantContacts {
    val byTenant: MutableMap<UUID, Map<String, String>> = ConcurrentHashMap()

    /** Emergency phones by tenant and consultant `sub` (FR34); a consultant missing here has none. */
    val phones: MutableMap<UUID, Map<String, String>> = ConcurrentHashMap()

    override fun consultantEmails(): Map<String, String> = byTenant[tenants.current().value].orEmpty()

    override fun consultants(): List<ConsultantContact> {
        val tenant = tenants.current().value
        val phones = phones[tenant].orEmpty()
        return (consultantEmails().keys + phones.keys).map { ConsultantContact(it, consultantEmails()[it], phones[it]) }
    }
}

/** Only [members] is used by the notices; the rest belongs to the organization plugin's endpoints. */
class FakeTenantMembership(private val tenants: TenantContext) : TenantMembership {
    val byTenant: MutableMap<UUID, List<TenantMember>> = ConcurrentHashMap()

    /** Tenants whose lookup fails, as when the identity provider is down. */
    val failFor: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    override fun members(): List<TenantMember> {
        val tenant = tenants.current().value
        check(tenant !in failFor) { "identity provider down" }
        return byTenant[tenant].orEmpty()
    }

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

/** The tasks of each tenant, as organization's TaskApi lists them; only [tasks] is used by the notices. */
class FakeTaskApi(private val tenants: TenantContext) : TaskApi {
    val byTenant: MutableMap<UUID, List<TaskView>> = ConcurrentHashMap()

    override fun tasks(type: String): List<TaskView> = byTenant[tenants.current().value].orEmpty().filter { it.type == type }

    override fun assign(assignment: TaskAssignment): TaskView = throw UnsupportedOperationException()
    override fun unassign(type: String, reference: String) = throw UnsupportedOperationException()
    override fun complete(type: String, reference: String) = throw UnsupportedOperationException()
    override fun remind(type: String, reference: String) = throw UnsupportedOperationException()
}

/** Names people by `sub`; anyone not in [names] is removed, as the core answers for an unrelated subject. */
class FakeUserDirectory : UserDirectory {
    val names: MutableMap<String, String> = ConcurrentHashMap()

    override fun names(subjects: Collection<String>): Map<String, DisplayName> = subjects.associateWith { subject ->
        names[subject]?.let { DisplayName(it, DisplayNameKind.PERSON) }
            ?: DisplayName("Utilizador removido", DisplayNameKind.REMOVED)
    }
}
