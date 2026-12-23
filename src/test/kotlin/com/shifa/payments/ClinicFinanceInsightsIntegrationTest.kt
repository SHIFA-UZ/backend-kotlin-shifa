package com.shifa.payments

import com.jayway.jsonpath.JsonPath
import com.shifa.ApplicationContextTest
import com.shifa.clinics.application.ApprovalsQueryService
import com.shifa.clinics.application.ClinicFinanceAccessService
import com.shifa.clinics.application.Clinics
import com.shifa.clinics.application.CurrencyTotal
import com.shifa.clinics.application.ToApproveSummary
import com.shifa.payments.api.dto.ClinicFinanceInsightsDto
import com.shifa.payments.application.ClinicFinanceInsightsQuery
import com.shifa.payments.application.ClinicFinanceInsightsService
import com.shifa.payments.domain.PaymentLineSource.LEDGER
import com.shifa.payments.domain.PaymentLineSource.ONLINE
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.infrastructure.FinanceInsightsJdbc
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import com.shifa.shared.security.JwtService
import com.shifa.shared.security.PrincipalResolverService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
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
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit.DAYS
import java.time.temporal.ChronoUnit.HOURS
import java.time.temporal.ChronoUnit.SECONDS
import java.time.temporal.TemporalAdjusters

/**
 * BE-R4: Finances › Insights through MockMvc with signed tokens. Every test is rolled back and first asserts that the
 * seed clinic holds no payment line, so a dirty database fails loudly.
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
class ClinicFinanceInsightsIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwt: JwtService
    @Autowired lateinit var ledger: PaymentLedgerJdbc
    @Autowired lateinit var insightsJdbc: FinanceInsightsJdbc
    @Autowired lateinit var financeAccess: ClinicFinanceAccessService
    @Autowired lateinit var clinics: Clinics
    @Autowired lateinit var principals: PrincipalResolverService
    @Autowired lateinit var objectMapper: tools.jackson.databind.ObjectMapper

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()

        const val OWNER = "seed.doctor1@shifa.dev"
        const val DOCTOR2 = "seed.doctor2@shifa.dev"
        val ZONE: ZoneId = ZoneId.of("Asia/Tashkent")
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

    private fun visit(service: String? = "Consultation", doctorEmail: String? = null, start: Instant = Instant.now().minus(2, HOURS)): Long {
        val seedCopy = fx.visit(service, start)
        return doctorEmail?.let { fx.cloneAppointment(seedCopy, start, service, doctorProfileId(it)) } ?: seedCopy
    }

    private fun online(amount: Long, paidAt: Instant = Instant.now().minus(1, HOURS), currency: String = "UZS", v: Long = visit()) =
        fx.onlinePayment(clinic(), v, amount, currency = currency, paidAt = paidAt)

    private fun desk(amount: Long, paidAt: Instant = Instant.now().minus(1, HOURS), v: Long = visit(), service: String? = null) =
        fx.settlement(clinic(), v, amount, recordedAt = paidAt, byUserId = owner(), serviceTitle = service)

    /** Bounds of a period, read from the route itself (the server's clock and the clinic's zone). */
    private class Bounds(val from: Instant, val to: Instant, val previousFrom: Instant)

    private fun bounds(period: String = "30d"): Bounds {
        val json = insights("period=$period")
        fun at(key: String) = Instant.parse(json.read("$.period.$key") as String)
        return Bounds(at("from"), at("to"), at("previousFrom"))
    }

    /**
     * The fixed set of the package: 3 app and 2 clinic payments in the window (one partly, one fully refunded), one USD
     * payment, one a second before `from`, one at `to − 1 s`, two in the previous window, a mirror pair, a failed
     * attempt, two doctors, three services. 30d: UZS gross 1 150 000, refunded 200 000, collected 950 000.
     */
    private fun fixedSet() {
        val b = bounds()
        // inside 30d and mtd alike, also on the first days of a month
        fun daysAgo(days: Long) = maxOf(Instant.now().minus(days, DAYS), bounds("mtd").from.plusSeconds(60 * days))
        online(100_000, v = visit("Consultation"))
        val a2 = online(200_000, paidAt = daysAgo(2), v = visit("Follow-up", DOCTOR2))
        fx.refund(ONLINE, a2, 50_000, owner())
        online(300_000, paidAt = b.to.minusSeconds(1), v = visit("X-ray"))
        desk(400_000, paidAt = Instant.now().minus(3, HOURS), v = visit("Consultation"))
        val c2 = desk(150_000, paidAt = daysAgo(5), v = visit("Follow-up", DOCTOR2))
        fx.refund(LEDGER, c2, 150_000, owner())
        online(5_000, currency = "USD")
        online(70_000, paidAt = b.from.minusSeconds(1))
        online(60_000, paidAt = b.previousFrom.plus(1, HOURS))
        desk(40_000, paidAt = b.previousFrom.plus(2, DAYS))
        fx.mirrorPair(clinic(), fx.patientOf(visit()), 999_000)
        fx.onlinePayment(clinic(), visit(), 888_000, status = "FAILED")
    }

    // ---------- HTTP ----------

    private fun bearer(email: String, role: String): String {
        val userId = fx.userId(email)
        val issued = jwt.generate(userId, email, role)
        jdbc.update("INSERT INTO user_sessions (user_id, token_jti, expires_at) VALUES (?, ?, now() + interval '1 hour')", userId, issued.jti)
        return "Bearer ${issued.token}"
    }

    private val ownerAuth by lazy { bearer(OWNER, "DOCTOR") }

    private fun call(path: String, auth: String = ownerAuth): MockHttpServletResponse = mockMvc.perform(
        get(path).header("Authorization", auth)
            // its own address bucket: the general limit is per address and per user
            .header("X-Forwarded-For", "10.97.${(0..250).random()}.${(1..250).random()}"),
    ).andReturn().response

    private fun insights(query: String = ""): String {
        val r = call("/api/clinics/${clinic()}/finance/insights?$query")
        assertEquals(200, r.status, r.contentAsString)
        return r.contentAsString
    }

    private fun history(query: String): String {
        val r = call("/api/clinics/${clinic()}/finance/payment-history?$query")
        assertEquals(200, r.status, r.contentAsString)
        return r.contentAsString
    }

    private fun String.read(path: String): Any? = JsonPath.read<Any?>(this, path)
    private fun String.long(path: String): Long = (read(path) as Number).toLong()
    private fun String.longs(path: String): List<Long> = JsonPath.read<List<Number>>(this, path).map { it.toLong() }
    private fun String.rows(path: String): List<Map<String, Any?>> = JsonPath.read(this, path)
    private fun Map<String, Any?>.long(key: String): Long = (getValue(key) as Number).toLong()

    // ---------- totals ----------

    @Test
    fun `every KPI equals the sum of History rows for the same filters`() = rolledBack {
        fixedSet()
        val doctor2 = doctorProfileId(DOCTOR2)
        for (period in listOf("30d", "mtd")) {
            for (filter in listOf("", "&doctorId=$doctor2", "&channel=APP", "&channel=CLINIC")) {
                val query = "period=$period$filter"
                val kpi = insights(query)
                val list = history("$query&size=100")
                val uzs = list.rows("$.totals[?(@.currency == 'UZS')]").single()
                val rows = list.rows("$.content[*]").filter { it["currency"] == "UZS" }
                assertEquals(list.long("$.totalElements"), list.rows("$.content[*]").size.toLong(), "one page holds all: $query")
                for (key in listOf("collectedMinor", "grossMinor", "refundedMinor")) {
                    assertEquals(uzs.long(key), kpi.long("$.collected.$key"), "$key $query")
                    val fromRows = rows.sumOf { (it[if (key == "grossMinor") "amountMinor" else key] as Number).toLong() }
                    assertEquals(fromRows, kpi.long("$.collected.$key"), "$key from rows $query")
                }
                assertEquals(uzs.long("paymentCount"), kpi.long("$.collected.paymentCount"), query)
                assertEquals(rows.size.toLong(), kpi.long("$.collected.paymentCount"), query)
            }
        }
    }

    @Test
    fun `the insights service declares repeatable read`() {
        val t = ClinicFinanceInsightsService::class.java.getAnnotation(Transactional::class.java)
        assertTrue(t.readOnly)
        assertEquals(Isolation.REPEATABLE_READ, t.isolation)
    }

    @Test
    fun `app plus clinic equals collected`() = rolledBack {
        fixedSet()
        val json = insights()
        assertEquals(950_000L, json.long("$.collected.collectedMinor"))
        assertEquals(1_150_000L, json.long("$.collected.grossMinor"))
        assertEquals(550_000L, json.long("$.app.collectedMinor"))
        assertEquals(400_000L, json.long("$.clinic.collectedMinor"))
        for (key in listOf("paymentCount", "grossMinor", "refundedMinor", "refundCount", "collectedMinor")) {
            assertEquals(json.long("$.collected.$key"), json.long("$.app.$key") + json.long("$.clinic.$key"), key)
        }
        assertEquals(58L, json.long("$.app.sharePercent"), "550 000 / 950 000 = 57.9 %")
        assertEquals(42L, json.long("$.clinic.sharePercent"))
        assertEquals("UZS", json.read("$.currency"))
        assertEquals("Asia/Tashkent", json.read("$.period.timeZone"))
        assertEquals("30d", json.read("$.period.code"))
        assertEquals("WEEK", json.read("$.period.bucket"))

        val appOnly = insights("channel=APP")
        assertEquals(550_000L, appOnly.long("$.collected.collectedMinor"))
        val clinicBlock = listOf("paymentCount", "grossMinor", "refundedMinor", "refundCount", "collectedMinor").map { appOnly.long("$.clinic.$it") }
        assertEquals(listOf(0L, 0L, 0L, 0L, 0L), clinicBlock)
        assertEquals(100L, appOnly.long("$.app.sharePercent"))
    }

    @Test
    fun `a partial refund lowers collected by the refund, a full refund lowers it to zero, and both payments are still counted`() = rolledBack {
        val a = online(100_000)
        val c = desk(80_000)
        assertEquals(180_000L, insights().long("$.collected.collectedMinor"))
        fx.refund(ONLINE, a, 30_000, owner())
        fx.refund(LEDGER, c, 80_000, owner())
        val json = insights()
        assertEquals(70_000L, json.long("$.collected.collectedMinor"))
        assertEquals(180_000L, json.long("$.collected.grossMinor"))
        assertEquals(110_000L, json.long("$.collected.refundedMinor"))
        assertEquals(2L, json.long("$.collected.paymentCount"))
        assertEquals(0L, json.long("$.clinic.collectedMinor"))
        assertEquals(1L, json.long("$.clinic.paymentCount"))
    }

    @Test
    fun `refund count counts refund rows of the payments in the window`() = rolledBack {
        val a = online(100_000)
        val c = desk(100_000)
        fx.refund(ONLINE, a, 10_000, owner())
        fx.refund(ONLINE, a, 20_000, owner())
        fx.refund(LEDGER, c, 5_000, owner())
        fx.refund(LEDGER, c, 50_000, owner(), status = "FAILED")
        val json = insights()
        assertEquals(3L, json.long("$.collected.refundCount"))
        assertEquals(2L, json.long("$.app.refundCount"))
        assertEquals(1L, json.long("$.clinic.refundCount"))
        assertEquals(35_000L, json.long("$.collected.refundedMinor"))
    }

    @Test
    fun `the window is half open in the clinic time zone`() = rolledBack {
        val b = bounds()
        assertEquals(b.from, b.from.atZone(ZONE).toLocalDate().atStartOfDay(ZONE).toInstant(), "from is a local midnight")
        assertEquals(LocalDate.now(ZONE).plusDays(1), b.to.atZone(ZONE).toLocalDate(), "to is the start of tomorrow")
        online(1_000, paidAt = b.from.minusSeconds(1))
        online(2_000, paidAt = b.from)
        online(4_000, paidAt = b.to.minusSeconds(1))
        online(8_000, paidAt = b.to)
        val json = insights()
        assertEquals(6_000L, json.long("$.collected.collectedMinor"))
        assertEquals(2L, json.long("$.collected.paymentCount"))
        assertEquals(1_000L, json.long("$.collected.previousCollectedMinor"))
    }

    @Test
    fun `delta compares with the previous window and is null when that window is empty`() = rolledBack {
        val b = bounds()
        online(150_000)
        val empty = insights()
        assertEquals(0L, empty.long("$.collected.previousCollectedMinor"))
        assertNull(empty.read("$.collected.deltaPercent"))
        assertEquals(b.from, Instant.parse(empty.read("$.period.previousTo") as String), "30d: the previous window ends where this one starts")
        online(60_000, paidAt = b.previousFrom.plus(1, HOURS))
        online(40_000, paidAt = b.previousFrom.plus(2, DAYS))
        val json = insights()
        assertEquals(100_000L, json.long("$.collected.previousCollectedMinor"))
        assertEquals(50L, json.long("$.collected.deltaPercent"))
        online(100_000, paidAt = b.previousFrom.plus(3, DAYS))
        assertEquals(-25L, insights().long("$.collected.deltaPercent"), "150 000 against 200 000")
    }

    @Test
    fun `delta is null, not capped, when the change is beyond 999 percent`() = rolledBack {
        val b = bounds()
        online(100, paidAt = b.previousFrom.plus(1, HOURS))
        online(1_099)
        assertEquals(999L, insights().long("$.collected.deltaPercent"), "1 099 against 100")
        online(1)
        assertNull(insights().read("$.collected.deltaPercent"), "1 100 against 100 = +1 000 %")
    }

    @Test
    fun `delta is null for a previous window of one minor unit against a large one`() = rolledBack {
        online(1, paidAt = bounds().previousFrom.plus(1, HOURS))
        online(50_000_000)
        val json = insights()
        assertEquals(1L, json.long("$.collected.previousCollectedMinor"))
        assertNull(json.read("$.collected.deltaPercent"))
    }

    @Test
    fun `the full fixed set gives the expected figures and delta`() = rolledBack {
        fixedSet()
        val json = insights()
        assertEquals(5L, json.long("$.collected.paymentCount"))
        assertEquals(200_000L, json.long("$.collected.refundedMinor"))
        assertEquals(2L, json.long("$.collected.refundCount"))
        assertEquals(170_000L, json.long("$.collected.previousCollectedMinor"), "60 000 + 40 000 + the payment a second before from")
        assertEquals(459L, json.long("$.collected.deltaPercent"), "(950 000 − 170 000) × 100 / 170 000 = 458.8")
    }

    @Test
    fun `another currency is never added and is listed in otherCurrencies`() = rolledBack {
        online(100_000)
        online(5_000, currency = "USD")
        online(7_000, currency = "USD")
        val uzs = insights()
        assertEquals(100_000L, uzs.long("$.collected.collectedMinor"))
        assertEquals(listOf("USD"), uzs.read("$.otherCurrencies"))
        val usd = insights("currency=USD")
        assertEquals("USD", usd.read("$.currency"))
        assertEquals(12_000L, usd.long("$.collected.collectedMinor"))
        assertEquals(2L, usd.long("$.collected.paymentCount"))
        assertEquals(listOf("UZS"), usd.read("$.otherCurrencies"))
        assertEquals(12_000L, usd.longs("$.trend[*].collectedMinor").sum())
        assertEquals(12_000L, usd.longs("$.byService.items[*].collectedMinor").sum() + usd.long("$.byService.otherCollectedMinor"))
    }

    @Test
    fun `a mirror pair and a failed attempt change nothing`() = rolledBack {
        online(100_000)
        desk(50_000)
        // Every section but toApprove: the extra visits are copies of a seed visit and may enter the approvals queue.
        fun figures(json: String) = listOf("collected", "app", "clinic", "trend", "byService", "byDoctor", "heatmap", "otherCurrencies")
            .associateWith { json.read("$.$it") }
        val before = figures(insights())
        fx.mirrorPair(clinic(), fx.patientOf(visit()), 999_000)
        fx.onlinePayment(clinic(), visit(), 888_000, status = "FAILED")
        fx.onlinePayment(clinic(), visit(), 777_000, status = "CANCELLED", failureReason = "Insufficient funds")
        fx.deskPlanPayment(clinic(), fx.patientOf(visit()), 666_000)
        assertEquals(before, figures(insights()))
    }

    @Test
    fun `bad parameter values answer 400`() = rolledBack {
        for (query in listOf("period=all", "period=1y", "channel=IN_APP", "currency=uzs", "currency=EURO")) {
            val r = call("/api/clinics/${clinic()}/finance/insights?$query")
            assertEquals(400, r.status, query)
            assertEquals("VALIDATION", r.contentAsString.read("$.code"), query)
            assertTrue((r.contentAsString.read("$.message") as String).startsWith("Invalid value for parameter '"), query)
        }
    }

    // ---------- trend ----------

    @Test
    fun `the sum of all trend buckets equals collected and refunded`() = rolledBack {
        fixedSet()
        for (period in listOf("30d", "mtd", "3m", "6m")) {
            val json = insights("period=$period")
            assertEquals(json.long("$.collected.collectedMinor"), json.longs("$.trend[*].collectedMinor").sum(), period)
            assertEquals(json.long("$.collected.refundedMinor"), json.longs("$.trend[*].refundedMinor").sum(), period)
        }
    }

    @Test
    fun `each trend bucket carries its payment count and app plus clinic equals its collected`() = rolledBack {
        fixedSet()
        val json = insights()
        for (bucket in json.rows("$.trend[*]")) {
            assertEquals(bucket.long("appCollectedMinor") + bucket.long("clinicCollectedMinor"), bucket.long("collectedMinor"), bucket.toString())
        }
        assertEquals(json.long("$.collected.paymentCount"), json.longs("$.trend[*].paymentCount").sum(), "the bucket payment counts add up")
        assertEquals(json.long("$.app.collectedMinor"), json.longs("$.trend[*].appCollectedMinor").sum())
        assertEquals(json.long("$.clinic.collectedMinor"), json.longs("$.trend[*].clinicCollectedMinor").sum())
    }

    @Test
    fun `empty buckets are present with zeros`() = rolledBack {
        val b = bounds()
        online(1_000, paidAt = b.from.plusSeconds(60))
        online(2_000, paidAt = b.to.minusSeconds(1))
        val json = insights()
        val trend = json.rows("$.trend[*]")
        val fromDate = b.from.atZone(ZONE).toLocalDate()
        val toDate = b.to.atZone(ZONE).toLocalDate()
        assertEquals(5, trend.size, "30 days: four weeks and two days")
        assertEquals((0..4).map { fromDate.plusDays(7L * it).toString() }, trend.map { it["from"] })
        assertEquals((1..4).map { fromDate.plusDays(7L * it).toString() } + toDate.toString(), trend.map { it["to"] })
        assertEquals(listOf(1L, 0L, 0L, 0L, 1L), trend.map { it.long("paymentCount") })
        assertEquals(listOf(1_000L, 0L, 0L, 0L, 2_000L), trend.map { it.long("collectedMinor") })
        assertEquals(listOf(0L, 0L, 0L, 0L, 0L), trend.map { it.long("refundedMinor") })
    }

    @Test
    fun `6m returns six month buckets`() = rolledBack {
        val b = bounds("6m")
        online(3_000, paidAt = b.from.plusSeconds(60))
        online(4_000, paidAt = b.to.minusSeconds(1))
        val json = insights("period=6m")
        assertEquals("MONTH", json.read("$.period.bucket"))
        val trend = json.rows("$.trend[*]")
        val first = LocalDate.now(ZONE).withDayOfMonth(1).minusMonths(5)
        assertEquals((0..5).map { first.plusMonths(it.toLong()).toString() }, trend.map { it["from"] })
        assertEquals(LocalDate.now(ZONE).plusDays(1).toString(), trend.last()["to"])
        assertEquals(listOf(3_000L, 0L, 0L, 0L, 0L, 4_000L), trend.map { it.long("collectedMinor") })
    }

    // ---------- by service, by doctor ----------

    @Test
    fun `by service items plus other equal collected`() = rolledBack {
        fixedSet()
        (1..9).forEach { online(1_000L * it, v = visit("Service $it")) }
        online(500, v = visit(null))
        val json = insights()
        val items = json.rows("$.byService.items[*]")
        assertEquals(8, items.size)
        val collected = items.map { it.long("collectedMinor") }
        assertEquals(collected.sortedDescending(), collected, "largest first")
        assertEquals(json.long("$.collected.collectedMinor"), collected.sum() + json.long("$.byService.otherCollectedMinor"))
        assertEquals(json.long("$.collected.paymentCount"), items.sumOf { it.long("paymentCount") } + json.long("$.byService.otherPaymentCount"))
        assertTrue(json.long("$.byService.otherPaymentCount") > 0)
    }

    @Test
    fun `a service item splits into app and clinic parts that add up and a desk-chosen service groups under its own title`() = rolledBack {
        online(100_000, v = visit("Consultation"))
        desk(40_000, v = visit("Consultation"))
        desk(70_000, v = visit("Consultation"), service = "Cleaning")
        online(1_000, v = visit(null))
        val items = insights().rows("$.byService.items[*]").associateBy { it["serviceTitle"] }
        assertEquals(setOf("Consultation", "Cleaning", null), items.keys)
        val consultation = items.getValue("Consultation")
        assertEquals(100_000L, consultation.long("appCollectedMinor"))
        assertEquals(40_000L, consultation.long("clinicCollectedMinor"))
        assertEquals(140_000L, consultation.long("collectedMinor"))
        assertEquals(2L, consultation.long("paymentCount"))
        assertEquals(70_000L, items.getValue("Cleaning").long("clinicCollectedMinor"))
        assertEquals(0L, items.getValue("Cleaning").long("appCollectedMinor"))
        assertEquals(1_000L, items.getValue(null).long("collectedMinor"))
    }

    @Test
    fun `by doctor items plus other equal collected`() = rolledBack {
        fixedSet()
        val json = insights()
        val items = json.rows("$.byDoctor.items[*]")
        assertEquals(listOf(doctorProfileId(OWNER), doctorProfileId(DOCTOR2)), items.map { it.long("doctorId") })
        assertEquals(json.long("$.collected.collectedMinor"), items.sumOf { it.long("collectedMinor") } + json.long("$.byDoctor.otherCollectedMinor"))
        assertEquals(json.long("$.collected.paymentCount"), items.sumOf { it.long("paymentCount") } + json.long("$.byDoctor.otherPaymentCount"))
        assertTrue(items.all { it["doctorName"] != null })
        val f = LineFilter().clinic(clinic()).statuses(CLINIC_STATUSES).currency("UZS")
        assertEquals(listOf(doctorProfileId(OWNER)), insightsJdbc.byDoctor(f, 1).map { it.doctorId }, "the limit keeps the largest")
        val filtered = insights("doctorId=${doctorProfileId(DOCTOR2)}")
        assertEquals(listOf(doctorProfileId(DOCTOR2)), filtered.rows("$.byDoctor.items[*]").map { it.long("doctorId") })
        assertEquals(150_000L, filtered.long("$.collected.collectedMinor"))
    }

    @Test
    fun `doctor share percents are of the total collected and null when it is zero`() = rolledBack {
        val a = online(200_000, v = visit("Consultation"))
        val b = online(100_000, v = visit("Consultation", DOCTOR2))
        val json = insights()
        assertEquals(listOf(67L, 33L), json.longs("$.byDoctor.items[*].sharePercent"))
        fx.refund(ONLINE, a, 200_000, owner())
        fx.refund(ONLINE, b, 100_000, owner())
        val zero = insights()
        assertEquals(0L, zero.long("$.collected.collectedMinor"))
        assertEquals(listOf(null, null), zero.read("$.byDoctor.items[*].sharePercent"))
        assertNull(zero.read("$.app.sharePercent"))
        assertNull(zero.read("$.clinic.sharePercent"))
    }

    // ---------- heat map ----------

    /** A local wall time in the clinic's zone on the [day] of the week before last (any visit time is fine: payments are what fall in the window). */
    private fun localStart(day: DayOfWeek, hour: Int): Instant =
        LocalDateTime.now(ZONE).minusWeeks(2).with(TemporalAdjusters.previousOrSame(day)).withHour(hour).truncatedTo(HOURS).atZone(ZONE).toInstant()

    @Test
    fun `the heat map counts each paid visit once at its local weekday and hour and skips fully refunded visits`() = rolledBack {
        val tuesday9 = visit(start = localStart(DayOfWeek.TUESDAY, 9))
        online(100_000, v = tuesday9)
        desk(50_000, v = tuesday9)
        val friday17 = visit(start = localStart(DayOfWeek.FRIDAY, 17))
        val partly = online(100_000, v = friday17)
        fx.refund(ONLINE, partly, 40_000, owner())
        val refunded = visit(start = localStart(DayOfWeek.FRIDAY, 17))
        val full = desk(30_000, v = refunded)
        fx.refund(LEDGER, full, 30_000, owner())
        val cells = insights().rows("$.heatmap[*]").map { listOf(it.long("weekday"), it.long("hour"), it.long("paidVisits")) }
        assertEquals(listOf(listOf(2L, 9L, 1L), listOf(5L, 17L, 1L)), cells)
    }

    @Test
    fun `busiest weekday and hour are the largest heat-map cell, the earlier one on a tie, null when empty`() = rolledBack {
        val empty = insights()
        assertEquals(emptyList<Any>(), empty.read("$.heatmap"))
        assertNull(empty.read("$.busiestWeekday"))
        assertNull(empty.read("$.busiestHour"))

        online(1_000, v = visit(start = localStart(DayOfWeek.WEDNESDAY, 11)))
        online(1_000, v = visit(start = localStart(DayOfWeek.MONDAY, 15)))
        online(1_000, v = visit(start = localStart(DayOfWeek.MONDAY, 10)))
        val tie = insights()
        assertEquals(1L, tie.long("$.busiestWeekday"))
        assertEquals(10L, tie.long("$.busiestHour"))

        online(1_000, v = visit(start = localStart(DayOfWeek.WEDNESDAY, 11)))
        val wednesday = insights()
        assertEquals(3L, wednesday.long("$.busiestWeekday"))
        assertEquals(11L, wednesday.long("$.busiestHour"))
    }

    // ---------- to approve, access ----------

    @Test
    fun `to approve is the approvals summary, per currency, and ignores period and channel`() = rolledBack {
        val approvals = mock(ApprovalsQueryService::class.java)
        val doctorId = doctorProfileId(DOCTOR2)
        val summary = ToApproveSummary(4, listOf(CurrencyTotal("UZS", 3, 120_000_000), CurrencyTotal("USD", 1, 5_000)))
        `when`(approvals.toApproveSummary(clinic(), doctorId)).thenReturn(summary)
        val service = ClinicFinanceInsightsService(insightsJdbc, financeAccess, clinics, approvals, Clock.systemUTC())
        val principal = principals.getPrincipalForToken(owner(), "DOCTOR")

        val result = service.insights(principal, clinic(), ClinicFinanceInsightsQuery("6m", doctorId, "CLINIC", "USD"))
        verify(approvals).toApproveSummary(clinic(), doctorId)
        val json = objectMapper.writeValueAsString(ClinicFinanceInsightsDto.from(result))
        assertEquals(4L, json.long("$.toApprove.count"))
        assertEquals(listOf("UZS", "USD"), json.read("$.toApprove.totals[*].currency"))
        assertEquals(listOf(3L, 1L), json.longs("$.toApprove.totals[*].count"))
        assertEquals(listOf(120_000_000L, 5_000L), json.longs("$.toApprove.totals[*].amountMinor"))

        val real = insights()
        assertTrue(real.long("$.toApprove.count") >= 0)
        assertTrue(real.read("$.toApprove.totals") is List<*>)
    }

    @Test
    fun `a non-admin member gets 403`() = rolledBack {
        val refused = listOf(bearer(DOCTOR2, "DOCTOR"), bearer("seed.receptionist@shifa.dev", "CLINIC_STAFF"), bearer("seed.staff@shifa.dev", "CLINIC_STAFF"))
        for (auth in refused) {
            val r = call("/api/clinics/${clinic()}/finance/insights", auth)
            assertEquals(403, r.status)
            assertEquals("FORBIDDEN", r.contentAsString.read("$.code"))
            assertEquals("FINANCE_ADMIN_REQUIRED", r.contentAsString.read("$.reason"))
        }
        assertEquals(200, call("/api/clinics/${clinic()}/finance/insights", bearer("seed.clinicadmin@shifa.dev", "CLINIC_STAFF")).status)
    }

    @Test
    fun `every period answers with server bounds in the clinic time zone`() = rolledBack {
        for (period in listOf("30d", "mtd", "3m", "6m")) {
            val json = insights("period=$period")
            val from = Instant.parse(json.read("$.period.from") as String)
            val previousFrom = Instant.parse(json.read("$.period.previousFrom") as String)
            assertEquals(0L, from.atZone(ZONE).toLocalTime().toSecondOfDay().toLong(), period)
            assertTrue(previousFrom < from, period)
            assertEquals(period, json.read("$.period.code"))
        }
        assertEquals(LocalDate.now(ZONE).minusDays(29), Instant.parse(insights().read("$.period.from") as String).atZone(ZONE).toLocalDate())
        assertTrue(SECONDS.between(Instant.now(), Instant.parse(insights().read("$.period.to") as String)) in 0..DAYS.duration.seconds)
    }
}
