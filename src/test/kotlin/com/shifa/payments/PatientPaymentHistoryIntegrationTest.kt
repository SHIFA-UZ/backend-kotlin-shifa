package com.shifa.payments

import com.shifa.ApplicationContextTest
import com.shifa.clinics.application.PaymentReceipts
import com.shifa.payments.application.AppointmentPaymentSettlement
import com.shifa.payments.application.PatientPaymentHistoryService
import com.shifa.payments.application.PaymentService
import com.shifa.payments.domain.PaymentLineSource
import com.shifa.payments.domain.PaymentLineSource.LEDGER
import com.shifa.payments.domain.PaymentLineSource.ONLINE
import com.shifa.shared.security.JwtService
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.time.temporal.ChronoUnit.HOURS

/**
 * BE-R6: `GET /api/patients/me/payments`, `…/{ref}` and `…/{ref}/receipt`, called through MockMvc with a real token.
 * Every test is rolled back (MockMvc runs on the test's thread, so the routes see the test's rows).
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
class PatientPaymentHistoryIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwt: JwtService
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var em: EntityManager
    @Autowired lateinit var paymentService: PaymentService
    @Autowired lateinit var settlement: AppointmentPaymentSettlement
    @Autowired lateinit var paymentReceipts: PaymentReceipts

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()

        const val ME = "seed.patient1@shifa.dev"
        const val OTHER = "seed.patient2@shifa.dev"
        const val BASE = "/api/patients/me/payments"
    }

    private val fx by lazy { PaymentLedgerFixtures(jdbc) }
    private lateinit var me: String

    /** Its own client address, so these calls do not share the IP rate-limit bucket of other tests. */
    private val ip = "10.66.${(0..250).random()}.${(1..250).random()}"

    /** Rolled back; first asserts that the patient has no payment line, so a dirty database fails loudly. */
    private fun rolledBack(block: () -> Unit) = TransactionTemplate(tx).executeWithoutResult { status ->
        status.setRollbackOnly()
        me = bearer(ME, "PATIENT")
        assertEquals(0, list()["totalElements"].asLong(), "the patient must start with no payments")
        block()
    }

    private fun bearer(email: String, role: String): String {
        val userId = fx.userId(email)
        val issued = jwt.generate(userId, email, role)
        jdbc.update("INSERT INTO user_sessions (user_id, token_jti, expires_at) VALUES (?, ?, now() + interval '1 hour')", userId, issued.jti)
        return "Bearer ${issued.token}"
    }

    private fun clinic() = fx.seedClinicId()
    private fun owner() = fx.userId("seed.doctor1@shifa.dev")

    /** A new visit of the patient behind [email] (the profile the resolver picks: the newest linked one). */
    private fun visitOf(email: String = ME): Long =
        fx.visit().also { jdbc.update("UPDATE appointments SET patient_id = ? WHERE id = ?", profileOf(email), it) }

    private fun profileOf(email: String): Long =
        jdbc.queryForObject("SELECT id FROM patient_profiles WHERE user_id = ? ORDER BY id DESC LIMIT 1", Long::class.java, fx.userId(email))!!

    private fun call(path: String, auth: String = me): MockHttpServletResponse =
        mockMvc.perform(get(path).header("Authorization", auth).header("X-Forwarded-For", ip)).andReturn().response

    private fun json(path: String, auth: String = me): JsonNode {
        val r = call(path, auth)
        assertEquals(200, r.status, r.contentAsString)
        return mapper.readTree(r.contentAsString)
    }

    private fun list(query: String = ""): JsonNode = json("$BASE$query")
    private fun rows(query: String = ""): List<JsonNode> = list(query)["content"].toList()
    private fun refs(query: String = ""): List<String> = rows(query).map { it["ref"].asString() }
    private fun ref(source: PaymentLineSource, id: Long) = "PAY-${fx.numberOf(source, id)}"
    private fun detail(ref: String): JsonNode = json("$BASE/$ref")
    private fun nullOrMissing(n: JsonNode?) = n == null || n.isNull || n.isMissingNode
    private fun message(r: MockHttpServletResponse): String = mapper.readTree(r.contentAsString)["message"].asString()

    private fun openCheckout(v: Long, gateway: String): Pair<Long, String> {
        val id = fx.onlinePayment(clinic(), v, 20_000, status = "PENDING", gateway = gateway)
        return id to jdbc.queryForObject("SELECT external_ref FROM payments WHERE id = ?", String::class.java, id)!!
    }

    private fun stored(id: Long): Pair<String, String?> = jdbc.queryForObject(
        "SELECT status, failure_reason FROM payments WHERE id = ?", RowMapper { rs, _ -> rs.getString(1) to rs.getString(2) }, id,
    )!!

    @Test
    fun `the patient sees paid app payments and clinic-confirmed payments of their appointments`() = rolledBack {
        val v1 = visitOf()
        val v2 = visitOf()
        val online = fx.onlinePayment(clinic(), v1, 30_000, gateway = "STRIPE", paidAt = Instant.now().minus(1, HOURS))
        val desk = fx.settlement(
            clinic(), v2, 45_000, method = "CARD_EXTERNAL", byUserId = owner(), serviceTitle = "X-ray", reference = "R-7", memo = "desk note",
        )
        val (clinicRow, appRow) = rows()
        assertEquals(ref(LEDGER, desk), clinicRow["ref"].asString())
        assertEquals("CLINIC", clinicRow["channel"].asString())
        assertEquals("CARD_EXTERNAL", clinicRow["clinicMethod"].asString())
        assertTrue(nullOrMissing(clinicRow["providerCode"]))
        assertEquals("PAID", clinicRow["status"].asString())
        assertEquals("X-ray", clinicRow["serviceTitle"].asString())
        assertEquals("Shifa Dev Clinic", clinicRow["clinicName"].asString())
        assertEquals(v2, clinicRow["appointmentId"].asLong())
        assertEquals(45_000, clinicRow["amountMinor"].asLong())
        assertEquals("UZS", clinicRow["currency"].asString())
        assertEquals(ref(ONLINE, online), appRow["ref"].asString())
        assertEquals("APP", appRow["channel"].asString())
        assertEquals("STRIPE", appRow["providerCode"].asString())
        assertEquals("Stripe", appRow["providerName"].asString())
        assertTrue(nullOrMissing(appRow["clinicMethod"]))
        val body = call(BASE).contentAsString + call("$BASE/${ref(LEDGER, desk)}").contentAsString
        listOf("desk note", "R-7", "\"note\"", "\"reference\"", "confirmedBy", "patientName").forEach { assertFalse(it in body, it) }
    }

    @Test
    fun `a payment appears exactly once`() = rolledBack {
        val v = visitOf()
        val online = fx.onlinePayment(clinic(), v, 10_000)
        fx.mirrorPair(clinic(), profileOf(ME), 10_000)
        fx.deskPlanPayment(clinic(), profileOf(ME), 10_000, linkedAppointmentId = v)
        assertEquals(1, list()["totalElements"].asLong())
        assertEquals(listOf(ref(ONLINE, online)), refs())
    }

    @Test
    fun `plan and instalment payments are not listed`() = rolledBack {
        val v = visitOf()
        fx.deskPlanPayment(clinic(), profileOf(ME), 5_000, linkedAppointmentId = v)
        fx.onlinePayment(clinic(), v, 5_000, kind = "TREATMENT_PLAN")
        // An instalment collected at the desk: a plan payment that carries its instalment item (V140).
        val instalment = fx.deskPlanPayment(clinic(), profileOf(ME), 5_000, linkedAppointmentId = v)
        val item = jdbc.queryForObject(
            """WITH ip AS (INSERT INTO installment_plans (treatment_plan_id, total_amount_minor, num_installments, start_date)
                           SELECT plan_id, 5000, 1, CURRENT_DATE FROM treatment_plan_payments WHERE id = ? RETURNING id)
               INSERT INTO installment_items (installment_plan_id, sequence_number, due_date, amount_minor, status, payment_id)
               SELECT id, 1, CURRENT_DATE, 5000, 'PAID', ? FROM ip RETURNING id""",
            Long::class.java, instalment, instalment,
        )!!
        jdbc.update("UPDATE treatment_plan_payments SET installment_item_id = ? WHERE id = ?", item, instalment)
        assertEquals(emptyList<String>(), refs())
    }

    @Test
    fun `a payment whose appointment was deleted is not listed`() = rolledBack {
        val v1 = visitOf()
        val v2 = visitOf()
        fx.onlinePayment(clinic(), v1, 10_000)
        fx.settlement(clinic(), v2, 10_000)
        assertEquals(2, refs().size)
        jdbc.update("DELETE FROM appointments WHERE id IN (?, ?)", v1, v2)
        assertEquals(emptyList<String>(), refs())
    }

    @Test
    fun `another patient's payment is not listed, and its detail and receipt are 404`() = rolledBack {
        val desk = fx.settlement(clinic(), visitOf(OTHER), 10_000)
        fx.receipt(desk)
        val theirs = ref(LEDGER, desk)
        assertEquals(1, json(BASE, bearer(OTHER, "PATIENT"))["totalElements"].asLong())
        assertEquals(emptyList<String>(), refs())
        val missing = "PAY-999999999999"
        for (suffix in listOf("", "/receipt")) {
            val a = call("$BASE/$theirs$suffix")
            val b = call("$BASE/$missing$suffix")
            assertEquals(404, a.status)
            assertEquals(b.status, a.status)
            assertEquals("Payment not found", message(a))
            assertEquals(message(b), message(a))
        }
        assertEquals(404, call("$BASE/not-a-ref").status)
    }

    @Test
    fun `a failed attempt is listed as FAILED with its PAY number, no paidAt and refundDue false`() = rolledBack {
        val v = visitOf()
        jdbc.update("UPDATE appointments SET refund_required = true WHERE id = ?", v)
        val id = fx.onlinePayment(null, v, 10_000, status = "FAILED", gateway = "STRIPE", failureReason = "Payment failed")
        val row = rows().single()
        assertEquals("FAILED", row["status"].asString())
        assertEquals(ref(ONLINE, id), row["ref"].asString())
        assertFalse(row["refundDue"].asBoolean())
        assertTrue(nullOrMissing(detail(ref(ONLINE, id))["paidAt"]))
    }

    @Test
    fun `abandoned checkouts are hidden - superseded by a new checkout`() = rolledBack {
        // Set exactly as PaymentService.createConsultationCheckout closes a stale checkout (PaymentService.kt:137-141);
        // that path cannot run without a gateway.
        val id = fx.onlinePayment(clinic(), visitOf(), 20_000, status = "CANCELLED", failureReason = "Superseded by a new checkout")
        assertEquals("CANCELLED" to "Superseded by a new checkout", stored(id))
        assertEquals(emptyList<String>(), refs())
    }

    @Test
    fun `abandoned checkouts are hidden - checkout expired`() = rolledBack {
        val (id, ext) = openCheckout(visitOf(), "STRIPE")
        paymentService.markConsultationCheckoutClosed(ext, null, expired = true)
        em.flush()
        assertEquals("CANCELLED" to "Checkout expired", stored(id))
        assertEquals(emptyList<String>(), refs())
    }

    @Test
    fun `abandoned checkouts are hidden - cancelled by patient`() = rolledBack {
        val v = visitOf()
        val (id, _) = openCheckout(v, "CLICK")
        paymentService.cancelOpenConsultation(v)
        em.flush()
        assertEquals("CANCELLED" to "Cancelled by patient", stored(id))
        assertEquals(emptyList<String>(), refs())
    }

    @Test
    fun `abandoned checkouts are hidden - payment hold expired`() = rolledBack {
        val v = visitOf()
        jdbc.update(
            "UPDATE appointments SET status = 'PENDING_PAYMENT', payment_status = 'PENDING', hold_expires_at = now() - interval '1 minute' WHERE id = ?",
            v,
        )
        val (id, _) = openCheckout(v, "CLICK")
        settlement.expireDueHolds(Instant.now())
        em.flush()
        assertEquals("CANCELLED" to "Payment hold expired", stored(id))
        assertEquals(emptyList<String>(), refs())
    }

    @Test
    fun `a Click cancellation with an error note is listed as FAILED`() = rolledBack {
        val (id, ext) = openCheckout(visitOf(), "CLICK")
        paymentService.markConsultationPaymentCancelledFromClick(ext, "Transaction cancelled")
        em.flush()
        assertEquals("CANCELLED" to "Transaction cancelled", stored(id))
        assertEquals(ref(ONLINE, id), rows().single { it["status"].asString() == "FAILED" }["ref"].asString())
    }

    @Test
    fun `a Stripe failure is listed as FAILED`() = rolledBack {
        val (id, ext) = openCheckout(visitOf(), "STRIPE")
        paymentService.markConsultationCheckoutClosed(ext, null, expired = false)
        em.flush()
        assertEquals("FAILED" to "Payment failed", stored(id))
        assertEquals(ref(ONLINE, id), rows().single { it["status"].asString() == "FAILED" }["ref"].asString())
    }

    @Test
    fun `the reason of a refund is sent only for the three patient-visible codes`() = rolledBack {
        val id = fx.onlinePayment(clinic(), visitOf(), 10_000)
        val codes = listOf("VISIT_CANCELLED", "SERVICE_NOT_PROVIDED", "OVERCHARGE", "PATIENT_COMPLAINT", "OTHER", null)
        val t = Instant.now().minusSeconds(60)
        codes.forEachIndexed { i, code -> fx.refund(ONLINE, id, 100, owner(), reasonCode = code, createdAt = t.plusSeconds(i.toLong())) }
        val sent = detail(ref(ONLINE, id))["refunds"].toList().map { r -> r["reasonCode"].takeUnless { nullOrMissing(it) }?.asString() }
        assertEquals(listOf("VISIT_CANCELLED", "SERVICE_NOT_PROVIDED", "OVERCHARGE", null, null, null), sent)
    }

    @Test
    fun `filter PAYMENTS and REFUNDS split the list and together equal ALL`() = rolledBack {
        val refunded = fx.onlinePayment(clinic(), visitOf(), 10_000)
        fx.onlinePayment(clinic(), visitOf(), 10_000)
        fx.settlement(clinic(), visitOf(), 10_000)
        fx.refund(ONLINE, refunded, 4_000, owner())
        assertEquals(listOf(ref(ONLINE, refunded)), refs("?filter=REFUNDS"))
        assertEquals(2, refs("?filter=PAYMENTS").size)
        assertEquals(refs("?filter=ALL").toSet(), (refs("?filter=PAYMENTS") + refs("?filter=REFUNDS")).toSet())
        assertEquals(refs(), refs("?filter=ALL"))
    }

    @Test
    fun `an unknown filter value is 400`() = rolledBack {
        listOf("?filter=FAILED", "?filter=refunds", "?page=-1", "?size=0", "?size=51", "?size=x")
            .forEach { assertEquals(400, call("$BASE$it").status, it) }
    }

    @Test
    fun `paging is stable and newest first`() = rolledBack {
        val now = Instant.now()
        // Inserted out of time order, so an order by id would fail; two share a time across the page boundary.
        val newest = fx.onlinePayment(clinic(), visitOf(), 1_000, paidAt = now.minus(1, HOURS))
        val oldest = fx.onlinePayment(clinic(), visitOf(), 1_000, paidAt = now.minus(3, HOURS))
        val tieA = fx.onlinePayment(clinic(), visitOf(), 1_000, paidAt = now.minus(2, HOURS))
        val tieB = fx.onlinePayment(clinic(), visitOf(), 1_000, paidAt = now.minus(2, HOURS))
        val newestFirst = listOf(newest, tieB, tieA, oldest).map { ref(ONLINE, it) }
        assertEquals(newestFirst, refs())
        assertEquals(newestFirst, refs("?size=2") + refs("?size=2&page=1"))
        assertEquals(refs("?size=2"), refs("?size=2"))
    }

    @Test
    fun `last is true on the final page and on an empty list, false before`() = rolledBack {
        list().let {
            assertTrue(it["last"].asBoolean())
            assertEquals(0, it["totalPages"].asInt())
            assertEquals(0, it["content"].size())
        }
        repeat(3) { fx.onlinePayment(clinic(), visitOf(), 1_000) }
        list("?size=2").let {
            assertFalse(it["last"].asBoolean())
            assertEquals(2, it["totalPages"].asInt())
            assertEquals(3, it["totalElements"].asLong())
            assertEquals(0, it["number"].asInt())
            assertEquals(2, it["size"].asInt())
        }
        assertTrue(list("?size=2&page=1")["last"].asBoolean())
    }

    @Test
    fun `paidOn is the clinic's local date`() = rolledBack {
        jdbc.update("UPDATE clinics SET time_zone = 'Asia/Tashkent' WHERE id = ?", clinic())
        val lateEvening = Instant.parse("2026-03-10T19:30:00Z")
        val inClinic = fx.onlinePayment(clinic(), visitOf(), 1_000, paidAt = lateEvening)
        val noClinic = fx.onlinePayment(null, visitOf(), 1_000, paidAt = lateEvening.minusSeconds(60))
        val newYork = jdbc.queryForObject(
            "INSERT INTO clinics (name, time_zone) VALUES ('BE-R6 New York', 'America/New_York') RETURNING id", Long::class.java,
        )!!
        val inNewYork = fx.onlinePayment(newYork, visitOf(), 1_000, paidAt = lateEvening.minusSeconds(120))
        val byRef = rows().associate { it["ref"].asString() to it["paidOn"].asString() }
        assertEquals("2026-03-11", byRef[ref(ONLINE, inClinic)])
        assertEquals("2026-03-11", byRef[ref(ONLINE, noClinic)])
        assertEquals("2026-03-10", byRef[ref(ONLINE, inNewYork)])
    }

    @Test
    fun `isVideo follows the visit`() = rolledBack {
        val video = visitOf()
        val inPerson = visitOf()
        jdbc.update("UPDATE appointments SET is_video_consultation = (id = ?) WHERE id IN (?, ?)", video, video, inPerson)
        val v = fx.onlinePayment(clinic(), video, 1_000)
        val p = fx.settlement(clinic(), inPerson, 1_000)
        val byRef = rows().associate { it["ref"].asString() to it["isVideo"].asBoolean() }
        assertEquals(true, byRef[ref(ONLINE, v)])
        assertEquals(false, byRef[ref(LEDGER, p)])
    }

    @Test
    fun `refundDue is true only for a paid line of a visit with refund_required`() = rolledBack {
        val due = visitOf()
        val fullyRefunded = visitOf()
        val partly = visitOf()
        val notDue = visitOf()
        jdbc.update("UPDATE appointments SET refund_required = (id <> ?) WHERE id IN (?, ?, ?, ?)", notDue, due, fullyRefunded, partly, notDue)
        val a = fx.onlinePayment(clinic(), due, 1_000)
        val b = fx.settlement(clinic(), fullyRefunded, 1_000)
        fx.refund(LEDGER, b, 1_000, owner())
        val c = fx.onlinePayment(clinic(), partly, 1_000)
        fx.refund(ONLINE, c, 400, owner())
        val d = fx.onlinePayment(clinic(), notDue, 1_000)
        val byRef = rows().associate { it["ref"].asString() to it["refundDue"].asBoolean() }
        assertEquals(
            mapOf(ref(ONLINE, a) to true, ref(LEDGER, b) to false, ref(ONLINE, c) to true, ref(ONLINE, d) to false),
            byRef,
        )
    }

    @Test
    fun `a refund's refundedOn is the clinic's local date`() = rolledBack {
        jdbc.update("UPDATE clinics SET time_zone = 'Asia/Tashkent' WHERE id = ?", clinic())
        val id = fx.onlinePayment(clinic(), visitOf(), 10_000, paidAt = Instant.parse("2026-03-09T08:00:00Z"))
        val at = Instant.parse("2026-03-10T19:30:00Z")
        fx.refund(ONLINE, id, 1_000, owner(), createdAt = at)
        val refund = detail(ref(ONLINE, id))["refunds"].single()
        assertEquals("2026-03-11", refund["refundedOn"].asString())
        assertEquals(at, Instant.parse(refund["refundedAt"].asString()))
        val newYork = jdbc.queryForObject(
            "INSERT INTO clinics (name, time_zone) VALUES ('BE-R6 New York', 'America/New_York') RETURNING id", Long::class.java,
        )!!
        val inNewYork = fx.onlinePayment(newYork, visitOf(), 10_000, paidAt = Instant.parse("2026-03-09T08:00:00Z"))
        fx.refund(ONLINE, inNewYork, 1_000, owner(), createdAt = at)
        assertEquals("2026-03-10", detail(ref(ONLINE, inNewYork))["refunds"].single()["refundedOn"].asString())
    }

    @Test
    fun `detail shows refunds with the patient-visible reason only`() = rolledBack {
        val id = fx.onlinePayment(clinic(), visitOf(), 10_000)
        val t = Instant.now()
        fx.refund(ONLINE, id, 2_000, owner(), reasonCode = "OVERCHARGE", note = "internal note A", createdAt = t.minusSeconds(60))
        fx.refund(ONLINE, id, 1_000, owner(), reasonCode = "PATIENT_COMPLAINT", note = "internal note B", createdAt = t)
        val raw = call("$BASE/${ref(ONLINE, id)}").contentAsString
        val d = mapper.readTree(raw)
        val (first, second) = d["refunds"].toList()
        assertEquals("OVERCHARGE", first["reasonCode"].asString())
        assertEquals(2_000, first["amountMinor"].asLong())
        assertEquals("CLINIC", first["route"].asString())
        assertEquals("REFUNDED", first["status"].asString())
        assertTrue(nullOrMissing(second["reasonCode"]))
        assertTrue(nullOrMissing(first["expectedDaysMin"]))
        assertEquals("PARTIALLY_REFUNDED", d["status"].asString())
        assertEquals(3_000, d["refundedMinor"].asLong())
        listOf("internal note", "\"note\"", "byName", "byUserId").forEach { assertFalse(it in raw, it) }
    }

    @Test
    fun `payee is the clinic name, or the doctor name when the payment has no clinic`() = rolledBack {
        val withClinic = fx.onlinePayment(clinic(), visitOf(), 1_000)
        val without = fx.onlinePayment(null, visitOf(), 1_000)
        assertEquals("Shifa Dev Clinic", detail(ref(ONLINE, withClinic))["payeeName"].asString())
        val d = detail(ref(ONLINE, without))
        assertTrue(nullOrMissing(d["clinicName"]))
        assertEquals(d["doctorName"].asString(), d["payeeName"].asString())
        assertFalse(d["payeeName"].asString().isBlank())
    }

    @Test
    fun `detail of a clinic payment with a receipt shows kind FILE, name, type and size, and no path`() = rolledBack {
        val desk = fx.settlement(clinic(), visitOf(), 1_000)
        fx.receipt(desk, storageKey = "clinic-receipts/0/receipt-test.png", contentType = "image/png", sizeBytes = 1234)
        val raw = call("$BASE/${ref(LEDGER, desk)}").contentAsString
        val receipt = mapper.readTree(raw)["receipt"]
        assertEquals("FILE", receipt["kind"].asString())
        assertEquals("receipt-${ref(LEDGER, desk)}.png", receipt["fileName"].asString())
        assertEquals("image/png", receipt["contentType"].asString())
        assertEquals(1234, receipt["sizeBytes"].asLong())
        assertFalse("clinic-receipts" in raw)
        assertTrue(rows().single()["hasReceipt"].asBoolean())
    }

    @Test
    fun `the receipt of a clinic payment downloads with its stored content type and file name`() = rolledBack {
        val desk = fx.settlement(clinic(), visitOf(), 1_000)
        val bytes = "%PDF-1.4 test".toByteArray()
        // In this test the door runs inside the test's own transaction (test-only, to see the uncommitted row).
        val key = paymentReceipts.storeFile(clinic(), bytes, "pdf", "application/pdf")
        try {
            fx.receipt(desk, storageKey = key, contentType = "application/pdf", sizeBytes = bytes.size.toLong())
            val r = call("$BASE/${ref(LEDGER, desk)}/receipt")
            assertEquals(200, r.status)
            assertArrayEquals(bytes, r.contentAsByteArray)
            assertEquals("application/pdf", r.contentType)
            assertTrue("receipt-${ref(LEDGER, desk)}.pdf" in r.getHeader("Content-Disposition").orEmpty())
        } finally {
            paymentReceipts.discardFile(key)
        }
    }

    @Test
    fun `a receipt row whose file is gone gives 404 on download`() = rolledBack {
        val desk = fx.settlement(clinic(), visitOf(), 1_000)
        fx.receipt(desk, storageKey = "clinic-receipts/0/receipt-gone.pdf")
        val r = call("$BASE/${ref(LEDGER, desk)}/receipt")
        assertEquals(404, r.status)
        assertEquals("Receipt not found", message(r))
    }

    @Test
    fun `no receipt gives null in the detail and 404 on download`() = rolledBack {
        val desk = fx.settlement(clinic(), visitOf(), 1_000)
        assertTrue(nullOrMissing(detail(ref(LEDGER, desk))["receipt"]))
        assertFalse(rows().single()["hasReceipt"].asBoolean())
        val r = call("$BASE/${ref(LEDGER, desk)}/receipt")
        assertEquals(404, r.status)
        assertEquals("Receipt not found", message(r))
    }

    @Test
    fun `an app payment has no receipt and 404 on download`() = rolledBack {
        val id = fx.onlinePayment(clinic(), visitOf(), 1_000)
        assertTrue(nullOrMissing(detail(ref(ONLINE, id))["receipt"]))
        val r = call("$BASE/${ref(ONLINE, id)}/receipt")
        assertEquals(404, r.status)
        assertEquals("Receipt not found", message(r))
    }

    @Test
    fun `another patient cannot download the receipt`() = rolledBack {
        val desk = fx.settlement(clinic(), visitOf(OTHER), 1_000)
        val key = paymentReceipts.storeFile(clinic(), "%PDF-1.4".toByteArray(), "pdf", "application/pdf")
        try {
            fx.receipt(desk, storageKey = key)
            assertEquals(200, call("$BASE/${ref(LEDGER, desk)}/receipt", bearer(OTHER, "PATIENT")).status)
            val r = call("$BASE/${ref(LEDGER, desk)}/receipt")
            assertEquals(404, r.status)
            assertEquals("Payment not found", message(r))
        } finally {
            paymentReceipts.discardFile(key)
        }
    }

    @Test
    fun `a doctor token gets 403 on all three routes`() = rolledBack {
        val desk = fx.settlement(clinic(), visitOf(), 1_000)
        val doctor = bearer("seed.doctor1@shifa.dev", "DOCTOR")
        listOf(BASE, "$BASE/${ref(LEDGER, desk)}", "$BASE/${ref(LEDGER, desk)}/receipt")
            .forEach { assertEquals(403, call(it, doctor).status, it) }
    }

    @Test
    fun `a doctor token of an account that is also a patient gets 403, not the patient's payments`() = rolledBack {
        val doctorId = fx.userId("seed.doctor1@shifa.dev")
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'DOCTOR'), (?, 'PATIENT') ON CONFLICT DO NOTHING", doctorId, doctorId)
        val desk = fx.settlement(clinic(), visitOf(), 1_000)
        val doctor = bearer("seed.doctor1@shifa.dev", "DOCTOR")
        listOf(BASE, "$BASE?size=0", "$BASE/not-a-ref", "$BASE/${ref(LEDGER, desk)}", "$BASE/${ref(LEDGER, desk)}/receipt")
            .forEach { assertEquals(403, call(it, doctor).status, it) }
    }

    @Test
    fun `the patient payment service declares repeatable read`() {
        val t = PatientPaymentHistoryService::class.java.getAnnotation(Transactional::class.java)
        assertTrue(t.readOnly)
        assertEquals(Isolation.REPEATABLE_READ, t.isolation)
    }
}
