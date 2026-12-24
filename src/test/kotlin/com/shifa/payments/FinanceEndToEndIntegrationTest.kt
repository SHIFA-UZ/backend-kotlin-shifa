package com.shifa.payments

import com.jayway.jsonpath.JsonPath
import com.shifa.ApplicationContextTest
import com.shifa.clinics.application.PaymentReceipts
import com.shifa.payments.domain.PaymentLineSource.LEDGER
import com.shifa.payments.domain.PaymentLineSource.ONLINE
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import com.shifa.shared.security.JwtService
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit.HOURS
import java.util.UUID

/**
 * BE-INT: one desk-booked visit through every finance route, from booking to the patient's refund notice, and a refund
 * that lowers History and Insights by the same amount. Every step is a signed-in MockMvc call (real JWT and session
 * row), so security, the idempotency filter, validation and the JSON names are in play. Each test is one rolled-back
 * transaction; the read side reads by JDBC, so every write step is followed by a flush.
 */
@SpringBootTest(
    properties = [
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "logging.file.name=build/shifa-backend-test.log",
        "app.dev-seed=true",
        "app.dev-seed-admin-emails=seed.admin@shifa.dev, Seed.Admin2@shifa.dev",
        // Its own context and so its own rate-limit buckets: the ~100 calls of the seed accounts here would otherwise use up
        // the per-user minute budget that the other read-side test classes share in their common context (429s there).
        "app.rate-limit.general.requests-per-minute=100000",
    ],
)
@AutoConfigureMockMvc
class FinanceEndToEndIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var em: EntityManager
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwt: JwtService
    @Autowired lateinit var ledger: PaymentLedgerJdbc
    @Autowired lateinit var receipts: PaymentReceipts

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()

        const val OWNER = "seed.doctor1@shifa.dev"
        const val DOCTOR2 = "seed.doctor2@shifa.dev"
        const val RECEPTIONIST = "seed.receptionist@shifa.dev"
        const val CLINIC_ADMIN = "seed.clinicadmin@shifa.dev"
        const val PATIENT = "seed.patient1@shifa.dev"
        const val PATIENT2 = "seed.patient2@shifa.dev"

        /** First refund of test 1: a minor part that is not 0, so the message must print it exactly. */
        const val R = 12_345L
        const val R_TEXT = "123.45"
    }

    private val fx by lazy { PaymentLedgerFixtures(jdbc) }

    private fun rolledBack(block: () -> Unit) = TransactionTemplate(tx).executeWithoutResult { status ->
        status.setRollbackOnly()
        block()
    }

    // ---------- data ----------

    private fun clinic(): Long = fx.seedClinicId()
    private fun doctorProfileId(email: String): Long = jdbc.queryForObject(
        "SELECT d.id FROM doctor_profiles d JOIN users u ON u.id = d.user_id WHERE u.email = ?", Long::class.java, email,
    )!!

    /** The profile the patient resolver picks for [email]: the newest linked one. */
    private fun profileOf(email: String): Long =
        jdbc.queryForObject("SELECT id FROM patient_profiles WHERE user_id = ? ORDER BY id DESC LIMIT 1", Long::class.java, fx.userId(email))!!

    private fun clinicZone(): ZoneId = ZoneId.of(jdbc.queryForObject("SELECT time_zone FROM clinics WHERE id = ?", String::class.java, clinic()))

    private fun paymentStatusOf(v: Long): String {
        em.flush()
        return jdbc.queryForObject("SELECT payment_status FROM appointments WHERE id = ?", String::class.java, v)!!
    }

    // ---------- HTTP ----------

    private fun role(email: String) = when (email) {
        RECEPTIONIST, CLINIC_ADMIN -> "CLINIC_STAFF"
        PATIENT, PATIENT2 -> "PATIENT"
        else -> "DOCTOR"
    }

    private val tokens = mutableMapOf<String, String>()

    /** One signed token and session row per account and test. */
    private fun auth(email: String): String = tokens.getOrPut(email) {
        val userId = fx.userId(email)
        val issued = jwt.generate(userId, email, role(email))
        jdbc.update("INSERT INTO user_sessions (user_id, token_jti, expires_at) VALUES (?, ?, now() + interval '1 hour')", userId, issued.jti)
        "Bearer ${issued.token}"
    }

    private fun send(who: String, request: AbstractMockHttpServletRequestBuilder<*>): MockHttpServletResponse =
        mockMvc.perform(request.header("Authorization", auth(who))).andReturn().response

    private fun read(who: String, path: String, expected: Int = 200): String {
        val r = send(who, get(path))
        assertEquals(expected, r.status, "$path: ${r.contentAsString}")
        return r.contentAsString
    }

    /** A POST with a fresh `Idempotency-Key`, flushed after so the JDBC reads that follow see it. */
    private fun write(who: String, path: String, body: String): MockHttpServletResponse = send(
        who,
        post(path).contentType(MediaType.APPLICATION_JSON).content(body).header("Idempotency-Key", "be-int-${UUID.randomUUID()}"),
    ).also { em.flush() }

    private val finance get() = "/api/clinics/${clinic()}/finance"
    private fun history(query: String) = read(OWNER, "$finance/payment-history?$query")
    private fun insights(query: String) = read(OWNER, "$finance/insights?$query")
    private fun refund(who: String, ref: String, body: String) = write(who, "$finance/payment-history/$ref/refunds", body)

    private fun String.read(path: String): Any? = JsonPath.read<Any?>(this, path)
    private fun String.long(path: String): Long = (read(path) as Number).toLong()
    private fun String.rows(path: String): List<Map<String, Any?>> = JsonPath.read(this, path)
    private fun Map<String, Any?>.long(key: String): Long = (getValue(key) as Number).toLong()

    /** History's collected for [currency] over the filter; 0 when the filter holds none of it. */
    private fun historyCollected(json: String, currency: String): Long =
        json.rows("$.totals[?(@.currency == '$currency')]").singleOrNull()?.long("collectedMinor") ?: 0L

    /** Insights `toApprove.totals` entry of [currency] as (count, amount); (0, 0) when absent. */
    private fun toApprove(json: String, currency: String): Pair<Long, Long> =
        json.rows("$.toApprove.totals[?(@.currency == '$currency')]").singleOrNull()?.let { it.long("count") to it.long("amountMinor") } ?: (0L to 0L)

    /** Books a free weekday slot of seed doctor 1 three weeks ahead, as the receptionist, with [serviceId]. */
    private fun deskBooking(serviceId: Long): MockHttpServletResponse {
        val zone = clinicZone()
        var day = LocalDate.now(zone).plusDays(21)
        while (day.dayOfWeek.value > 5) day = day.plusDays(1)
        val start = day.atTime(10, 0).atZone(zone).toInstant()
        val body = """{"startAt":"$start","slotMinutes":30,"patientId":${profileOf(PATIENT)},"isVideo":false,""" +
            """"resourceDoctorId":${doctorProfileId(OWNER)},"serviceId":$serviceId}"""
        return send(RECEPTIONIST, post("/api/schedule/book").contentType(MediaType.APPLICATION_JSON).content(body)).also { em.flush() }
    }

    // ---------- test 1 ----------

    /** What the steps of test 1 hand on: the visit, its price, its payment and the baselines of step 1. */
    private class Trip(
        val v: Long,
        val a: Long,
        val currency: String,
        val ref: String,
        val paidOn: String,
        val h0: Long,
        val insights0: String,
    ) {
        val i0: Long get() = (JsonPath.read<Any>(insights0, "$.collected.collectedMinor") as Number).toLong()
    }

    /** The stored file of step 15; deleted after the transaction (the store may be a network call). */
    private var receiptKey: String? = null

    @Test
    fun `a desk-booked visit travels from booking to the patient's refund notice`() {
        try {
            rolledBack {
                val trip = bookAndConfirm()
                readAfterConfirm(trip)
                val firstRefundId = refundPartAndNotify(trip)
                refundTheRest(trip, firstRefundId)
            }
        } finally {
            receiptKey?.let(receipts::discardFile)
        }
    }

    /** Steps 1 to 5. */
    private fun bookAndConfirm(): Trip {
        val service = jdbc.queryForObject(
            "SELECT id FROM doctor_services WHERE doctor_id = ? AND title = 'Follow-up visit' ORDER BY id LIMIT 1", Long::class.java, doctorProfileId(OWNER),
        )!!
        val currency = jdbc.queryForObject("SELECT currency FROM doctor_service_prices WHERE service_id = ? ORDER BY id LIMIT 1", String::class.java, service)!!

        // 1. Baseline (owner)
        val h0 = historyCollected(history("period=30d&size=100"), currency)
        val insights0 = insights("period=30d&currency=$currency")
        val i0 = insights0.long("$.collected.collectedMinor")
        val t0Count = insights0.long("$.toApprove.count")
        val t0 = toApprove(insights0, currency)
        assertEquals(h0, i0, "History and Insights start equal")

        // 2. Desk booking with a service (receptionist)
        val booked = deskBooking(service)
        assertEquals(200, booked.status, booked.contentAsString)
        val v = booked.contentAsString.long("$.id")
        val a = booked.contentAsString.long("$.paymentAmountMinor")
        assertEquals("PAY_IN_CLINIC", booked.contentAsString.read("$.paymentStatus"))
        assertEquals(currency, booked.contentAsString.read("$.paymentCurrency"))
        assertEquals(service, booked.contentAsString.long("$.serviceId"))
        assertEquals(
            a, jdbc.queryForObject("SELECT amount_minor FROM doctor_service_prices WHERE service_id = ? ORDER BY id LIMIT 1", Long::class.java, service),
        )
        assertTrue(a > R, "the service price must exceed the first refund")
        // The confirm route refuses a future clinic day: move the visit to a reached one, as BE-W13's tests do.
        jdbc.update("UPDATE appointments SET start_at = now() - interval '5 minutes', end_at = now() + interval '25 minutes' WHERE id = ?", v)
        em.clear()

        // 3. Approvals (owner)
        val queue = read(OWNER, "$finance/approvals?size=200")
        val row = queue.rows("$.content[?(@.appointmentId == $v)]").single()
        assertEquals(a, row.long("priceMinor"))
        assertEquals(currency, row["currency"])
        val insights3 = insights("period=30d&currency=$currency")
        assertEquals(t0Count + 1, insights3.long("$.toApprove.count"))
        assertEquals(t0.first + 1 to t0.second + a, toApprove(insights3, currency))

        // 4. Confirm (receptionist)
        val confirmed = write(RECEPTIONIST, "$finance/appointments/$v/confirm-payment", """{"amountMinor":$a,"method":"CASH"}""")
        assertEquals(200, confirmed.status, confirmed.contentAsString)
        val ref = confirmed.contentAsString.read("$.paymentRef") as String
        assertTrue(Regex("PAY-\\d+").matches(ref), ref)
        val paidOn = Instant.parse(confirmed.contentAsString.read("$.paidAt") as String).atZone(clinicZone()).toLocalDate().toString()
        assertEquals(LocalDate.now(clinicZone()).toString(), paidOn, "confirmed today in the clinic zone")

        // 5. Approvals again (owner)
        assertEquals(emptyList<Any>(), read(OWNER, "$finance/approvals?size=200").rows("$.content[?(@.appointmentId == $v)]"))
        return Trip(v, a, currency, ref, paidOn, h0, insights0)
    }

    /** Steps 6 to 8. */
    private fun readAfterConfirm(trip: Trip) = with(trip) {
        // 6. History list and detail (owner)
        val found = history("q=$ref&size=100")
        val line = found.rows("$.content[*]").single()
        assertEquals(ref, line["ref"])
        assertEquals("CLINIC", line["channel"])
        assertEquals("PAID", line["status"])
        assertEquals("CASH", line["clinicMethod"])
        assertEquals(a, line.long("amountMinor"))
        assertEquals(a, line.long("collectedMinor"))
        assertEquals(profileOf(PATIENT), line.long("patientId"))
        assertEquals(doctorProfileId(OWNER), line.long("doctorId"))
        assertEquals("Follow-up visit", line["serviceTitle"])
        assertEquals(v, line.long("appointmentId"))
        assertEquals(false, line["hasReceipt"])
        val detail = read(OWNER, "$finance/payment-history/$ref")
        assertEquals(fx.userId(RECEPTIONIST), detail.long("$.confirmedByUserId"))
        assertEquals(a, detail.long("$.refundableMinor"))
        assertEquals(listOf("CLINIC"), detail.read("$.refundRoutes"))
        assertEquals(true, detail.read("$.canAttachReceipt"))
        assertNull(detail.read("$.receipt"))
        assertEquals(listOf("CONFIRMED"), detail.read("$.events[*].type"))
        assertEquals(h0 + a, historyCollected(history("period=30d&size=100"), currency))

        // 7. Insights (owner)
        val insights7 = insights("period=30d&currency=$currency")
        assertEquals(i0 + a, insights7.long("$.collected.collectedMinor"))
        assertEquals(insights0.long("$.clinic.collectedMinor") + a, insights7.long("$.clinic.collectedMinor"))
        for (key in listOf("paymentCount", "grossMinor", "refundedMinor", "refundCount", "collectedMinor")) {
            assertEquals(insights0.long("$.app.$key"), insights7.long("$.app.$key"), "app $key unchanged")
        }
        val byService = insights7.rows("$.byService.items[?(@.serviceTitle == 'Follow-up visit')]").single()
        assertTrue(byService.long("clinicCollectedMinor") >= a, byService.toString())

        // 8. A receptionist reads History
        val refused = send(RECEPTIONIST, get("$finance/payment-history?period=30d"))
        assertEquals(403, refused.status)
        assertEquals("FORBIDDEN", refused.contentAsString.read("$.code"))
        assertEquals("FINANCE_ADMIN_REQUIRED", refused.contentAsString.read("$.reason"))
    }

    /** Steps 9 to 13; returns the refund's id. */
    private fun refundPartAndNotify(trip: Trip): Long = with(trip) {
        // The notice is checked word for word below, in English.
        em.flush()
        jdbc.update("UPDATE patient_profiles SET language = 'en' WHERE id = ?", profileOf(PATIENT))
        em.clear()

        // 9. Refund (clinic admin)
        val first = refund(CLINIC_ADMIN, ref, """{"amountMinor":$R,"reasonCode":"OVERCHARGE","note":"be-int desk note"}""")
        assertEquals(201, first.status, first.contentAsString)
        assertEquals(setOf("refundId", "paymentRef", "refundableMinor"), JsonPath.read<Map<String, Any>>(first.contentAsString, "$").keys)
        assertEquals(ref, first.contentAsString.read("$.paymentRef"))
        assertEquals(a - R, first.contentAsString.long("$.refundableMinor"))
        val firstRefundId = first.contentAsString.long("$.refundId")

        // 10. History and Insights (owner)
        assertEquals(h0 + a - R, historyCollected(history("period=30d&size=100"), currency))
        val insights10 = insights("period=30d&currency=$currency")
        assertEquals(i0 + a - R, insights10.long("$.collected.collectedMinor"))
        assertEquals(insights0.long("$.collected.refundCount") + 1, insights10.long("$.collected.refundCount"))
        val partly = history("q=$ref&size=100").rows("$.content[*]").single()
        assertEquals("PARTIALLY_REFUNDED", partly["status"])
        assertEquals(R, partly.long("refundedMinor"))
        val detail10 = read(OWNER, "$finance/payment-history/$ref")
        assertEquals(listOf(R), detail10.rows("$.refunds[*]").map { it.long("amountMinor") })
        assertEquals(listOf("CONFIRMED", "REFUNDED"), detail10.read("$.events[*].type"))

        // 11. Patient list (patient 1)
        val mine = read(PATIENT, "/api/patients/me/payments")
        assertEquals(true, mine.read("$.last"))
        val mineRow = mine.rows("$.content[?(@.ref == '$ref')]").single()
        assertEquals("CLINIC", mineRow["channel"])
        assertEquals("PARTIALLY_REFUNDED", mineRow["status"])
        assertEquals(a, mineRow.long("amountMinor"))
        assertEquals(R, mineRow.long("refundedMinor"))
        assertEquals(paidOn, mineRow["paidOn"])
        assertEquals(false, mineRow["isVideo"])
        assertEquals(false, mineRow["refundDue"])
        assertEquals(listOf(ref), read(PATIENT, "/api/patients/me/payments?filter=REFUNDS").read("$.content[?(@.ref == '$ref')].ref"))
        assertEquals(emptyList<Any>(), read(PATIENT, "/api/patients/me/payments?filter=PAYMENTS").read("$.content[?(@.ref == '$ref')]"))

        // 12. Patient detail
        val clinicName = jdbc.queryForObject("SELECT name FROM clinics WHERE id = ?", String::class.java, clinic())!!
        val mineDetail = read(PATIENT, "/api/patients/me/payments/$ref")
        val given = mineDetail.rows("$.refunds[*]").single()
        assertEquals(R, given.long("amountMinor"))
        assertEquals("CLINIC", given["route"])
        assertEquals("REFUNDED", given["status"])
        assertEquals(LocalDate.now(clinicZone()).toString(), given["refundedOn"], "refunded today in the clinic zone")
        assertEquals(Instant.parse(given["refundedAt"] as String).atZone(clinicZone()).toLocalDate().toString(), given["refundedOn"])
        assertEquals("OVERCHARGE", given["reasonCode"])
        assertFalse(given.containsKey("note"))
        assertFalse(mineDetail.contains("be-int desk note"))
        assertFalse(mineDetail.contains("\"note\"") || mineDetail.contains("\"reference\""), mineDetail)
        assertEquals(clinicName, mineDetail.read("$.payeeName"))
        assertNull(mineDetail.read("$.receipt"))

        // 13. Notification (patient 1): counted by refund id, never by type
        val inbox = read(PATIENT, "/api/notifications")
        val item = inbox.rows("$[?(@.paymentRefundId == $firstRefundId)]").single()
        assertEquals("PAYMENT_REFUND_ISSUED", item["type"])
        assertEquals(ref, item["paymentRef"])
        assertEquals(v, item.long("appointmentId"))
        @Suppress("UNCHECKED_CAST")
        val refundData = item.getValue("refund") as Map<String, Any?>
        assertEquals(R, refundData.long("amountMinor"))
        assertEquals(
            mapOf("currency" to currency, "route" to "CLINIC", "providerName" to null, "payeeName" to clinicName, "reasonCode" to "OVERCHARGE"),
            refundData - "amountMinor",
        )
        assertEquals("Refund issued", item["title"])
        assertEquals("$clinicName refunded $R_TEXT $currency for Follow-up visit. The clinic returned it to you directly.", item["message"])
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM notifications WHERE payment_refund_id = ?", Int::class.java, firstRefundId))
        firstRefundId
    }

    /** Steps 14 and 15. */
    private fun refundTheRest(trip: Trip, firstRefundId: Long) = with(trip) {
        // 14. Refund the rest (owner)
        val rest = refund(OWNER, ref, """{"amountMinor":${a - R}}""")
        assertEquals(201, rest.status, rest.contentAsString)
        assertEquals(0L, rest.contentAsString.long("$.refundableMinor"))
        assertEquals("REFUNDED", paymentStatusOf(v))
        val appointments = read(PATIENT, "/api/patients/me/appointments")
        assertEquals(listOf("REFUNDED"), appointments.read("$[?(@.id == $v)].paymentStatus"))
        assertEquals(h0, historyCollected(history("period=30d&size=100"), currency))
        assertEquals(i0, insights("period=30d&currency=$currency").long("$.collected.collectedMinor"))
        assertEquals(emptyList<Any>(), read(OWNER, "$finance/approvals?size=200").rows("$.content[?(@.appointmentId == $v)]"))
        val again = write(RECEPTIONIST, "$finance/appointments/$v/confirm-payment", """{"amountMinor":$a,"method":"CASH"}""")
        assertEquals(409, again.status, again.contentAsString)
        assertEquals("PAYMENT_NOT_CONFIRMABLE", again.contentAsString.read("$.code"))
        assertEquals("NOT_PAY_IN_CLINIC", again.contentAsString.read("$.reason"))
        val restRefundId = rest.contentAsString.long("$.refundId")
        assertEquals(
            listOf(firstRefundId, restRefundId).sorted(),
            jdbc.queryForList("SELECT payment_refund_id FROM notifications WHERE payment_ref = ? ORDER BY payment_refund_id", Long::class.java, ref),
        )

        // 15. Another patient asks for PAY-n. A receipt is uploaded first (D18: also after confirming), so the owner
        // downloads it and the 404 comes from the ownership check, not from a missing file.
        val bytes = "%PDF-1.4 be-int receipt".toByteArray()
        val file = MockMultipartFile("file", "scan.pdf", "application/pdf", bytes)
        val upload = send(RECEPTIONIST, multipart("$finance/payment-history/$ref/receipt").file(file))
        assertEquals(200, upload.status, upload.contentAsString)
        em.flush()
        receiptKey = jdbc.queryForObject(
            "SELECT r.file_path FROM clinic_payment_receipts r JOIN treatment_plan_payments p ON p.id = r.payment_id WHERE p.payment_number = ?",
            String::class.java, ref.removePrefix("PAY-").toLong(),
        )
        val own = send(PATIENT, get("/api/patients/me/payments/$ref/receipt"))
        assertEquals(200, own.status)
        assertArrayEquals(bytes, own.contentAsByteArray)
        for (suffix in listOf("", "/receipt")) read(PATIENT2, "/api/patients/me/payments/$ref$suffix", expected = 404)
    }

    // ---------- test 2 ----------

    @Test
    fun `a refund lowers Insights and History the same way`() = rolledBack {
        val statuses = listOf(PaymentLineStatus.PAID, PaymentLineStatus.PARTIALLY_REFUNDED, PaymentLineStatus.REFUNDED)
        assertEquals(emptyList<Any>(), ledger.totals(LineFilter().clinic(clinic()).statuses(statuses)), "the seed clinic must start with no payment lines")
        val owner = fx.userId(OWNER)
        val d1 = doctorProfileId(OWNER)
        val d2 = doctorProfileId(DOCTOR2)
        // Inside both 30d and mtd, also in the first hour of a month.
        val mtdFrom = Instant.parse(insights("period=mtd").read("$.period.from") as String)
        fun at(hours: Long) = maxOf(Instant.now().minus(hours, HOURS), mtdFrom.plusSeconds(60 * hours))
        fun visit(service: String, doctorId: Long, hours: Long): Long =
            fx.visit(service, at(hours)).also { jdbc.update("UPDATE appointments SET doctor_id = ? WHERE id = ?", doctorId, it) }

        val app1 = fx.onlinePayment(clinic(), visit("Consultation", d1, 1), 100_000, paidAt = at(1))
        fx.onlinePayment(clinic(), visit("Follow-up", d2, 2), 5_000, currency = "USD", paidAt = at(2))
        fx.settlement(clinic(), visit("Follow-up", d1, 3), 200_000, recordedAt = at(3), byUserId = owner)
        val clinic2 = fx.settlement(clinic(), visit("Consultation", d2, 4), 150_000, recordedAt = at(4), byUserId = owner)
        em.flush()

        // filter → (UZS payments, UZS gross, UZS refunds it sees): the refunds are 30 000 of app1 (doctor 1, app) and all
        // 150 000 of clinic2 (doctor 2, clinic); the USD payment (doctor 2, app) is in no UZS figure.
        val expected = mapOf(
            "" to Triple(3L, 450_000L, 180_000L),
            "&doctorId=$d1" to Triple(2L, 300_000L, 30_000L),
            "&doctorId=$d2" to Triple(1L, 150_000L, 150_000L),
            "&channel=APP" to Triple(1L, 100_000L, 30_000L),
            "&channel=CLINIC" to Triple(2L, 350_000L, 150_000L),
        )
        val keys = listOf("paymentCount", "grossMinor", "refundedMinor", "collectedMinor")
        fun figures(): Map<Pair<String, String>, Map<String, Long>> = listOf("30d", "mtd").flatMap { period ->
            expected.keys.map { filter ->
                val query = "period=$period$filter"
                val kpi = insights(query)
                assertEquals("UZS", kpi.read("$.currency"), query)
                val uzs = history("$query&size=100").rows("$.totals[?(@.currency == 'UZS')]").single()
                for (key in keys) assertEquals(uzs.long(key), kpi.long("$.collected.$key"), "$key $query")
                (query to filter) to keys.associateWith { uzs.long(it) }
            }
        }.toMap()
        fun usd() = historyCollected(history("period=30d&size=100"), "USD") to insights("period=30d&currency=USD").long("$.collected.collectedMinor")

        val before = figures()
        val usdBefore = usd()
        assertEquals(5_000L to 5_000L, usdBefore)
        for ((ref, amount) in listOf("PAY-${fx.numberOf(ONLINE, app1)}" to 30_000L, "PAY-${fx.numberOf(LEDGER, clinic2)}" to 150_000L)) {
            val r = refund(OWNER, ref, """{"amountMinor":$amount}""")
            assertEquals(201, r.status, r.contentAsString)
        }
        val after = figures()

        // Both fell by exactly the refunds the filter sees; the payment counts and gross did not move.
        for ((point, old) in before) {
            val (count, gross, fall) = expected.getValue(point.second)
            assertEquals(mapOf("paymentCount" to count, "grossMinor" to gross, "refundedMinor" to 0L, "collectedMinor" to gross), old, point.first)
            val new = after.getValue(point)
            assertEquals(mapOf("paymentCount" to count, "grossMinor" to gross, "refundedMinor" to fall, "collectedMinor" to gross - fall), new, point.first)
        }
        assertEquals(usdBefore, usd(), "the USD payment never moves")
    }
}
