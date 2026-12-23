package com.shifa.payments

import com.jayway.jsonpath.JsonPath
import com.shifa.ApplicationContextTest
import com.shifa.payments.application.ClinicPaymentHistoryService
import com.shifa.payments.domain.PaymentLineSource
import com.shifa.payments.domain.PaymentLineSource.LEDGER
import com.shifa.payments.domain.PaymentLineSource.ONLINE
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import com.shifa.shared.security.JwtService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit.DAYS
import java.time.temporal.ChronoUnit.HOURS

/**
 * BE-R3: Finances › History list and payment detail, through MockMvc with signed tokens. Every test is rolled back
 * and first asserts that the seed clinic holds no payment line, so a dirty database fails loudly.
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
class ClinicPaymentHistoryIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwt: JwtService
    @Autowired lateinit var ledger: PaymentLedgerJdbc

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()

        const val OWNER = "seed.doctor1@shifa.dev"
        val CLINIC_STATUSES = listOf(PaymentLineStatus.PAID, PaymentLineStatus.PARTIALLY_REFUNDED, PaymentLineStatus.REFUNDED)
    }

    private val fx by lazy { PaymentLedgerFixtures(jdbc) }

    private fun rolledBack(block: () -> Unit) = TransactionTemplate(tx).executeWithoutResult { status ->
        status.setRollbackOnly()
        val seedTotals = ledger.totals(LineFilter().clinic(clinic()).statuses(CLINIC_STATUSES))
        assertEquals(emptyList<Any>(), seedTotals, "the seed clinic must start with no payment lines")
        block()
    }

    // ---------- data ----------

    private fun clinic(): Long = fx.seedClinicId()
    private fun owner(): Long = fx.userId(OWNER)
    private fun doctorProfileId(email: String): Long = jdbc.queryForObject(
        "SELECT d.id FROM doctor_profiles d JOIN users u ON u.id = d.user_id WHERE u.email = ?", Long::class.java, email,
    )!!

    private fun otherClinic(): Long = jdbc.queryForObject("INSERT INTO clinics (name) VALUES ('BE-R3 other clinic') RETURNING id", Long::class.java)!!

    /** A visit of `seed.doctor1`, or of [doctorEmail], optionally of the seed patient called [patientName]. */
    private fun visit(
        service: String? = "Consultation",
        doctorEmail: String? = null,
        patientName: String? = null,
        start: Instant = Instant.now().minus(2, HOURS),
    ): Long {
        val seedCopy = fx.visit(service, start)
        val id = doctorEmail?.let { fx.cloneAppointment(seedCopy, start, service, doctorProfileId(it)) } ?: seedCopy
        patientName?.let {
            jdbc.update("UPDATE appointments SET patient_id = (SELECT id FROM patient_profiles WHERE full_name = ? ORDER BY id LIMIT 1) WHERE id = ?", it, id)
        }
        return id
    }

    private fun online(amount: Long, paidAt: Instant = Instant.now().minus(1, HOURS), currency: String = "UZS", gateway: String = "CLICK", v: Long = visit()) =
        fx.onlinePayment(clinic(), v, amount, currency = currency, gateway = gateway, paidAt = paidAt)

    private fun desk(
        amount: Long,
        paidAt: Instant = Instant.now().minus(1, HOURS),
        v: Long = visit(),
        service: String? = null,
        reference: String? = null,
        memo: String? = null,
    ) =
        fx.settlement(clinic(), v, amount, recordedAt = paidAt, byUserId = owner(), serviceTitle = service, reference = reference, memo = memo)

    private fun number(source: PaymentLineSource, id: Long) = fx.numberOf(source, id)

    // ---------- HTTP ----------

    private fun bearer(email: String, role: String): String {
        val userId = fx.userId(email)
        val issued = jwt.generate(userId, email, role)
        jdbc.update("INSERT INTO user_sessions (user_id, token_jti, expires_at) VALUES (?, ?, now() + interval '1 hour')", userId, issued.jti)
        return "Bearer ${issued.token}"
    }

    private val ownerAuth by lazy { bearer(OWNER, "DOCTOR") }

    private fun call(path: String, auth: String = ownerAuth, vararg vars: Any): MockHttpServletResponse = mockMvc.perform(
        get(path, *vars).header("Authorization", auth)
            // its own address bucket: the general limit is per address and per user
            .header("X-Forwarded-For", "10.98.${(0..250).random()}.${(1..250).random()}"),
    ).andReturn().response

    private fun history(query: String = "", auth: String = ownerAuth): String {
        val r = call("/api/clinics/${clinic()}/finance/payment-history?$query", auth)
        assertEquals(200, r.status, r.contentAsString)
        return r.contentAsString
    }

    private fun detail(ref: String): MockHttpServletResponse = call("/api/clinics/{c}/finance/payment-history/{ref}", ownerAuth, clinic(), ref)

    private fun String.read(path: String): Any? = JsonPath.read<Any?>(this, path)
    private fun String.long(path: String): Long = (read(path) as Number).toLong()
    private fun String.refs(): List<String> = JsonPath.read(this, "$.content[*].ref")

    /** Every row of the filter, walking pages of [size]. */
    private fun allRows(query: String, size: Int, auth: String = ownerAuth): List<Map<String, Any?>> {
        val first = history("$query&size=$size", auth = auth)
        return (0 until first.long("$.totalPages")).flatMap { page ->
            JsonPath.read<List<Map<String, Any?>>>(history("$query&size=$size&page=$page", auth = auth), "$.content[*]")
        }
    }

    private fun allRefs(query: String, size: Int): List<String> = allRows(query, size).map { it["ref"] as String }

    /** Currency → collected, summed over the rows of every page (pages of 2). */
    private fun rowCollectedByCurrency(query: String): Map<String, Long> {
        val pages = history("$query&size=2").long("$.totalPages")
        return (0 until pages).flatMap { page ->
            val json = history("$query&size=2&page=$page")
            JsonPath.read<List<Map<String, Any>>>(json, "$.content[*]")
        }.groupBy({ it["currency"] as String }, { (it["collectedMinor"] as Number).toLong() }).mapValues { it.value.sum() }
    }

    private fun totalsByCurrency(json: String): Map<String, Long> =
        JsonPath.read<List<Map<String, Any>>>(json, "$.totals[*]").associate { it["currency"] as String to (it["collectedMinor"] as Number).toLong() }

    // ---------- list ----------

    @Test
    fun `the owner gets a page object with totals`() = rolledBack {
        val a = online(100_000)
        desk(200_000, paidAt = Instant.now().minus(2, HOURS))
        val json = history()
        assertEquals(2L, json.long("$.totalElements"))
        assertEquals(1L, json.long("$.totalPages"))
        assertEquals(0L, json.long("$.number"))
        assertEquals(12L, json.long("$.size"))
        assertEquals("Asia/Tashkent", json.read("$.timeZone"))
        assertNull(json.read("$.from"))
        assertNull(json.read("$.to"))
        assertEquals(listOf("PAY-${number(ONLINE, a)}"), json.refs().take(1), "newest first by default")
        assertEquals("UZS", json.read("$.totals[0].currency"))
        assertEquals(2L, json.long("$.totals[0].paymentCount"))
        assertEquals(300_000L, json.long("$.totals[0].grossMinor"))
        assertEquals(300_000L, json.long("$.totals[0].collectedMinor"))
        val app = "$.content[0]"
        assertEquals("APP", json.read("$app.channel"))
        assertEquals("CLICK", json.read("$app.providerCode"))
        assertEquals("Click", json.read("$app.providerName"))
        assertNull(json.read("$app.clinicMethod"))
        assertEquals("CLINIC", json.read("$.content[1].channel"))
        assertEquals("CASH", json.read("$.content[1].clinicMethod"))
        assertNull(json.read("$.content[1].providerCode"))
        assertNotNull(json.read("$app.patientName"))
        assertNotNull(json.read("$app.doctorName"))
    }

    @Test
    fun `a payment appears exactly once across all pages`() = rolledBack {
        val v = visit()
        val ids = listOf(online(1_000), online(2_000, gateway = "STRIPE"), online(3_000)).map { number(ONLINE, it) } +
            listOf(desk(4_000), desk(5_000)).map { number(LEDGER, it) }
        fx.mirrorPair(clinic(), fx.patientOf(v), 6_000)
        fx.deskPlanPayment(clinic(), fx.patientOf(v), 7_000)
        val refs = allRefs("", 2)
        assertEquals(5, refs.size)
        assertEquals(ids.map { "PAY-$it" }.toSet(), refs.toSet())
    }

    @Test
    fun `the footer totals equal the sum of the rows of all pages for the same filters`() = rolledBack {
        online(10_000)
        online(20_000, currency = "USD")
        val partly = desk(30_000)
        fx.refund(LEDGER, partly, 5_000, owner())
        online(40_000, v = visit(doctorEmail = "seed.doctor2@shifa.dev"))
        for (query in listOf("", "channel=CLINIC", "doctorId=${doctorProfileId("seed.doctor2@shifa.dev")}", "status=PAID")) {
            assertEquals(totalsByCurrency(history(query)), rowCollectedByCurrency(query), query)
        }
    }

    @Test
    fun `filters by channel, status, doctor and period narrow rows and totals together`() = rolledBack {
        val a = number(ONLINE, online(100_000, paidAt = Instant.now().minus(2, DAYS)))
        val bId = desk(200_000, paidAt = Instant.now().minus(1, DAYS))
        fx.refund(LEDGER, bId, 50_000, owner())
        val doctor2 = "seed.doctor2@shifa.dev"
        val c = number(ONLINE, online(300_000, paidAt = Instant.now().minus(40, DAYS), gateway = "STRIPE", v = visit(doctorEmail = doctor2)))
        val dId = desk(400_000, paidAt = Instant.now().minus(3, HOURS), v = visit(doctorEmail = doctor2))
        fx.refund(LEDGER, dId, 400_000, owner())
        val b = number(LEDGER, bId)
        val d = number(LEDGER, dId)

        fun refsOf(query: String) = history(query).refs().toSet()

        val clinicOnly = history("channel=CLINIC")
        assertEquals(setOf("PAY-$b", "PAY-$d"), clinicOnly.refs().toSet())
        assertEquals(600_000L, clinicOnly.long("$.totals[0].grossMinor"))
        assertEquals(450_000L, clinicOnly.long("$.totals[0].refundedMinor"))
        assertEquals(150_000L, clinicOnly.long("$.totals[0].collectedMinor"))
        assertEquals(setOf("PAY-$a", "PAY-$c"), refsOf("channel=APP"))
        assertEquals(setOf("PAY-$a", "PAY-$c"), refsOf("status=PAID"))
        assertEquals(setOf("PAY-$b"), refsOf("status=PARTIALLY_REFUNDED"))
        assertEquals(setOf("PAY-$d"), refsOf("status=REFUNDED"))
        val none = history("status=PAID&channel=CLINIC")
        assertEquals(0L, none.long("$.totalElements"))
        assertEquals(0L, none.long("$.totalPages"))
        assertEquals(emptyList<Any>(), none.read("$.totals"))
        assertEquals(setOf("PAY-$c", "PAY-$d"), refsOf("doctorId=${doctorProfileId(doctor2)}"))
        val last30 = history("period=30d")
        assertEquals(setOf("PAY-$a", "PAY-$b", "PAY-$d"), last30.refs().toSet())
        assertEquals(700_000L, last30.long("$.totals[0].grossMinor"))
        assertNotNull(last30.read("$.from"))
        assertNotNull(last30.read("$.to"))
    }

    @Test
    fun `period bounds use the clinic time zone`() = rolledBack {
        // A zone west of UTC, unlike the Asia/Tashkent default and fallback: a hard-coded zone would put the bounds elsewhere.
        val zone = ZoneId.of("America/New_York")
        jdbc.update("UPDATE clinics SET time_zone = ? WHERE id = ?", zone.id, clinic())
        val firstOfMonth = LocalDate.now(zone).withDayOfMonth(1)
        val inside = number(ONLINE, online(1_000, paidAt = firstOfMonth.atTime(0, 30).atZone(zone).toInstant()))
        online(2_000, paidAt = firstOfMonth.minusDays(1).atTime(23, 30).atZone(zone).toInstant())
        val json = history("period=mtd")
        assertEquals(listOf("PAY-$inside"), json.refs())
        assertEquals("America/New_York", json.read("$.timeZone"))
        assertEquals(firstOfMonth.atStartOfDay(zone).toInstant(), Instant.parse(json.read("$.from") as String))
    }

    @Test
    fun `search by PAY number with and without hash`() = rolledBack {
        val n = number(ONLINE, online(1_000))
        online(2_000)
        for (q in listOf("PAY-$n", "#PAY-$n", "pay-$n", "$n")) {
            val r = call("/api/clinics/{c}/finance/payment-history?q={q}", ownerAuth, clinic(), q)
            assertEquals(listOf("PAY-$n"), r.contentAsString.refs(), q)
        }
    }

    @Test
    fun `search by patient name`() = rolledBack {
        val n = number(LEDGER, desk(1_000, v = visit(patientName = "Sardor Ismoilov")))
        online(2_000, v = visit(patientName = "Malika Tursunova"))
        assertEquals(listOf("PAY-$n"), history("q=sardor").refs())
    }

    @Test
    fun `search by service`() = rolledBack {
        val app = number(ONLINE, online(1_000, v = visit("Dental cleaning")))
        val desk = number(LEDGER, desk(2_000, service = "Dental X-ray"))
        online(3_000, v = visit("Cardiology"))
        assertEquals(setOf("PAY-$app", "PAY-$desk"), history("q=dental").refs().toSet())
    }

    @Test
    fun `sorting by every key is accepted and stable`() = rolledBack {
        val now = Instant.now()
        val patients = listOf("Malika Tursunova", "Aziz Rahimov", "Sardor Ismoilov", "Jasur Aliyev", "Gulnora Yusupova")
        val services = listOf("Echo", "Biopsy", "Dental", "Allergy", "Cardio")
        val amounts = listOf(5_000L, 1_000L, 4_000L, 2_000L, 3_000L)
        val paidHoursAgo = listOf(3L, 1L, 5L, 2L, 4L)
        val startHoursAgo = listOf(10L, 30L, 20L, 50L, 40L)
        val ids = (0 until 5).map { i ->
            val v = visit(services[i], patientName = patients[i], start = now.minus(startHoursAgo[i], HOURS))
            val paidAt = now.minus(paidHoursAgo[i], HOURS)
            if (i % 2 == 0) online(amounts[i], paidAt = paidAt, v = v) else desk(amounts[i], paidAt = paidAt, v = v)
        }
        fx.refund(ONLINE, ids[2], 1_000, owner()) // partly refunded
        fx.refund(LEDGER, ids[3], 2_000, owner()) // refunded

        val keys: Map<String, (Map<String, Any?>) -> Comparable<*>> = mapOf(
            "paidAt" to { r -> Instant.parse(r["paidAt"] as String) },
            "ref" to { r -> (r["number"] as Number).toLong() },
            "patient" to { r -> r["patientName"] as String },
            "appointment" to { r -> Instant.parse(r["appointmentStartAt"] as String) },
            "service" to { r -> r["serviceTitle"] as String },
            "amount" to { r -> (r["amountMinor"] as Number).toLong() },
            "channel" to { r -> r["channel"] as String },
            "status" to { r -> r["status"] as String },
        )
        assertEquals(setOf("PAID", "PARTIALLY_REFUNDED", "REFUNDED"), allRows("", 5).map { it["status"] }.toSet())
        // The clinic admin walks the pages: its own per-user rate-limit bucket, apart from the owner's.
        val admin = bearer("seed.clinicadmin@shifa.dev", "CLINIC_STAFF")
        for ((key, value) in keys) {
            for (dir in listOf("asc", "desc")) {
                val rows = allRows("sort=$key&dir=$dir", 2, admin)
                assertEquals(5, rows.map { it["ref"] }.toSet().size, "$key $dir")
                @Suppress("UNCHECKED_CAST")
                val values = rows.map(value) as List<Comparable<Any>>
                assertEquals(if (dir == "asc") values.sorted() else values.sortedDescending(), values, "$key $dir")
            }
        }
    }

    @Test
    fun `an unknown sort key is 400`() = rolledBack {
        val bad = listOf(
            "sort=amountMinor", "dir=up", "period=ALL", "period=1y", "channel=IN_APP", "status=FAILED", "status=PARTLY_REFUNDED",
            "size=0", "size=101", "page=-1",
        )
        for (query in bad) {
            val r = call("/api/clinics/${clinic()}/finance/payment-history?$query")
            assertEquals(400, r.status, query)
            assertEquals("VALIDATION", r.contentAsString.read("$.code"), query)
        }
    }

    @Test
    fun `a failed or abandoned online payment is never listed`() = rolledBack {
        val failed = fx.onlinePayment(clinic(), visit(), 1_000, status = "FAILED", failureReason = "Payment failed")
        val clickError = fx.onlinePayment(clinic(), visit(), 1_000, status = "CANCELLED", failureReason = "Transaction cancelled")
        val abandoned = fx.onlinePayment(clinic(), visit(), 1_000, status = "CANCELLED", failureReason = "Checkout expired")
        val pending = fx.onlinePayment(clinic(), visit(), 1_000, status = "PENDING")
        val list = history()
        assertEquals(0L, list.long("$.totalElements"))
        assertEquals(emptyList<String>(), list.refs())
        for (id in listOf(failed, clickError, abandoned, pending)) assertEquals(404, detail("PAY-${number(ONLINE, id)}").status)
    }

    @Test
    fun `a payment of another clinic is not listed and its detail is 404`() = rolledBack {
        val other = otherClinic()
        val foreign = fx.onlinePayment(other, visit(), 1_000)
        val noClinic = fx.onlinePayment(null, visit(), 1_000)
        val list = history()
        assertEquals(0L, list.long("$.totalElements"))
        assertEquals(emptyList<String>(), list.refs())
        for (id in listOf(foreign, noClinic)) {
            val r = detail("PAY-${number(ONLINE, id)}")
            assertEquals(404, r.status)
            assertEquals("NOT_FOUND", r.contentAsString.read("$.code"))
            assertEquals("Payment not found", r.contentAsString.read("$.message"))
        }
        assertEquals(404, detail("not-a-ref").status)
    }

    // ---------- access ----------

    @Test
    fun `a doctor member, a receptionist, a staff member and a doctor of no clinic get 403`() = rolledBack {
        val ref = "PAY-${number(ONLINE, online(1_000))}"
        val refused = listOf(
            clinic() to bearer("seed.doctor2@shifa.dev", "DOCTOR"),
            clinic() to bearer("seed.receptionist@shifa.dev", "CLINIC_STAFF"),
            clinic() to bearer("seed.staff@shifa.dev", "CLINIC_STAFF"),
            otherClinic() to ownerAuth,
        )
        for ((clinicId, auth) in refused) {
            for (path in listOf("/api/clinics/$clinicId/finance/payment-history", "/api/clinics/$clinicId/finance/payment-history/$ref")) {
                val r = call(path, auth)
                assertEquals(403, r.status, path)
                assertEquals("FORBIDDEN", r.contentAsString.read("$.code"))
                assertEquals("FINANCE_ADMIN_REQUIRED", r.contentAsString.read("$.reason"))
                assertEquals("Finances is for clinic admins", r.contentAsString.read("$.message"))
            }
        }
    }

    @Test
    fun `the owner and the clinic admin get 200`() = rolledBack {
        val ref = "PAY-${number(LEDGER, desk(1_000))}"
        for (auth in listOf(ownerAuth, bearer("seed.clinicadmin@shifa.dev", "CLINIC_STAFF"))) {
            assertEquals(listOf(ref), history(auth = auth).refs())
            assertEquals(200, call("/api/clinics/${clinic()}/finance/payment-history/$ref", auth).status)
        }
    }

    // ---------- detail ----------

    @Test
    fun `detail shows refunds, refundable amount and events in time order`() = rolledBack {
        val now = Instant.now()
        val id = desk(100_000, paidAt = now.minus(5, HOURS))
        fx.refund(LEDGER, id, 20_000, owner(), createdAt = now.minus(1, HOURS), reasonCode = "OVERCHARGE", note = "Price fixed")
        fx.refund(LEDGER, id, 10_000, owner(), createdAt = now.minus(3, HOURS))
        fx.refund(LEDGER, id, 90_000, owner(), status = "FAILED", createdAt = now.minus(2, HOURS))
        val n = number(LEDGER, id)
        for (ref in listOf("PAY-$n", "pay-$n", "#PAY-$n", "$n")) assertEquals(200, detail(ref).status, ref)
        val json = detail("PAY-$n").contentAsString
        assertEquals("PARTIALLY_REFUNDED", json.read("$.status"))
        assertEquals(30_000L, json.long("$.refundedMinor"))
        assertEquals(70_000L, json.long("$.collectedMinor"))
        assertEquals(70_000L, json.long("$.refundableMinor"))
        assertEquals(listOf("CLINIC"), json.read("$.refundRoutes"))
        assertEquals(listOf(10_000L, 90_000L, 20_000L), JsonPath.read<List<Number>>(json, "$.refunds[*].amountMinor").map { it.toLong() })
        assertEquals(listOf("REFUNDED", "FAILED", "REFUNDED"), json.read("$.refunds[*].status"))
        assertEquals("OVERCHARGE", json.read("$.refunds[2].reasonCode"))
        assertEquals("Price fixed", json.read("$.refunds[2].note"))
        assertEquals(owner(), json.long("$.refunds[0].byUserId"))
        assertNotNull(json.read("$.refunds[0].byName"))
        assertEquals(listOf("CONFIRMED", "REFUNDED", "REFUNDED"), json.read("$.events[*].type"))
        assertEquals(listOf(100_000L, 10_000L, 20_000L), JsonPath.read<List<Number>>(json, "$.events[*].amountMinor").map { it.toLong() })
        val at = JsonPath.read<List<String>>(json, "$.events[*].at").map(Instant::parse)
        assertEquals(at.sorted(), at)

        fx.refund(LEDGER, id, 70_000, owner())
        val full = detail("PAY-$n").contentAsString
        assertEquals("REFUNDED", full.read("$.status"))
        assertEquals(0L, full.long("$.refundableMinor"))
        assertEquals(emptyList<String>(), full.read("$.refundRoutes"))
    }

    @Test
    fun `detail of a clinic payment shows who confirmed it, the reference and the note`() = rolledBack {
        val n = number(LEDGER, desk(50_000, reference = "R-77", memo = "Paid less, agreed with the doctor"))
        val json = detail("PAY-$n").contentAsString
        assertEquals("CLINIC", json.read("$.channel"))
        assertEquals(owner(), json.long("$.confirmedByUserId"))
        assertNotNull(json.read("$.confirmedByName"))
        assertEquals("R-77", json.read("$.reference"))
        assertEquals("Paid less, agreed with the doctor", json.read("$.note"))
        assertEquals("CONFIRMED", json.read("$.events[0].type"))
        assertEquals(owner(), json.long("$.events[0].byUserId"))
        val list = history()
        assertFalse(list.contains("Paid less"), "the list carries no note")
    }

    @Test
    fun `a user with a staff name and a doctor profile is shown by the staff name, as Approvals shows them`() = rolledBack {
        jdbc.update("UPDATE users SET staff_first_name = 'Desk', staff_last_name = 'Name' WHERE id = ?", owner())
        val id = desk(50_000)
        fx.refund(LEDGER, id, 10_000, owner())
        val json = detail("PAY-${number(LEDGER, id)}").contentAsString
        assertEquals("Desk Name", json.read("$.confirmedByName"))
        assertEquals("Desk Name", json.read("$.refunds[0].byName"))
        assertEquals(listOf("Desk Name", "Desk Name"), json.read("$.events[*].byName"))
    }

    @Test
    fun `a paid visit that was cancelled says refundDue on row and detail until it is fully refunded`() = rolledBack {
        val v = visit()
        val id = desk(50_000, v = v)
        val ref = "PAY-${number(LEDGER, id)}"
        fun row() = JsonPath.read<List<Boolean>>(history(), "$.content[?(@.ref == '$ref')].refundDue").single()
        fun inDetail() = detail(ref).contentAsString.read("$.refundDue")
        assertEquals(false, row())
        assertEquals(false, inDetail())
        jdbc.update("UPDATE appointments SET status = 'CANCELLED', refund_required = TRUE WHERE id = ?", v)
        assertEquals(true, row())
        assertEquals(true, inDetail())
        fx.refund(LEDGER, id, 50_000, owner())
        assertEquals(false, row())
        assertEquals(false, inDetail())
    }

    @Test
    fun `detail of a clinic payment with a receipt shows file name, type, size and upload time, and the row says hasReceipt`() = rolledBack {
        val id = desk(50_000)
        val receipt = "INSERT INTO clinic_payment_receipts (payment_id, file_path, content_type, size_bytes, uploaded_at) VALUES (?, ?, ?, ?, ?)"
        val newestAt = Instant.parse("2026-12-01T10:15:30Z")
        jdbc.update(receipt, id, "clinic-receipts/9/receipt-old.pdf", "application/pdf", 99, Timestamp.from(newestAt.minus(10, DAYS)))
        jdbc.update(receipt, id, "clinic-receipts/9/receipt-new.png", "image/png", 1234, Timestamp.from(newestAt))
        val n = number(LEDGER, id)
        val json = detail("PAY-$n").contentAsString
        assertEquals("receipt-PAY-$n.png", json.read("$.receipt.fileName"))
        assertEquals("image/png", json.read("$.receipt.contentType"))
        assertEquals(1234L, json.long("$.receipt.sizeBytes"))
        assertEquals(newestAt, Instant.parse(json.read("$.receipt.uploadedAt") as String))
        assertEquals(true, json.read("$.hasReceipt"))
        assertEquals(true, json.read("$.canAttachReceipt"))
        assertEquals(listOf(true), history().read("$.content[*].hasReceipt"))
    }

    @Test
    fun `detail of a clinic payment without a receipt has receipt null and canAttachReceipt true`() = rolledBack {
        val json = detail("PAY-${number(LEDGER, desk(50_000))}").contentAsString
        assertNull(json.read("$.receipt"))
        assertEquals(false, json.read("$.hasReceipt"))
        assertEquals(true, json.read("$.canAttachReceipt"))
    }

    @Test
    fun `an app payment has receipt null and canAttachReceipt false`() = rolledBack {
        val json = detail("PAY-${number(ONLINE, online(50_000, gateway = "STRIPE"))}").contentAsString
        assertNull(json.read("$.receipt"))
        assertEquals(false, json.read("$.canAttachReceipt"))
        assertEquals("Stripe", json.read("$.providerName"))
        assertEquals("PAID", json.read("$.events[0].type"))
        assertNull(json.read("$.events[0].byUserId"))
        assertNull(json.read("$.confirmedByUserId"))
    }

    @Test
    fun `no answer contains a file path`() = rolledBack {
        val id = desk(50_000)
        fx.receipt(id, storageKey = "clinic-receipts/7/receipt-hidden-name.pdf")
        val answers = listOf(history(), detail("PAY-${number(LEDGER, id)}").contentAsString)
        for (json in answers) {
            assertFalse(json.contains("clinic-receipts"), json)
            assertFalse(json.contains("hidden-name"), json)
        }
    }

    @Test
    fun `a clinic payment whose plan is cancelled is still listed`() = rolledBack {
        val id = desk(50_000)
        jdbc.update("UPDATE treatment_plans SET status = 'CANCELLED' WHERE id = (SELECT plan_id FROM treatment_plan_payments WHERE id = ?)", id)
        assertEquals(listOf("PAY-${number(LEDGER, id)}"), history().refs())
        assertEquals(200, detail("PAY-${number(LEDGER, id)}").status)
    }

    @Test
    fun `a line whose appointment was deleted is listed with a null patient`() = rolledBack {
        val appVisit = visit("Video consultation")
        val deskVisit = visit("Consultation")
        val app = number(ONLINE, online(1_000, v = appVisit))
        val desk = number(LEDGER, desk(2_000, v = deskVisit, service = "Desk service"))
        jdbc.update("DELETE FROM appointments WHERE id IN (?, ?)", appVisit, deskVisit)
        val rows = JsonPath.read<List<Map<String, Any?>>>(history(), "$.content[*]").associateBy { it["ref"] }
        assertEquals(setOf("PAY-$app", "PAY-$desk"), rows.keys)
        for (row in rows.values) {
            assertNull(row["patientId"])
            assertNull(row["patientName"])
            assertNull(row["appointmentId"])
            assertNull(row["doctorId"])
        }
        assertNull(rows.getValue("PAY-$app")["serviceTitle"])
        assertEquals("Desk service", rows.getValue("PAY-$desk")["serviceTitle"])
    }

    @Test
    fun `the history service declares repeatable read`() {
        val t = ClinicPaymentHistoryService::class.java.getAnnotation(Transactional::class.java)
        assertTrue(t.readOnly)
        assertEquals(Isolation.REPEATABLE_READ, t.isolation)
    }

    @Test
    fun `mixed currencies give one totals entry per currency`() = rolledBack {
        online(100_000)
        online(5_000, currency = "USD")
        online(7_000, currency = "USD")
        val json = history()
        val totals = JsonPath.read<List<Map<String, Any>>>(json, "$.totals[*]").associateBy { it["currency"] }
        assertEquals(setOf("UZS", "USD"), totals.keys)
        assertEquals(12_000L, (totals.getValue("USD")["grossMinor"] as Number).toLong())
        assertEquals(2L, (totals.getValue("USD")["paymentCount"] as Number).toLong())
        assertEquals(100_000L, (totals.getValue("UZS")["collectedMinor"] as Number).toLong())
        assertEquals(3L, json.long("$.totalElements"))
    }
}
