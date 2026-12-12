package pt.alinha.notifications.internal

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Duration
import java.util.UUID

class EmailSecretsTest {
    @BeforeEach
    fun begin() = TransactionSynchronizationManager.initSynchronization()

    @AfterEach
    fun end() = TransactionSynchronizationManager.clear()

    @Test
    fun `take returns what hold stored and only once`() {
        val secrets = EmailSecrets(Duration.ofHours(1))
        val id = UUID.randomUUID()
        secrets.hold(id, mapOf("link" to "x"))
        assertEquals(mapOf("link" to "x"), secrets.take(id))
        assertEquals(null, secrets.take(id))
    }

    @Test
    fun `a new hold drops entries older than the ttl`() {
        val secrets = EmailSecrets(Duration.ZERO)
        val old = UUID.randomUUID()
        secrets.hold(old, mapOf("link" to "x"))
        Thread.sleep(5)
        secrets.hold(UUID.randomUUID(), mapOf("link" to "y"))
        assertEquals(null, secrets.take(old))
    }

    @Test
    fun `hold without an active transaction synchronization fails`() {
        TransactionSynchronizationManager.clear()
        assertThrows<IllegalStateException> { EmailSecrets(Duration.ofHours(1)).hold(UUID.randomUUID(), mapOf("a" to "b")) }
    }
}
