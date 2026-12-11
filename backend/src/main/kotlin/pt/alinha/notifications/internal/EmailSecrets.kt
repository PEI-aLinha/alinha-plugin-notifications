package pt.alinha.notifications.internal

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Holds, in memory only, the secret params of queued emails (invitation links) until [EmailSender] sends them.
 * They never reach the database: the outbox row keeps a [placeholder] instead. After a restart, or after [ttl],
 * the secret is gone and the delivery fails rather than going out with the placeholder.
 */
@Component
class EmailSecrets(@Value("\${alinha.notifications.secret-ttl:PT1H}") private val ttl: Duration) {
    private class Held(val secrets: Map<String, String>, val at: Instant)

    private val held = ConcurrentHashMap<UUID, Held>()

    /** Must run inside the transaction that queues the row: a rollback forgets the secret. */
    fun hold(deliveryId: UUID, secrets: Map<String, String>) {
        check(TransactionSynchronizationManager.isSynchronizationActive()) { "Secrets can only be held inside a transaction" }
        val limit = Instant.now().minus(ttl)
        held.values.removeIf { it.at <= limit }
        held[deliveryId] = Held(secrets, Instant.now())
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCompletion(status: Int) {
                if (status == TransactionSynchronization.STATUS_ROLLED_BACK) held.remove(deliveryId)
            }
        })
    }

    /** Removes the secrets as it reads them. Null when there are none (restart, expiry, already taken). */
    fun take(deliveryId: UUID): Map<String, String>? = held.remove(deliveryId)?.secrets

    internal fun held(): Int = held.size

    companion object {
        fun placeholder(name: String) = "{{secret:$name}}"
    }
}
