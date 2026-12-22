package com.shifa.payments

import com.shifa.ApplicationContextTest
import com.shifa.payments.application.PaymentService
import com.shifa.payments.domain.PaymentLineSource.ONLINE
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.LineOrder
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * BE-R5 rule 14a: the two gateway close paths decide under the visit lock and the payment row lock, so a failure
 * never writes over a success that committed in between, and a recorded failure is not rewritten to "expired".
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
class PaymentClosePathIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var em: EntityManager
    @Autowired lateinit var payments: PaymentService
    @Autowired lateinit var ledger: PaymentLedgerJdbc

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()
    }

    private val fx by lazy { PaymentLedgerFixtures(jdbc) }

    private fun rolledBack(block: () -> Unit) = TransactionTemplate(tx).executeWithoutResult { status ->
        status.setRollbackOnly()
        block()
    }

    /** A visit waiting for its online payment, and its open checkout. Returns (visit, payment id, external reference). */
    private fun openCheckout(gateway: String = "STRIPE"): Triple<Long, Long, String> {
        val v = fx.visit()
        jdbc.update("UPDATE appointments SET status = 'PENDING_PAYMENT', payment_status = 'PENDING', refund_required = FALSE WHERE id = ?", v)
        val p = fx.onlinePayment(fx.seedClinicId(), v, 100_000, status = "PENDING", gateway = gateway)
        return Triple(v, p, jdbc.queryForObject("SELECT external_ref FROM payments WHERE id = ?", String::class.java, p)!!)
    }

    private fun row(p: Long): Map<String, Any?> = jdbc.queryForMap("SELECT status, failure_reason FROM payments WHERE id = ?", p)
    private fun visitPaymentStatus(v: Long): String =
        jdbc.queryForObject("SELECT payment_status FROM appointments WHERE id = ?", String::class.java, v)!!

    private fun lineStatus(p: Long): PaymentLineStatus? =
        ledger.lines(LineFilter().number(fx.numberOf(ONLINE, p)), LineOrder.PAID_AT, true, 1, 0).singleOrNull()?.status

    /** Sessions of this database that wait for the visit's row lock (thread B in `mayClose`). */
    private fun waitingLocks(): Int = jdbc.queryForObject(
        """SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'
               AND query ILIKE '%from appointments%for %'""",
        Int::class.java,
    )!!

    /**
     * Thread A marks the checkout paid and holds its transaction open; thread B closes the same checkout (it read the
     * row as PENDING before A committed) and must wait for the visit lock. Then A commits.
     */
    private fun successRacesClose(gateway: String, close: (String) -> Unit) {
        val (v, p, externalRef) = openCheckout(gateway)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val paidFlushed = CountDownLatch(1)
            val release = CountDownLatch(1)
            val a = pool.submit {
                TransactionTemplate(tx).executeWithoutResult {
                    payments.markPaymentPaidByExternalRef(externalRef)
                    em.flush()
                    paidFlushed.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
            assertTrue(paidFlushed.await(10, TimeUnit.SECONDS))
            val b = pool.submit { close(externalRef) }
            val deadline = System.currentTimeMillis() + 5_000
            while (waitingLocks() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(1, waitingLocks(), "the close waits for the visit lock thread A holds")
            release.countDown()
            a.get(30, TimeUnit.SECONDS)
            b.get(30, TimeUnit.SECONDS)

            assertEquals("PAID", row(p)["status"])
            assertNull(row(p)["failure_reason"])
            assertEquals("PAID", visitPaymentStatus(v))
        } finally {
            pool.shutdownNow()
            jdbc.update("DELETE FROM notifications WHERE appointment_id = ?", v)
            jdbc.update("DELETE FROM payments WHERE id = ?", p)
            jdbc.update("DELETE FROM appointments WHERE id = ?", v)
        }
    }

    @Test
    fun `a failure that read the payment before a success committed leaves it PAID`() {
        successRacesClose("STRIPE") { payments.markConsultationCheckoutClosed(it, null, expired = false) }
        successRacesClose("CLICK") { payments.markConsultationPaymentCancelledFromClick(it, "-5017 insufficient funds") }
    }

    @Test
    fun `a Stripe failure followed by session expired stays FAILED`() = rolledBack {
        val (_, p, externalRef) = openCheckout()
        payments.markConsultationCheckoutClosed(externalRef, null, expired = false)
        em.flush()
        payments.markConsultationCheckoutClosed(externalRef, "cs_test_session", expired = true)
        em.flush()
        assertEquals(mapOf("status" to "FAILED", "failure_reason" to "Payment failed"), row(p))
        assertEquals(PaymentLineStatus.FAILED, lineStatus(p))
    }

    @Test
    fun `session expired alone is still an abandoned checkout`() = rolledBack {
        val (_, p, externalRef) = openCheckout()
        payments.markConsultationCheckoutClosed(externalRef, null, expired = true)
        em.flush()
        assertEquals(mapOf("status" to "CANCELLED", "failure_reason" to "Checkout expired"), row(p))
        assertNull(lineStatus(p), "hidden")
    }

    @Test
    fun `a close callback for a paid payment changes nothing`() = rolledBack {
        for (gateway in listOf("STRIPE", "CLICK")) {
            val (v, p, externalRef) = openCheckout(gateway)
            payments.markPaymentPaidByExternalRef(externalRef)
            em.flush()
            payments.markConsultationCheckoutClosed(externalRef, null, expired = false)
            payments.markConsultationCheckoutClosed(externalRef, null, expired = true)
            payments.markConsultationPaymentCancelledFromClick(externalRef, "-9 late error")
            em.flush()
            assertEquals("PAID", row(p)["status"], gateway)
            assertNull(row(p)["failure_reason"], gateway)
            assertEquals("PAID", visitPaymentStatus(v), gateway)
        }
    }
}
