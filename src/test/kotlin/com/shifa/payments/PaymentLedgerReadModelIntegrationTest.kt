package com.shifa.payments

import com.shifa.ApplicationContextTest
import com.shifa.payments.domain.PaymentChannel
import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentLineSource
import com.shifa.payments.domain.PaymentLineSource.LEDGER
import com.shifa.payments.domain.PaymentLineSource.ONLINE
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.domain.PaymentLineStatus.FAILED
import com.shifa.payments.domain.PaymentLineStatus.PAID
import com.shifa.payments.domain.PaymentLineStatus.PARTIALLY_REFUNDED
import com.shifa.payments.domain.PaymentLineStatus.REFUNDED
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.LineOrder
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit.HOURS

/** BE-R2: the one definition of a payment line (`PaymentLedgerSql`) read through `PaymentLedgerJdbc`. Every test is rolled back. */
@SpringBootTest(
    properties = [
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "logging.file.name=build/shifa-backend-test.log",
        "app.dev-seed=true",
        "app.dev-seed-admin-emails=seed.admin@shifa.dev, Seed.Admin2@shifa.dev",
    ],
)
class PaymentLedgerReadModelIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var ledger: PaymentLedgerJdbc

    private val fx by lazy { PaymentLedgerFixtures(jdbc) }

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()

        val CLINIC_STATUSES = listOf(PAID, PARTIALLY_REFUNDED, REFUNDED)
    }

    /** Runs [block] in a rolled-back transaction, after asserting the seed clinic holds no payment line (a dirty database fails loudly). */
    private fun rolledBack(block: () -> Unit) {
        TransactionTemplate(tx).executeWithoutResult { status ->
            status.setRollbackOnly()
            assertEquals(emptyList<PaymentLine>(), clinicLines(), "the seed clinic must start with no payment lines")
            block()
        }
    }

    private fun seedClinic(): Long = fx.seedClinicId()
    private fun ownerUser(): Long = fx.userId("seed.doctor1@shifa.dev")
    private fun visit(serviceTitle: String? = "Consultation", start: Instant = Instant.now().minus(2, HOURS)) = fx.visit(serviceTitle, start)
    private fun patientOf(visitId: Long): Long = fx.patientOf(visitId)
    private fun otherClinic(): Long = jdbc.queryForObject("INSERT INTO clinics (name) VALUES ('BE-R2 other clinic') RETURNING id", Long::class.java)!!

    private fun clinicFilter(clinicId: Long = seedClinic()) = LineFilter().clinic(clinicId).statuses(CLINIC_STATUSES)
    private fun clinicLines(clinicId: Long = seedClinic()) = ledger.lines(clinicFilter(clinicId), LineOrder.PAID_AT, true, 100, 0)
    private fun line(source: PaymentLineSource, id: Long) = clinicLines().single { it.source == source && it.sourceId == id }

    @Test
    fun `a paid online consultation payment is one APP line`() = rolledBack {
        val v = visit()
        val id = fx.onlinePayment(seedClinic(), v, 30_000, gateway = "STRIPE")
        val l = clinicLines().single()
        assertEquals(ONLINE, l.source)
        assertEquals(id, l.sourceId)
        assertEquals(PaymentChannel.APP, l.channel)
        assertEquals("STRIPE", l.methodCode)
        assertEquals(PAID, l.status)
        assertEquals(30_000L, l.collectedMinor)
        assertEquals(v, l.appointmentId)
        assertEquals(patientOf(v), l.patientId)
        assertEquals("Shifa Dev Clinic", l.clinicName)
        assertEquals("Asia/Tashkent", l.clinicTimeZone)
        assertFalse(l.hasReceipt)
        assertEquals("PAY-${fx.numberOf(ONLINE, id)}", l.ref)
    }

    @Test
    fun `a clinic settlement row is one CLINIC line`() = rolledBack {
        val v = visit()
        val id = fx.settlement(seedClinic(), v, 50_000, method = "TRANSFER", byUserId = ownerUser(), reference = "R-1", memo = "note")
        val l = clinicLines().single()
        assertEquals(LEDGER, l.source)
        assertEquals(id, l.sourceId)
        assertEquals(PaymentChannel.CLINIC, l.channel)
        assertEquals("TRANSFER", l.methodCode)
        assertEquals(PAID, l.status)
        assertEquals(50_000L, l.amountMinor)
        assertEquals(ownerUser(), l.confirmedByUserId)
        assertTrue(l.confirmedByName != null)
        assertEquals("R-1", l.reference)
        assertEquals("note", l.note)
        assertEquals(fx.numberOf(LEDGER, id), l.number)
    }

    @Test
    fun `the clinic of a settlement is its plan's clinic`() = rolledBack {
        val other = otherClinic()
        val id = fx.settlement(other, visit(), 10_000)
        assertEquals(emptyList<PaymentLine>(), clinicLines())
        assertEquals(listOf(id), clinicLines(other).map { it.sourceId })
    }

    @Test
    fun `a settlement is read whatever the plan's status`() = rolledBack {
        val id = fx.settlement(seedClinic(), visit(), 10_000)
        val before = line(LEDGER, id)
        for (status in listOf("COMPLETED", "CANCELLED")) {
            jdbc.update("UPDATE treatment_plans SET status = ? WHERE id = (SELECT plan_id FROM treatment_plan_payments WHERE id = ?)", status, id)
            assertEquals(before, line(LEDGER, id))
        }
    }

    @Test
    fun `a numbered desk plan payment without the settlement kind is not a line`() = rolledBack {
        val id = fx.deskPlanPayment(seedClinic(), patientOf(visit()), 10_000)
        assertTrue(fx.numberOf(LEDGER, id) > 0)
        assertEquals(emptyList<PaymentLine>(), clinicLines())
    }

    @Test
    fun `every line has a PAY number, failed attempts too`() = rolledBack {
        val v = visit()
        val paid = fx.onlinePayment(seedClinic(), v, 10_000)
        val failed = fx.onlinePayment(seedClinic(), v, 10_000, status = "FAILED", failureReason = "Payment failed")
        val desk = fx.settlement(seedClinic(), visit(), 10_000)
        val all = ledger.lines(LineFilter().clinic(seedClinic()), LineOrder.REF, false, 100, 0)
        assertEquals(
            listOf(fx.numberOf(ONLINE, paid), fx.numberOf(ONLINE, failed), fx.numberOf(LEDGER, desk)).sorted(),
            all.map { it.number },
        )
        val failedLine = all.single { it.sourceId == failed && it.source == ONLINE }
        assertEquals(FAILED, failedLine.status)
        assertNull(failedLine.paidAt)
    }

    @Test
    fun `the service of a clinic line is the one chosen at the desk, else the appointment's`() = rolledBack {
        val chosen = fx.settlement(seedClinic(), visit("Booked service"), 10_000, serviceTitle = "Desk service")
        val booked = fx.settlement(seedClinic(), visit("Booked service"), 10_000)
        assertEquals("Desk service", line(LEDGER, chosen).serviceTitle)
        assertEquals("Booked service", line(LEDGER, booked).serviceTitle)
    }

    @Test
    fun `has_receipt is true only when a receipt row exists for the ledger payment`() = rolledBack {
        val with = fx.settlement(seedClinic(), visit(), 10_000)
        val without = fx.settlement(seedClinic(), visit(), 10_000)
        fx.receipt(with)
        fx.receipt(with)
        assertTrue(line(LEDGER, with).hasReceipt)
        assertFalse(line(LEDGER, without).hasReceipt)
    }

    @Test
    fun `the refund count of a line equals its REFUNDED refund rows`() = rolledBack {
        val id = fx.onlinePayment(seedClinic(), visit(), 10_000)
        fx.refund(ONLINE, id, 1_000, ownerUser())
        fx.refund(ONLINE, id, 2_000, ownerUser())
        fx.refund(ONLINE, id, 9_000, ownerUser(), status = "FAILED")
        val l = line(ONLINE, id)
        assertEquals(2L, l.refundCount)
        assertEquals(3_000L, l.refundedMinor)
        assertEquals(3, ledger.refunds(ONLINE, id).size)
    }

    @Test
    fun `an online treatment plan payment and its ledger mirror are not lines`() = rolledBack {
        fx.mirrorPair(seedClinic(), patientOf(visit()), 10_000)
        assertEquals(emptyList<PaymentLine>(), clinicLines())
    }

    @Test
    fun `a desk plan payment linked to an appointment is not a line`() = rolledBack {
        val v = visit()
        fx.deskPlanPayment(seedClinic(), patientOf(v), 10_000, linkedAppointmentId = v)
        assertEquals(emptyList<PaymentLine>(), clinicLines())
    }

    @Test
    fun `a payment appears exactly once`() = rolledBack {
        val c = seedClinic()
        repeat(3) { fx.onlinePayment(c, visit(), 10_000) }
        repeat(2) { fx.settlement(c, visit(), 20_000) }
        val patient = patientOf(visit())
        fx.mirrorPair(c, patient, 10_000)
        fx.deskPlanPayment(c, patient, 10_000)
        fx.onlinePayment(c, visit(), 10_000, status = "PENDING")
        fx.onlinePayment(c, visit(), 10_000, status = "CANCELLED", failureReason = "Checkout expired")
        val lines = clinicLines()
        assertEquals(5, lines.size)
        assertEquals(5, lines.map { it.source to it.sourceId }.distinct().size)
        assertEquals(5, lines.map { it.number }.distinct().size)
        assertEquals(5L, ledger.totals(clinicFilter()).single().paymentCount)
    }

    @Test
    fun `a payment with no clinic is in no clinic's lines`() = rolledBack {
        val v = visit()
        val id = fx.onlinePayment(null, v, 10_000)
        assertEquals(emptyList<PaymentLine>(), clinicLines())
        val byPatient = ledger.lines(LineFilter().patient(patientOf(v)).statuses(CLINIC_STATUSES), LineOrder.PAID_AT, true, 100, 0)
        assertEquals(listOf(id), byPatient.map { it.sourceId })
        assertNull(byPatient.single().clinicId)
    }

    @Test
    fun `a partial refund gives PARTIALLY_REFUNDED and lowers collected`() = rolledBack {
        val id = fx.settlement(seedClinic(), visit(), 10_000)
        fx.refund(LEDGER, id, 4_000, ownerUser())
        val l = line(LEDGER, id)
        assertEquals(PARTIALLY_REFUNDED, l.status)
        assertEquals(6_000L, l.collectedMinor)
    }

    @Test
    fun `refunds up to the amount give REFUNDED and collected zero`() = rolledBack {
        val id = fx.onlinePayment(seedClinic(), visit(), 10_000)
        fx.refund(ONLINE, id, 4_000, ownerUser())
        fx.refund(ONLINE, id, 6_000, ownerUser())
        val l = line(ONLINE, id)
        assertEquals(REFUNDED, l.status)
        assertEquals(0L, l.collectedMinor)
        assertEquals(PaymentLineStatus.REFUNDED, ledger.lines(clinicFilter().refunded(true), LineOrder.PAID_AT, true, 10, 0).single().status)
        assertEquals(emptyList<PaymentLine>(), ledger.lines(clinicFilter().refunded(false), LineOrder.PAID_AT, true, 10, 0))
    }

    @Test
    fun `a FAILED refund row does not count`() = rolledBack {
        val id = fx.onlinePayment(seedClinic(), visit(), 10_000)
        fx.refund(ONLINE, id, 10_000, ownerUser(), status = "FAILED")
        val l = line(ONLINE, id)
        assertEquals(PAID, l.status)
        assertEquals(0L, l.refundedMinor)
    }

    @Test
    fun `closed checkouts map to hidden or failed`() = rolledBack {
        val c = seedClinic()
        // One visit each: an appointment may hold one open checkout only (V118).
        fun pay(status: String, reason: String?, gateway: String = "CLICK") =
            fx.onlinePayment(c, visit(), 10_000, status = status, gateway = gateway, failureReason = reason)
        val expected = mapOf(
            pay("CANCELLED", "Superseded by a new checkout") to null,
            pay("CANCELLED", "Checkout expired") to null,
            pay("CANCELLED", "Cancelled by patient") to null,
            pay("CANCELLED", "Payment hold expired") to null,
            pay("CANCELLED", "duplicate checkout cleanup 2026-10") to null,
            pay("CANCELLED", null) to null,
            pay("CANCELLED", "Transaction cancelled", gateway = "STRIPE") to null,
            pay("CANCELLED", "Transaction cancelled") to FAILED,
            pay("FAILED", "Payment failed", gateway = "STRIPE") to FAILED,
            pay("PENDING", null) to null,
            pay("AUTHORIZED", null) to null,
            pay("REFUNDED", null) to null,
        )
        val seen = ledger.lines(LineFilter().clinic(c), LineOrder.PAID_AT, true, 100, 0).associate { it.sourceId to it.status }
        expected.forEach { (id, status) -> assertEquals(status, seen[id], "payment $id") }
    }

    @Test
    fun `totals are per currency and never mixed`() = rolledBack {
        val a = fx.onlinePayment(seedClinic(), visit(), 10_000)
        fx.onlinePayment(seedClinic(), visit(), 5_000, currency = "USD", gateway = "STRIPE")
        fx.settlement(seedClinic(), visit(), 20_000)
        fx.refund(ONLINE, a, 1_000, ownerUser())
        val totals = ledger.totals(clinicFilter())
        assertEquals(listOf("USD", "UZS"), totals.map { it.currency })
        val usd = totals[0]
        val uzs = totals[1]
        assertEquals(listOf(1L, 5_000L, 0L, 5_000L), listOf(usd.paymentCount, usd.grossMinor, usd.refundedMinor, usd.collectedMinor))
        assertEquals(listOf(2L, 30_000L, 1_000L, 29_000L), listOf(uzs.paymentCount, uzs.grossMinor, uzs.refundedMinor, uzs.collectedMinor))
        assertEquals(listOf(5_000L), ledger.totals(clinicFilter().currency("USD")).map { it.grossMinor })
    }

    @Test
    fun `search finds by patient name, by service and by PAY number, and treats percent and underscore as text`() = rolledBack {
        val plain = fx.onlinePayment(seedClinic(), visit("Plain cleaning"), 10_000)
        val percent = fx.settlement(seedClinic(), visit("Consultation"), 10_000, serviceTitle = "Gold 50% off")
        val underscore = fx.onlinePayment(seedClinic(), visit("x_ray"), 10_000)
        fun found(q: String) = ledger.lines(clinicFilter().search(q), LineOrder.PAID_AT, true, 100, 0).map { it.source to it.sourceId }.toSet()
        val all = setOf(ONLINE to plain, LEDGER to percent, ONLINE to underscore)

        val patientName = jdbc.queryForObject("SELECT full_name FROM patient_profiles WHERE id = ?", String::class.java, patientOf(visit()))!!
        assertEquals(all, found(patientName.uppercase()))
        assertEquals(setOf(ONLINE to plain), found("cleaning"))
        assertEquals(setOf(LEDGER to percent), found("gold"))
        val n = fx.numberOf(ONLINE, plain)
        assertEquals(setOf(ONLINE to plain), found("PAY-$n"))
        assertEquals(setOf(ONLINE to plain), found("#pay-$n"))
        assertEquals(setOf(LEDGER to percent), found("%"))
        assertEquals(setOf(ONLINE to underscore), found("_"))
        assertEquals(all, found("   "))
        assertEquals(emptySet<Any>(), found("no such text"))
    }

    @Test
    fun `every sort key orders and pages without repeating or dropping a line`() = rolledBack {
        val c = seedClinic()
        val now = Instant.now()
        val patients = jdbc.queryForList("SELECT id FROM patient_profiles WHERE full_name IS NOT NULL ORDER BY id LIMIT 3", Long::class.java)
        assertEquals(3, patients.distinct().size)
        val ids = (0 until 7).map { i ->
            val v = visit(if (i % 3 == 0) null else "Service ${i % 2}", now.minus((i * 5L) % 7, HOURS))
            jdbc.update("UPDATE appointments SET patient_id = ? WHERE id = ?", patients[i % patients.size], v)
            if (i % 2 == 0) {
                ONLINE to fx.onlinePayment(c, v, 1_000L * (i % 3 + 1), paidAt = now.minus((i % 4).toLong(), HOURS))
            } else {
                LEDGER to fx.settlement(c, v, 1_000L * (i % 3 + 1), recordedAt = now.minus((i % 4).toLong(), HOURS))
            }
        }
        fx.refund(ids[0].first, ids[0].second, 500, ownerUser())
        for (order in LineOrder.entries) {
            for (descending in listOf(true, false)) {
                val walked = (0 until 3).flatMap { page -> ledger.lines(clinicFilter(), order, descending, 3, page * 3L) }
                val oneCall = ledger.lines(clinicFilter(), order, descending, 100, 0)
                assertEquals(oneCall, walked, "$order desc=$descending")
                assertEquals(ids.toSet(), walked.map { it.source to it.sourceId }.toSet(), "$order desc=$descending")
                assertEquals(7, walked.size)
                assertTrue(ordered(walked, order, descending), "$order desc=$descending: ${walked.map(sortValue.getValue(order))}")
            }
        }
    }

    /** The value each sort key orders by, read from the line; checked independently of the SQL. */
    private val sortValue: Map<LineOrder, (PaymentLine) -> Comparable<*>?> = mapOf(
        LineOrder.PAID_AT to { it.paidAt },
        LineOrder.OCCURRED_AT to { it.occurredAt },
        LineOrder.REF to { it.number },
        LineOrder.PATIENT to { it.patientName },
        LineOrder.APPOINTMENT to { it.appointmentStartAt },
        LineOrder.SERVICE to { it.serviceTitle },
        LineOrder.AMOUNT to { it.amountMinor },
        LineOrder.CHANNEL to { it.channel.name },
        LineOrder.STATUS to { it.status.name },
    )

    /** True when [lines] follow [order] in the direction, with NULLS LAST in both directions. */
    private fun ordered(lines: List<PaymentLine>, order: LineOrder, descending: Boolean): Boolean =
        lines.zipWithNext().all { (x, y) ->
            val a = sortValue.getValue(order)(x)
            val b = sortValue.getValue(order)(y)
            when {
                a == null -> b == null
                b == null -> true
                descending -> compareValues(b, a) <= 0
                else -> compareValues(a, b) <= 0
            }
        }
}
