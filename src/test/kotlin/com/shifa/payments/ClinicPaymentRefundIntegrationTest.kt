package com.shifa.payments

import com.jayway.jsonpath.JsonPath
import com.shifa.ApplicationContextTest
import com.shifa.clinics.application.AppointmentPaymentConfirmationService
import com.shifa.clinics.application.ApprovalsQueryService
import com.shifa.clinics.application.ConfirmPaymentCommand
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.payments.application.AppointmentPaymentSettlement
import com.shifa.payments.application.PaymentRefundService
import com.shifa.payments.application.PaymentService
import com.shifa.payments.application.RecordRefundCommand
import com.shifa.payments.application.RefundRecorded
import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentLineSource
import com.shifa.payments.domain.PaymentLineSource.LEDGER
import com.shifa.payments.domain.PaymentLineSource.ONLINE
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.domain.RefundReason
import com.shifa.payments.domain.RefundRoute
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.LineOrder
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import com.shifa.shared.api.IdempotencyFilter
import com.shifa.shared.security.JwtService
import com.shifa.shared.security.PrincipalResolverService
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.core.NestedExceptionUtils
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * BE-R5: recording a refund returned by the clinic, and a refunded visit staying refunded. Rolled back, except the
 * tests that need committed rows (a rollback cannot be seen from inside it; two threads): those clean up in `finally`.
 * State is asserted through `PaymentLedgerJdbc` and SQL after a flush.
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
@AutoConfigureMockMvc
class ClinicPaymentRefundIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var dataSource: DataSource
    @Autowired lateinit var em: EntityManager
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwt: JwtService
    @Autowired lateinit var ledger: PaymentLedgerJdbc
    @Autowired lateinit var principals: PrincipalResolverService
    @Autowired lateinit var refunds: PaymentRefundService
    @Autowired lateinit var payments: PaymentService
    @Autowired lateinit var settlement: AppointmentPaymentSettlement
    @Autowired lateinit var confirmation: AppointmentPaymentConfirmationService
    @Autowired lateinit var approvals: ApprovalsQueryService

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()

        const val OWNER = "seed.doctor1@shifa.dev"
        const val PATIENT = "seed.patient1@shifa.dev"
    }

    private val fx by lazy { PaymentLedgerFixtures(jdbc) }

    private fun rolledBack(block: () -> Unit) = TransactionTemplate(tx).executeWithoutResult { status ->
        status.setRollbackOnly()
        block()
    }

    // ---------- data ----------

    private fun clinic(): Long = fx.seedClinicId()
    private fun principal(email: String, role: String): Any = principals.getPrincipalForToken(fx.userId(email), role)
    private fun owner(): Any = principal(OWNER, "DOCTOR")
    private fun newKey() = UUID.randomUUID().toString()

    /** A confirmed visit of seed doctor 1 (the seed clinic's owner) for seed patient 1. */
    private fun visit(paymentStatus: String = "PAID", refundRequired: Boolean = false): Long = fx.visit().also {
        // The copied seed visit may be PAID, and V141 keeps PAID against PAY_IN_CLINIC: step through PENDING.
        jdbc.update("UPDATE appointments SET payment_status = 'PENDING' WHERE id = ?", it)
        jdbc.update(
            """UPDATE appointments SET status = 'CONFIRMED', payment_status = ?, refund_required = ?,
                   patient_id = (SELECT pp.id FROM patient_profiles pp JOIN users u ON u.id = pp.user_id WHERE u.email = ?)
               WHERE id = ?""",
            paymentStatus, refundRequired, PATIENT, it,
        )
    }

    private fun online(v: Long?, amount: Long = 100_000, status: String = "PAID", clinicId: Long = clinic()) =
        fx.onlinePayment(clinicId, v, amount, status = status)

    private fun desk(v: Long, amount: Long = 100_000, currency: String = "UZS") =
        fx.settlement(clinic(), v, amount, currency = currency, byUserId = fx.userId(OWNER))

    private fun ref(source: PaymentLineSource, id: Long) = "PAY-${fx.numberOf(source, id)}"

    private fun refund(
        ref: String,
        amount: Long,
        key: String = newKey(),
        by: Any = owner(),
        route: RefundRoute = RefundRoute.CLINIC,
        reason: RefundReason? = null,
        note: String? = null,
    ): RefundRecorded = refunds.record(by, clinic(), ref, RecordRefundCommand(amount, reason, note, route, key)).also { em.flush() }

    private fun refused(block: () -> Unit): CodedStatusException = assertThrows<CodedStatusException> { block() }

    private fun assertRefused(e: CodedStatusException, status: Int, code: ErrorCode, reason: String? = null) {
        assertEquals(status, e.statusCode.value(), e.reason)
        assertEquals(code, e.code)
        assertEquals(reason, e.extra["reason"])
    }

    private fun line(source: PaymentLineSource, id: Long): PaymentLine =
        ledger.lines(LineFilter().number(fx.numberOf(source, id)), LineOrder.PAID_AT, true, 1, 0).single()

    private fun paymentStatusOf(v: Long): String =
        jdbc.queryForObject("SELECT payment_status FROM appointments WHERE id = ?", String::class.java, v)!!

    private fun refundRequiredOf(v: Long): Boolean =
        jdbc.queryForObject("SELECT refund_required FROM appointments WHERE id = ?", Boolean::class.java, v)!!

    private fun refundRows(source: PaymentLineSource, id: Long): Int = jdbc.queryForObject(
        "SELECT count(*) FROM payment_refunds WHERE ${if (source == ONLINE) "online_payment_id" else "ledger_payment_id"} = ?",
        Int::class.java, id,
    )!!

    // ---------- HTTP ----------

    private fun bearer(email: String, role: String): String {
        val userId = fx.userId(email)
        val issued = jwt.generate(userId, email, role)
        jdbc.update("INSERT INTO user_sessions (user_id, token_jti, expires_at) VALUES (?, ?, now() + interval '1 hour')", userId, issued.jti)
        return "Bearer ${issued.token}"
    }

    private fun path(ref: String) = "/api/clinics/${clinic()}/finance/payment-history/$ref/refunds"

    private fun postRefund(ref: String, body: String, key: String?, auth: String = bearer(OWNER, "DOCTOR")): MockHttpServletResponse =
        mockMvc.perform(
            post(path(ref)).header("Authorization", auth)
                .header("X-Forwarded-For", "10.97.${(0..250).random()}.${(1..250).random()}")
                .contentType(MediaType.APPLICATION_JSON).content(body)
                .apply { key?.let { header(IdempotencyFilter.HEADER, it) } },
        ).andReturn().response

    private fun String.read(path: String): Any? = JsonPath.read<Any?>(this, path)

    // ---------- recording ----------

    @Test
    fun `a partial refund of a clinic payment is recorded in the line's currency`() = rolledBack {
        val d = desk(visit(), 100_000, currency = "USD")
        val answer = refund(ref(LEDGER, d), 30_000, reason = RefundReason.OVERCHARGE, note = "desk note")
        assertEquals(70_000L, answer.refundableMinor)
        assertEquals(ref(LEDGER, d), answer.paymentRef)
        assertEquals(PaymentLineStatus.PARTIALLY_REFUNDED, line(LEDGER, d).status)
        val row = jdbc.queryForMap("SELECT * FROM payment_refunds WHERE id = ?", answer.refundId)
        assertEquals(d, (row["ledger_payment_id"] as Number).toLong())
        assertNull(row["online_payment_id"])
        assertEquals("CLINIC", row["route"])
        assertEquals("REFUNDED", row["status"])
        assertEquals("USD", row["currency"])
        assertEquals("OVERCHARGE", row["reason_code"])
        assertEquals(clinic(), (row["clinic_id"] as Number).toLong())
    }

    @Test
    fun `a partial refund of an app payment is recorded with route CLINIC and the payment stays PAID`() = rolledBack {
        val p = online(visit())
        refund(ref(ONLINE, p), 40_000)
        assertEquals(PaymentLineStatus.PARTIALLY_REFUNDED, line(ONLINE, p).status)
        assertEquals("CLINIC", jdbc.queryForObject("SELECT route FROM payment_refunds WHERE online_payment_id = ?", String::class.java, p))
        assertEquals("PAID", jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String::class.java, p))
    }

    @Test
    fun `repeated refunds up to the remainder are accepted and one unit above is 409 with refundableMinor`() = rolledBack {
        val p = online(visit(), 100_000)
        assertEquals(60_000L, refund(ref(ONLINE, p), 40_000).refundableMinor)
        assertEquals(10_000L, refund(ref(ONLINE, p), 50_000).refundableMinor)
        val e = refused { refund(ref(ONLINE, p), 10_001) }
        assertRefused(e, 409, ErrorCode.CONFLICT, "REFUND_EXCEEDS_REMAINING")
        assertEquals(10_000L, e.extra["refundableMinor"])
        assertEquals(0L, refund(ref(ONLINE, p), 10_000).refundableMinor)
        // A new key for the same amount is a new refund: refused once nothing is left.
        assertEquals(0L, refused { refund(ref(ONLINE, p), 10_000) }.extra["refundableMinor"])
        assertEquals(3, refundRows(ONLINE, p))
        assertEquals(PaymentLineStatus.REFUNDED, line(ONLINE, p).status)
    }

    @Test
    fun `a refund never edits the payment row`() = rolledBack {
        val v = visit()
        val p = online(v)
        val d = desk(visit())
        val before = jdbc.queryForMap("SELECT * FROM payments WHERE id = ?", p) to jdbc.queryForMap("SELECT * FROM treatment_plan_payments WHERE id = ?", d)
        refund(ref(ONLINE, p), 100_000)
        refund(ref(LEDGER, d), 1_000)
        val after = jdbc.queryForMap("SELECT * FROM payments WHERE id = ?", p) to jdbc.queryForMap("SELECT * FROM treatment_plan_payments WHERE id = ?", d)
        assertEquals(before, after)
    }

    @Test
    fun `the audit row is written in the same transaction with the amounts`() = rolledBack {
        val v = visit()
        val p = online(v, 100_000)
        refund(ref(ONLINE, p), 30_000)
        val r = refund(ref(ONLINE, p), 20_000, reason = RefundReason.PATIENT_COMPLAINT, note = "private note")
        val rows = jdbc.queryForList(
            """SELECT action_type, user_id, clinic_id, details::text AS details FROM clinic_finance_audit_log
               WHERE entity_type = 'PAYMENT_REFUND' AND entity_id = ?""",
            r.refundId,
        )
        assertEquals(1, rows.size)
        assertEquals("REFUND_PAYMENT", rows[0]["action_type"])
        assertEquals(fx.userId(OWNER), (rows[0]["user_id"] as Number).toLong())
        val details = rows[0]["details"] as String
        assertEquals(ref(ONLINE, p), details.read("$.paymentRef"))
        assertEquals(20_000, details.read("$.amountMinor"))
        assertEquals(30_000, details.read("$.refundedBeforeMinor"))
        assertEquals(50_000, details.read("$.refundedAfterMinor"))
        assertEquals("PATIENT_COMPLAINT", details.read("$.reasonCode"))
        assertEquals(v.toInt(), details.read("$.appointmentId"))
        assertEquals(false, details.read("$.visitRefunded"))
        assertFalse(details.contains("private note"), "no note text in the audit")
    }

    // ---------- the visit ----------

    @Test
    fun `a full refund of the only payment sets the appointment to REFUNDED and clears refund_required`() = rolledBack {
        val v = visit(refundRequired = true)
        val p = online(v)
        refund(ref(ONLINE, p), 100_000)
        assertEquals("REFUNDED", paymentStatusOf(v))
        assertFalse(refundRequiredOf(v))
        assertEquals("CONFIRMED", jdbc.queryForObject("SELECT status FROM appointments WHERE id = ?", String::class.java, v))
    }

    @Test
    fun `after a full refund the patient's appointment answer says paymentStatus REFUNDED`() = rolledBack {
        val v = visit()
        refund(ref(LEDGER, desk(v)), 100_000)
        val r = mockMvc.perform(
            get("/api/patients/me/appointments").header("Authorization", bearer(PATIENT, "PATIENT"))
                .header("X-Forwarded-For", "10.96.${(0..250).random()}.${(1..250).random()}"),
        ).andReturn().response
        assertEquals(200, r.status, r.contentAsString)
        assertEquals(listOf("REFUNDED"), r.contentAsString.read("$[?(@.id == $v)].paymentStatus"))
        assertEquals(listOf(false), r.contentAsString.read("$[?(@.id == $v)].refundRequired"))
    }

    @Test
    fun `a partial refund of the visit's only payment clears refund_required and leaves the appointment PAID`() = rolledBack {
        val v = visit(refundRequired = true)
        refund(ref(LEDGER, desk(v)), 10_000)
        assertEquals("PAID", paymentStatusOf(v))
        assertFalse(refundRequiredOf(v))
    }

    @Test
    fun `a refund of one of two paid payments keeps refund_required until the last one is refunded`() = rolledBack {
        val v = visit(refundRequired = true)
        val first = online(v)
        val second = online(v, 50_000)
        refund(ref(ONLINE, first), 30_000)
        assertTrue(refundRequiredOf(v))
        assertEquals("PAID", paymentStatusOf(v))
        refund(ref(ONLINE, first), 70_000)
        assertTrue(refundRequiredOf(v), "the second payment still holds money")
        assertEquals("PAID", paymentStatusOf(v), "a full refund of one of two paid payments leaves the visit PAID")
        refund(ref(ONLINE, second), 20_000)
        assertEquals("PAID", paymentStatusOf(v))
        refund(ref(ONLINE, second), 30_000)
        assertEquals("REFUNDED", paymentStatusOf(v), "the last of several refunds sets REFUNDED")
        assertFalse(refundRequiredOf(v))
    }

    @Test
    fun `a refunded visit with a late paid payment keeps refund_required until that payment is refunded`() = rolledBack {
        val v = visit()
        refund(ref(ONLINE, online(v)), 100_000)
        assertEquals("REFUNDED", paymentStatusOf(v))
        val late = online(v, 80_000)
        jdbc.update("UPDATE appointments SET refund_required = TRUE WHERE id = ?", v)
        refund(ref(ONLINE, late), 30_000)
        assertTrue(refundRequiredOf(v))
        refund(ref(ONLINE, late), 50_000)
        assertFalse(refundRequiredOf(v))
        assertEquals("REFUNDED", paymentStatusOf(v))
    }

    @Test
    fun `a refund of a payment whose appointment was deleted is recorded and touches no appointment`() = rolledBack {
        val v = visit()
        val p = online(v)
        jdbc.update("DELETE FROM appointments WHERE id = ?", v)
        assertEquals(0L, refund(ref(ONLINE, p), 100_000).refundableMinor)
        assertNull(line(ONLINE, p).appointmentId)
        assertEquals(PaymentLineStatus.REFUNDED, line(ONLINE, p).status)
    }

    @Test
    fun `a refunded appointment cannot open a new checkout`() = rolledBack {
        val v = visit()
        refund(ref(ONLINE, online(v)), 100_000)
        val e = assertThrows<ResponseStatusException> { payments.createConsultationCheckout(fx.userId(PATIENT), v, null) }
        assertEquals(409, e.statusCode.value())
    }

    @Test
    fun `a refunded visit is not in Approvals and cannot be confirmed`() = rolledBack {
        val v = visit(paymentStatus = "PAY_IN_CLINIC")
        jdbc.update("UPDATE appointments SET payment_amount_minor = 50000, payment_currency = 'UZS' WHERE id = ?", v)
        val dueBefore = approvals.toApproveSummary(clinic(), null).count
        val confirm = ConfirmPaymentCommand(50_000, TreatmentPlanPayment.PaymentMethod.CASH, null, null, null, null)
        val confirmed = confirmation.confirm(owner(), clinic(), v, confirm)
        em.flush()
        refund(ref(LEDGER, confirmed.payment.id), 50_000)
        assertEquals("REFUNDED", paymentStatusOf(v))
        assertEquals(dueBefore - 1, approvals.toApproveSummary(clinic(), null).count)
        val e = refused { confirmation.confirm(owner(), clinic(), v, confirm) }
        assertRefused(e, 409, ErrorCode.PAYMENT_NOT_CONFIRMABLE, "NOT_PAY_IN_CLINIC")
    }

    @Test
    fun `a late gateway failure does not move a refunded visit`() = rolledBack {
        val v = visit()
        refund(ref(ONLINE, online(v)), 100_000)
        for (expired in listOf(false, true)) {
            val old = online(v, status = "PENDING")
            val externalRef = jdbc.queryForObject("SELECT external_ref FROM payments WHERE id = ?", String::class.java, old)
            payments.markConsultationCheckoutClosed(externalRef, null, expired)
            em.flush()
            assertEquals("REFUNDED", paymentStatusOf(v), "expired=$expired")
            assertEquals("CONFIRMED", jdbc.queryForObject("SELECT status FROM appointments WHERE id = ?", String::class.java, v))
        }
    }

    @Test
    fun `a late gateway success keeps REFUNDED and sets refund_required`() = rolledBack {
        val v = visit()
        refund(ref(ONLINE, online(v)), 100_000)
        assertFalse(refundRequiredOf(v))
        settlement.onGatewayPaid(v)
        em.flush()
        assertEquals("REFUNDED", paymentStatusOf(v))
        assertTrue(refundRequiredOf(v))
        assertEquals("CONFIRMED", jdbc.queryForObject("SELECT status FROM appointments WHERE id = ?", String::class.java, v))
    }

    @Test
    fun `nothing can undo REFUNDED`() = rolledBack {
        val v = visit()
        refund(ref(LEDGER, desk(v)), 100_000)
        for (value in listOf("PAID", "PAY_IN_CLINIC", "FAILED", "PENDING")) {
            assertEquals(1, jdbc.update("UPDATE appointments SET payment_status = ? WHERE id = ?", value, v))
            assertEquals("REFUNDED", paymentStatusOf(v), value)
        }
    }

    // ---------- idempotency ----------

    @Test
    fun `the same key and body return the same refund and write one row`() = rolledBack {
        val p = online(visit())
        val key = newKey()
        val first = refund(ref(ONLINE, p), 25_000, key)
        val second = refund(ref(ONLINE, p), 25_000, key)
        assertEquals(first.refundId, second.refundId)
        assertEquals(75_000L, second.refundableMinor)
        assertEquals(1, refundRows(ONLINE, p))
        assertEquals(
            1,
            jdbc.queryForObject(
                "SELECT count(*) FROM clinic_finance_audit_log WHERE entity_type = 'PAYMENT_REFUND' AND entity_id = ?",
                Int::class.java, first.refundId,
            ),
        )
    }

    @Test
    fun `the same key with another amount or another payment is 409`() = rolledBack {
        val p = online(visit())
        val key = newKey()
        refund(ref(ONLINE, p), 25_000, key)
        assertRefused(refused { refund(ref(ONLINE, p), 26_000, key) }, 409, ErrorCode.IDEMPOTENCY_KEY_REUSED)
        assertRefused(refused { refund(ref(ONLINE, online(visit())), 25_000, key) }, 409, ErrorCode.IDEMPOTENCY_KEY_REUSED)
        assertEquals(1, refundRows(ONLINE, p))
    }

    @Test
    fun `route CARD is 409 REFUND_ROUTE_NOT_AVAILABLE, also when the key already recorded a refund`() = rolledBack {
        val p = online(visit())
        assertRefused(refused { refund(ref(ONLINE, p), 1_000, route = RefundRoute.CARD) }, 409, ErrorCode.CONFLICT, "REFUND_ROUTE_NOT_AVAILABLE")
        val key = newKey()
        refund(ref(ONLINE, p), 1_000, key)
        assertRefused(refused { refund(ref(ONLINE, p), 1_000, key, route = RefundRoute.CARD) }, 409, ErrorCode.CONFLICT, "REFUND_ROUTE_NOT_AVAILABLE")
        assertEquals(1, refundRows(ONLINE, p))
    }

    @Test
    fun `the answer is 201 with exactly refundId, paymentRef and refundableMinor, and a replay returns the stored answer`() = rolledBack {
        val p = online(visit())
        val key = newKey()
        val auth = bearer(OWNER, "DOCTOR")
        val body = """{"amountMinor": 30000, "reasonCode": "VISIT_CANCELLED", "note": "n", "currency": "USD"}"""
        val first = postRefund(ref(ONLINE, p), body, key, auth)
        assertEquals(201, first.status, first.contentAsString)
        assertEquals(setOf("refundId", "paymentRef", "refundableMinor"), JsonPath.read<Map<String, Any>>(first.contentAsString, "$").keys)
        assertEquals(ref(ONLINE, p), first.contentAsString.read("$.paymentRef"))
        assertEquals(70_000, first.contentAsString.read("$.refundableMinor"))
        val replay = postRefund(ref(ONLINE, p), body, key, auth)
        assertEquals(201, replay.status)
        assertEquals("true", replay.getHeader(IdempotencyFilter.REPLAYED_HEADER))
        assertEquals(first.contentAsString, replay.contentAsString)
        assertEquals(1, refundRows(ONLINE, p))
        assertEquals("UZS", jdbc.queryForObject("SELECT currency FROM payment_refunds WHERE online_payment_id = ?", String::class.java, p))
    }

    @Test
    fun `a key sent twice is read as the filter reads it, the first one`() = rolledBack {
        val p = online(visit())
        val key = newKey()
        val r = mockMvc.perform(
            post(path(ref(ONLINE, p))).header("Authorization", bearer(OWNER, "DOCTOR"))
                .header("X-Forwarded-For", "10.95.${(0..250).random()}.${(1..250).random()}")
                .contentType(MediaType.APPLICATION_JSON).content("""{"amountMinor": 1000}""")
                .header(IdempotencyFilter.HEADER, key, newKey()),
        ).andReturn().response
        assertEquals(201, r.status, r.contentAsString)
        assertEquals(key, jdbc.queryForObject("SELECT idempotency_key FROM payment_refunds WHERE online_payment_id = ?", String::class.java, p))
    }

    @Test
    fun `a missing, blank or malformed Idempotency-Key is 400 IDEMPOTENCY_KEY_INVALID`() = rolledBack {
        val p = online(visit())
        for (key in listOf(null, "   ", "short", "has spaces in it")) {
            val r = postRefund(ref(ONLINE, p), """{"amountMinor": 1000}""", key)
            assertEquals(400, r.status, "key=$key")
            assertEquals("IDEMPOTENCY_KEY_INVALID", r.contentAsString.read("$.code"))
        }
        assertEquals("Idempotency-Key header is required", postRefund(ref(ONLINE, p), """{"amountMinor": 1000}""", null).contentAsString.read("$.message"))
        assertEquals(0, refundRows(ONLINE, p))
    }

    @Test
    fun `a key whose first request is still running answers 409 IDEMPOTENCY_IN_PROGRESS and writes nothing`() = rolledBack {
        val p = online(visit())
        val key = newKey()
        val body = """{"amountMinor": 1000}"""
        val hash = MessageDigest.getInstance("SHA-256")
            .digest("POST".toByteArray() + path(ref(ONLINE, p)).toByteArray() + 0 + body.toByteArray())
            .joinToString("") { "%02x".format(it) }
        jdbc.update("INSERT INTO idempotency_keys (account_id, idem_key, request_hash) VALUES (?, ?, ?)", fx.userId(OWNER).toString(), key, hash)
        val r = postRefund(ref(ONLINE, p), body, key)
        assertEquals(409, r.status, r.contentAsString)
        assertEquals("IDEMPOTENCY_IN_PROGRESS", r.contentAsString.read("$.code"))
        assertEquals(0, refundRows(ONLINE, p))
    }

    @Test
    fun `amount zero or negative, a long note and an unknown enum are 400`() = rolledBack {
        val p = online(visit())
        val bodies = listOf(
            """{"amountMinor": 0}""",
            """{"amountMinor": -5}""",
            """{"amountMinor": 1.9}""",
            """{}""",
            """{"amountMinor": 10, "note": "${"x".repeat(501)}"}""",
            """{"amountMinor": 10, "route": "BANK"}""",
            """{"amountMinor": 10, "reasonCode": "WHATEVER"}""",
        )
        for (body in bodies) assertEquals(400, postRefund(ref(ONLINE, p), body, newKey()).status, body)
        assertEquals(0, refundRows(ONLINE, p))
    }

    @Test
    fun `a fractional amount is 400 MALFORMED_BODY and one written with a zero fraction is accepted`() = rolledBack {
        val p = online(visit())
        val refused = postRefund(ref(ONLINE, p), """{"amountMinor": 1000.5}""", newKey())
        assertEquals(400, refused.status, refused.contentAsString)
        assertEquals("MALFORMED_BODY", refused.contentAsString.read("$.code"))
        assertEquals(0, refundRows(ONLINE, p))
        val ok = postRefund(ref(ONLINE, p), """{"amountMinor": 1000.0}""", newKey())
        assertEquals(201, ok.status, ok.contentAsString)
        assertEquals(1_000L, line(ONLINE, p).refundedMinor)
    }

    // ---------- what cannot be refunded, who cannot ----------

    @Test
    fun `a failed or pending online payment cannot be refunded`() = rolledBack {
        for (status in listOf("FAILED", "PENDING")) {
            val p = online(visit(), status = status)
            assertRefused(refused { refund(ref(ONLINE, p), 1_000) }, 404, ErrorCode.NOT_FOUND)
        }
    }

    @Test
    fun `a ledger mirror, an ordinary desk plan payment and a waived row cannot be refunded`() = rolledBack {
        val patient = fx.patientOf(visit())
        val (online, mirror) = fx.mirrorPair(clinic(), patient, 10_000)
        val plain = fx.deskPlanPayment(clinic(), patient, 10_000)
        val waived = fx.deskPlanPayment(clinic(), patient, 10_000, method = "WAIVED")
        val refs = listOf(ref(ONLINE, online)) + listOf(mirror, plain, waived).mapNotNull { id ->
            jdbc.queryForObject("SELECT payment_number FROM treatment_plan_payments WHERE id = ?", Long::class.javaObjectType, id)?.let { "PAY-$it" }
        }
        for (r in refs + "not-a-ref" + "PAY-999999999") {
            assertRefused(refused { refund(r, 1_000) }, 404, ErrorCode.NOT_FOUND)
        }
    }

    @Test
    fun `a payment of another clinic is 404`() = rolledBack {
        val other = jdbc.queryForObject("INSERT INTO clinics (name) VALUES ('BE-R5 other clinic') RETURNING id", Long::class.java)!!
        val p = online(visit(), clinicId = other)
        assertRefused(refused { refund(ref(ONLINE, p), 1_000) }, 404, ErrorCode.NOT_FOUND)
        assertEquals(0, refundRows(ONLINE, p))
    }

    @Test
    fun `a doctor member, a receptionist and a staff member get 403, the owner and a clinic admin succeed`() = rolledBack {
        val p = online(visit())
        val denied = listOf(
            principal("seed.doctor2@shifa.dev", "DOCTOR"),
            principal("seed.receptionist@shifa.dev", "CLINIC_STAFF"),
            principal("seed.staff@shifa.dev", "CLINIC_STAFF"),
        )
        for (who in denied) {
            val e = refused { refund(ref(ONLINE, p), 1_000, by = who) }
            assertRefused(e, 403, ErrorCode.FORBIDDEN, "FINANCE_ADMIN_REQUIRED")
        }
        assertEquals(0, refundRows(ONLINE, p))
        refund(ref(ONLINE, p), 1_000)
        refund(ref(ONLINE, p), 1_000, by = principal("seed.clinicadmin@shifa.dev", "CLINIC_STAFF"))
        assertEquals(2, refundRows(ONLINE, p))
    }

    // ---------- the patient's notification (BE-R7); counted by refund or payment, never by type ----------

    private fun notificationsOfRefund(refundId: Long): Int =
        jdbc.queryForObject("SELECT count(*) FROM notifications WHERE payment_refund_id = ?", Int::class.java, refundId)!!

    private fun patientInbox(): String {
        val r = mockMvc.perform(
            get("/api/notifications").header("Authorization", bearer(PATIENT, "PATIENT"))
                .header("X-Forwarded-For", "10.94.${(0..250).random()}.${(1..250).random()}"),
        ).andReturn().response
        assertEquals(200, r.status, r.contentAsString)
        return r.contentAsString
    }

    @Test
    fun `a refund writes exactly one notification row for the patient`() = rolledBack {
        val v = visit()
        val r = refund(ref(ONLINE, online(v)), 30_000, reason = RefundReason.PATIENT_COMPLAINT, note = "private note")
        val rows = jdbc.queryForList("SELECT * FROM notifications WHERE payment_refund_id = ?", r.refundId)
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals("PAYMENT_REFUND_ISSUED", row["type"])
        assertEquals(fx.patientOf(v), (row["patient_id"] as Number).toLong())
        assertNull(row["doctor_id"])
        assertEquals(v, (row["appointment_id"] as Number).toLong())
        assertEquals(r.paymentRef, row["payment_ref"])
        assertNull(row["refund_reason_code"], "PATIENT_COMPLAINT is not shown to the patient")
        assertFalse((row["message"] as String).contains("private note"))
    }

    @Test
    fun `an idempotent replay writes no second notification`() = rolledBack {
        val p = online(visit())
        val key = newKey()
        val first = refund(ref(ONLINE, p), 25_000, key)
        assertEquals(first.refundId, refund(ref(ONLINE, p), 25_000, key).refundId)
        assertEquals(1, notificationsOfRefund(first.refundId))
    }

    @Test
    fun `two refunds of one payment write two notifications`() = rolledBack {
        val d = desk(visit())
        val first = refund(ref(LEDGER, d), 10_000)
        val second = refund(ref(LEDGER, d), 20_000)
        assertEquals(1, notificationsOfRefund(first.refundId))
        assertEquals(1, notificationsOfRefund(second.refundId))
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM notifications WHERE payment_ref = ?", Int::class.java, ref(LEDGER, d)))
    }

    @Test
    fun `a refund of a payment without an appointment writes no notification`() = rolledBack {
        val p = online(null)
        refund(ref(ONLINE, p), 1_000)
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM notifications WHERE payment_ref = ?", Int::class.java, ref(ONLINE, p)))
    }

    @Test
    fun `the inbox DTO carries paymentRef, paymentRefundId and the refund object`() = rolledBack {
        val v = visit()
        val app = refund(ref(ONLINE, online(v, 100_000)), 30_050, reason = RefundReason.VISIT_CANCELLED, note = "private note")
        val clinicSide = refund(ref(LEDGER, desk(visit())), 5_000, reason = RefundReason.OTHER)
        val body = patientInbox()
        val item = "$[?(@.paymentRefundId == ${app.refundId})]"
        assertEquals(listOf("PAYMENT_REFUND_ISSUED"), body.read("$item.type"))
        assertEquals(listOf(app.paymentRef), body.read("$item.paymentRef"))
        assertEquals(listOf(v.toInt()), body.read("$item.appointmentId"))
        assertEquals(listOf(30_050), body.read("$item.refund.amountMinor"))
        assertEquals(listOf("UZS"), body.read("$item.refund.currency"))
        assertEquals(listOf("CLINIC"), body.read("$item.refund.route"))
        assertEquals(listOf("Click"), body.read("$item.refund.providerName"))
        assertEquals(listOf("VISIT_CANCELLED"), body.read("$item.refund.reasonCode"))
        val clinicName = jdbc.queryForObject("SELECT name FROM clinics WHERE id = ?", String::class.java, clinic())
        assertEquals(listOf(clinicName), body.read("$item.refund.payeeName"))
        val clinicItem = "$[?(@.paymentRefundId == ${clinicSide.refundId})]"
        assertEquals(listOf(null), body.read("$clinicItem.refund.providerName"))
        assertEquals(listOf(null), body.read("$clinicItem.refund.reasonCode"), "OTHER is not shown to the patient")
        assertEquals(listOf(null), body.read("$item.patientName"), "no person's name in the refund item")
        assertFalse(body.contains("private note"))
    }

    @Test
    fun `an item of another type has a null refund`() = rolledBack {
        val other = jdbc.queryForObject(
            "INSERT INTO notifications (patient_id, title, message, type, created_at) VALUES (?, 'BE-R7 other', 'x', 'GENERAL', now()) RETURNING id",
            Long::class.java, fx.patientOf(visit()),
        )!!
        val body = patientInbox()
        assertEquals(listOf(null), body.read("$[?(@.id == $other)].refund"))
        assertEquals(listOf(null), body.read("$[?(@.id == $other)].paymentRef"))
    }

    @Test
    fun `a second notification row for the same refund is rejected by the database`() = rolledBack {
        val r = refund(ref(ONLINE, online(visit())), 1_000)
        val e = assertThrows<DataIntegrityViolationException> {
            jdbc.update(
                """INSERT INTO notifications (patient_id, title, message, type, created_at, payment_refund_id, payment_ref)
                   SELECT patient_id, title, message, type, now(), payment_refund_id, payment_ref FROM notifications WHERE payment_refund_id = ?""",
                r.refundId,
            )
        }
        assertTrue(e.mostSpecificCause.message.orEmpty().contains("ux_notifications_refund_issued"), e.toString())
    }

    // ---------- committed rows ----------

    /** A committed paid online payment of the seed clinic without an appointment (the visit-less case). */
    private fun committedPayment(amount: Long): Long = online(null, amount)

    private fun deleteCommitted(paymentId: Long) {
        jdbc.update(
            """DELETE FROM clinic_finance_audit_log
               WHERE entity_type = 'PAYMENT_REFUND' AND entity_id IN (SELECT id FROM payment_refunds WHERE online_payment_id = ?)""",
            paymentId,
        )
        jdbc.update("DELETE FROM payment_refunds WHERE online_payment_id = ?", paymentId)
        jdbc.update("DELETE FROM payments WHERE id = ?", paymentId)
    }

    @Test
    fun `a failing audit write rolls the refund back`() {
        val p = committedPayment(10_000)
        // The audit insert fails for this one amount only; the trigger exists only during this test.
        jdbc.execute(
            """CREATE OR REPLACE FUNCTION be_r5_fail_audit() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN
                   IF NEW.entity_type = 'PAYMENT_REFUND' AND NEW.details->>'amountMinor' = '4243' THEN
                       RAISE EXCEPTION 'be_r5 audit failure';
                   END IF;
                   RETURN NEW;
               END $$""",
        )
        try {
            jdbc.execute("DROP TRIGGER IF EXISTS be_r5_fail_audit ON clinic_finance_audit_log")
            jdbc.execute("CREATE TRIGGER be_r5_fail_audit BEFORE INSERT ON clinic_finance_audit_log FOR EACH ROW EXECUTE FUNCTION be_r5_fail_audit()")
            val e = assertThrows<RuntimeException> {
                refunds.record(owner(), clinic(), ref(ONLINE, p), RecordRefundCommand(4_243, null, null, RefundRoute.CLINIC, newKey()))
            }
            assertTrue(NestedExceptionUtils.getMostSpecificCause(e).message.orEmpty().contains("be_r5 audit failure"), e.toString())
            assertEquals(0, refundRows(ONLINE, p), "no refund row after the rollback")
            assertEquals(
                0,
                jdbc.queryForObject(
                    "SELECT count(*) FROM clinic_finance_audit_log WHERE entity_type = 'PAYMENT_REFUND' AND details->>'paymentRef' = ?",
                    Int::class.java, ref(ONLINE, p),
                ),
            )
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS be_r5_fail_audit ON clinic_finance_audit_log")
            jdbc.execute("DROP FUNCTION IF EXISTS be_r5_fail_audit()")
            deleteCommitted(p)
        }
    }

    @Test
    fun `two refunds of a payment without an appointment run one after the other`() {
        val p = committedPayment(100)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val start = CountDownLatch(1)
            val outcomes = dataSource.connection.use { holder ->
                // Hold the payment row so both refunds pass their first read and then queue on the row lock.
                holder.autoCommit = false
                holder.prepareStatement("SELECT id FROM payments WHERE id = $p FOR UPDATE").executeQuery().close()
                val futures = (1..2).map {
                    pool.submit(
                        Callable {
                            start.await()
                            runCatching { refunds.record(owner(), clinic(), ref(ONLINE, p), RecordRefundCommand(60, null, null, RefundRoute.CLINIC, newKey())) }
                        },
                    )
                }
                start.countDown()
                val deadline = System.currentTimeMillis() + 5_000
                while (waitingLocks() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(20)
                assertEquals(2, waitingLocks(), "both refunds wait for the payment row")
                holder.commit()
                futures.map { it.get(30, TimeUnit.SECONDS) }
            }
            val recorded = outcomes.mapNotNull { it.getOrNull() }
            val failures = outcomes.mapNotNull { it.exceptionOrNull() }
            assertEquals(1, recorded.size, failures.toString())
            assertEquals(40L, recorded.single().refundableMinor)
            val e = failures.single() as CodedStatusException
            assertRefused(e, 409, ErrorCode.CONFLICT, "REFUND_EXCEEDS_REMAINING")
            assertEquals(40L, e.extra["refundableMinor"])
            assertEquals(1, refundRows(ONLINE, p))
        } finally {
            pool.shutdownNow()
            deleteCommitted(p)
        }
    }

    /** Sessions of this database that wait for a row lock on `payments` (the lock the refunds take in `lockLine`). */
    private fun waitingLocks(): Int = jdbc.queryForObject(
        """SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'
               AND query ILIKE '%from payments%for update%'""",
        Int::class.java,
    )!!
}
