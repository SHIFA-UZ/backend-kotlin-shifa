package com.shifa.payments

import com.shifa.ApplicationContextTest
import com.shifa.payments.domain.PaymentLineSource.LEDGER
import com.shifa.payments.domain.PaymentLineSource.ONLINE
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.LineOrder
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.NestedExceptionUtils
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * BE-R2: the database cap on `payment_refunds` (trigger `trg_payment_refunds_cap`, V146). Rolled back, except the
 * concurrency test. A refused insert runs in a savepoint ([refused]) so the test can go on.
 */
@SpringBootTest(
    properties = [
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "logging.file.name=build/shifa-backend-test.log",
        "app.dev-seed=true",
        "app.dev-seed-admin-emails=seed.admin@shifa.dev, Seed.Admin2@shifa.dev",
    ],
)
class PaymentRefundCapIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var ledger: PaymentLedgerJdbc

    private val fx by lazy { PaymentLedgerFixtures(jdbc) }

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()
    }

    private fun rolledBack(block: () -> Unit) = TransactionTemplate(tx).executeWithoutResult { status ->
        status.setRollbackOnly()
        block()
    }

    /**
     * Runs [block] in a savepoint (SQL: the JPA transaction manager has no nested transactions), expects the database to
     * refuse it, rolls back to the savepoint and returns the most specific cause's message.
     */
    private fun refused(block: () -> Unit): String {
        jdbc.execute("SAVEPOINT refused")
        val e = assertThrows<DataAccessException> { block() }
        jdbc.execute("ROLLBACK TO SAVEPOINT refused")
        return NestedExceptionUtils.getMostSpecificCause(e).message.orEmpty()
    }

    private fun seedClinic(): Long = fx.seedClinicId()
    private fun user(): Long = fx.userId("seed.doctor1@shifa.dev")
    private fun visit(): Long = fx.visit()
    private fun patientOf(visitId: Long): Long = fx.patientOf(visitId)
    private fun paid(): Long = fx.onlinePayment(seedClinic(), visit(), 10_000)
    private fun settled(): Long = fx.settlement(seedClinic(), visit(), 10_000)

    private fun insert(online: Long?, ledgerId: Long?, amount: Long, key: String = UUID.randomUUID().toString()) {
        jdbc.update(
            """INSERT INTO payment_refunds (online_payment_id, ledger_payment_id, amount_minor, currency, refunded_by_user_id, idempotency_key)
               VALUES (?, ?, ?, 'UZS', ?, ?)""",
            online, ledgerId, amount, user(), key,
        )
    }

    @Test
    fun `a refund above the remainder is rejected by the database`() = rolledBack {
        val id = paid()
        fx.refund(ONLINE, id, 4_000, user())
        assertTrue("payment_refunds_cap" in refused { fx.refund(ONLINE, id, 6_001, user()) })
        assertTrue("payment_refunds_cap" in refused { fx.refund(ONLINE, id, Long.MAX_VALUE, user()) }) // no BIGINT overflow
    }

    @Test
    fun `repeated refunds up to the amount are accepted, one more unit is rejected`() = rolledBack {
        val id = settled()
        repeat(4) { fx.refund(LEDGER, id, 2_500, user()) }
        assertTrue("payment_refunds_cap" in refused { fx.refund(LEDGER, id, 1, user()) })
        assertEquals(4L, jdbc.queryForObject("SELECT count(*) FROM payment_refunds WHERE ledger_payment_id = ?", Long::class.java, id))
    }

    @Test
    fun `REQUESTED and IN_TRANSIT rows count against the cap, FAILED rows do not`() = rolledBack {
        val id = paid()
        fx.refund(ONLINE, id, 3_000, user(), status = "REQUESTED")
        fx.refund(ONLINE, id, 3_000, user(), status = "IN_TRANSIT")
        fx.refund(ONLINE, id, 4_000, user(), status = "FAILED")
        fx.refund(ONLINE, id, 4_000, user())
        assertTrue("payment_refunds_cap" in refused { fx.refund(ONLINE, id, 1, user()) })
    }

    @Test
    fun `a row inserted as FAILED above the remainder is accepted and changes no figure`() = rolledBack {
        val id = settled()
        fx.refund(LEDGER, id, 4_000, user())
        fun line() = ledger.lines(LineFilter().clinic(seedClinic()), LineOrder.PAID_AT, true, 100, 0).single { it.sourceId == id && it.source == LEDGER }
        val before = line()
        fx.refund(LEDGER, id, 50_000, user(), status = "FAILED")
        val after = line()
        assertEquals(4_000L, after.refundedMinor)
        assertEquals(PaymentLineStatus.PARTIALLY_REFUNDED, after.status)
        assertEquals(before, after)
    }

    @Test
    fun `a FAILED row in another currency or against a parent that is not refundable is still rejected`() = rolledBack {
        val id = paid()
        assertTrue("payment_refunds_currency" in refused { fx.refund(ONLINE, id, 1, user(), status = "FAILED", currency = "USD") })
        val desk = fx.deskPlanPayment(seedClinic(), patientOf(visit()), 10_000)
        assertTrue("payment_refunds_parent" in refused { fx.refund(LEDGER, desk, 1, user(), status = "FAILED") })
    }

    @Test
    fun `a refund in another currency is rejected`() = rolledBack {
        val id = settled()
        assertTrue("payment_refunds_currency" in refused { fx.refund(LEDGER, id, 1, user(), currency = "USD") })
    }

    @Test
    fun `a refund of an unpaid online payment is rejected`() = rolledBack {
        for (status in listOf("PENDING", "FAILED", "CANCELLED", "REFUNDED")) {
            val id = fx.onlinePayment(seedClinic(), visit(), 10_000, status = status)
            assertTrue("payment_refunds_parent" in refused { fx.refund(ONLINE, id, 1, user()) }, status)
        }
    }

    @Test
    fun `a refund of a ledger mirror is rejected`() = rolledBack {
        val (online, mirror) = fx.mirrorPair(seedClinic(), patientOf(visit()), 10_000)
        assertTrue("payment_refunds_parent" in refused { fx.refund(LEDGER, mirror, 1, user()) })
        assertTrue("payment_refunds_parent" in refused { fx.refund(ONLINE, online, 1, user()) })
    }

    @Test
    fun `a refund of an ordinary desk plan payment is rejected`() = rolledBack {
        val desk = fx.deskPlanPayment(seedClinic(), patientOf(visit()), 10_000)
        assertTrue("payment_refunds_parent" in refused { fx.refund(LEDGER, desk, 1, user()) })
    }

    @Test
    fun `a refund of a WAIVED row is rejected`() = rolledBack {
        val waived = fx.deskPlanPayment(seedClinic(), patientOf(visit()), 10_000, method = "WAIVED")
        assertTrue("payment_refunds_parent" in refused { fx.refund(LEDGER, waived, 1, user()) })
    }

    @Test
    fun `a refund with no parent is rejected`() = rolledBack {
        // The BEFORE INSERT trigger runs before the CHECK constraints.
        assertTrue("payment_refunds_parent" in refused { insert(null, null, 1) })
    }

    @Test
    fun `a refund with both parents is rejected`() = rolledBack {
        val online = paid()
        val desk = settled()
        // The trigger takes the online branch and passes; the CHECK constraint then refuses the row.
        assertTrue("payment_refunds_one_parent" in refused { insert(online, desk, 1) })
    }

    @Test
    fun `the same user and key cannot insert twice`() = rolledBack {
        val id = paid()
        insert(id, null, 1, key = "same-key-123")
        assertTrue("ux_payment_refunds_actor_key" in refused { insert(id, null, 1, key = "same-key-123") })
    }

    @Test
    fun `two concurrent refunds cannot exceed the amount`() {
        val committed = TransactionTemplate(tx)
        val payment = requireNotNull(committed.execute { fx.onlinePayment(null, null, 100) })
        val by = user()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val firstInserted = CountDownLatch(1)
            var firstPid = 0
            val release = CountDownLatch(1)
            // First refund: inserted (the trigger holds the payment row lock), not yet committed.
            val first = pool.submit {
                committed.executeWithoutResult {
                    fx.refund(ONLINE, payment, 60, by)
                    firstPid = jdbc.queryForObject("SELECT pg_backend_pid()", Int::class.java)!!
                    firstInserted.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }
            assertTrue(firstInserted.await(30, TimeUnit.SECONDS))
            val second = pool.submit<String> {
                val e = runCatching { committed.executeWithoutResult { fx.refund(ONLINE, payment, 60, by) } }.exceptionOrNull()
                e?.let { NestedExceptionUtils.getMostSpecificCause(it).message }.orEmpty()
            }
            // The second insert must be blocked by the first one's session before the first commits.
            val blockedByFirst = "SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))"
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (jdbc.queryForObject(blockedByFirst, Long::class.java, firstPid)!! == 0L) {
                assertTrue(System.nanoTime() < deadline, "the second refund never waited for the payment row lock")
                Thread.sleep(20)
            }
            release.countDown()
            first.get(30, TimeUnit.SECONDS)
            assertTrue("payment_refunds_cap" in second.get(30, TimeUnit.SECONDS))
            assertEquals(listOf(60L), jdbc.queryForList("SELECT amount_minor FROM payment_refunds WHERE online_payment_id = ?", Long::class.java, payment))
        } finally {
            pool.shutdownNow()
            jdbc.update("DELETE FROM payments WHERE id = ?", payment) // the refunds go with it (ON DELETE CASCADE)
        }
    }
}
