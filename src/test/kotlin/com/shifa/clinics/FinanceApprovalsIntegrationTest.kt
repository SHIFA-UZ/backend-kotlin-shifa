package com.shifa.clinics

import com.jayway.jsonpath.JsonPath
import com.shifa.ApplicationContextTest
import com.shifa.appointments.api.PatientAppointmentController
import com.shifa.appointments.application.AppointmentCancellationService
import com.shifa.appointments.application.AppointmentPaymentFacts
import com.shifa.appointments.application.Appointments
import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.Role
import com.shifa.auth.domain.User
import com.shifa.clinics.api.ClinicFinanceController
import com.shifa.clinics.api.TreatmentPlanController
import com.shifa.clinics.application.AppointmentPaymentConfirmationService
import com.shifa.clinics.application.AppointmentPaymentNotCollectedService
import com.shifa.clinics.application.AppointmentPaymentRules
import com.shifa.clinics.application.ApprovalsQuery
import com.shifa.clinics.application.ApprovalsQueryService
import com.shifa.clinics.application.ConfirmPaymentCommand
import com.shifa.clinics.application.ConfirmedPayment
import com.shifa.clinics.application.DeskPaymentService
import com.shifa.clinics.application.PaymentReceipts
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.ClinicMembership
import com.shifa.clinics.domain.ClinicMembership.MembershipRole
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.payments.application.AppointmentPaymentSettlement
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import com.shifa.shared.api.MAX_AMOUNT_MINOR
import com.shifa.shared.api.MAX_LINE_QUANTITY
import com.shifa.shared.security.JwtService
import com.shifa.shared.security.PatientPrincipal
import com.shifa.shared.security.PrincipalResolverService
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.data.domain.PageRequest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit.DAYS
import java.util.UUID

/**
 * BE-W13 against PostgreSQL with the dev seed: the confirm, "not collected", approvals and receipt routes end to end,
 * their role rules, the shared clinic rule, the idempotency filter, and that the old finance tab still adds up. Every
 * test runs in one rolled-back transaction; MockMvc requests run on the test's thread and join it. Each test makes its
 * own visits (now ± whole days) and never counts seeded ones; tests that count use a clinic they make themselves.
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
class FinanceApprovalsIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var em: EntityManager
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwt: JwtService
    @Autowired lateinit var principals: PrincipalResolverService
    @Autowired lateinit var confirmation: AppointmentPaymentConfirmationService
    @Autowired lateinit var notCollected: AppointmentPaymentNotCollectedService
    @Autowired lateinit var approvals: ApprovalsQueryService
    @Autowired lateinit var appointments: Appointments
    @Autowired lateinit var paymentFacts: AppointmentPaymentFacts
    @Autowired lateinit var financeController: ClinicFinanceController
    @Autowired lateinit var plansController: TreatmentPlanController
    @Autowired lateinit var patientAppointments: PatientAppointmentController
    @Autowired lateinit var cancellation: AppointmentCancellationService
    @Autowired lateinit var gateway: AppointmentPaymentSettlement
    @Autowired lateinit var deskPayments: DeskPaymentService
    @Autowired lateinit var receipts: PaymentReceipts

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()

        const val PRICE = 50_000L
        const val OWNER = "seed.doctor1@shifa.dev"
        const val DOCTOR = "seed.doctor2@shifa.dev"
        const val CLINIC_ADMIN = "seed.clinicadmin@shifa.dev"
        const val RECEPTIONIST = "seed.receptionist@shifa.dev"
        const val STAFF = "seed.staff@shifa.dev"

        /** Settlements whose visit is not paid (also useful for operations). */
        const val RECONCILIATION = """SELECT p.id FROM treatment_plan_payments p JOIN appointments a ON a.id = p.linked_appointment_id
            WHERE p.kind = 'APPOINTMENT_SETTLEMENT' AND a.payment_status NOT IN ('PAID', 'REFUNDED')"""
    }

    private val marker = "w13-" + UUID.randomUUID().toString().take(8)

    // ---------- set-up helpers ----------

    /** Runs [block] in a transaction that is rolled back; the reconciliation query must find nothing at its end. */
    private fun rolledBack(block: () -> Unit) {
        TransactionTemplate(tx).executeWithoutResult { status ->
            status.setRollbackOnly()
            block()
            em.flush()
            assertEquals(emptyList<Long>(), jdbc.queryForList(RECONCILIATION, Long::class.java))
        }
    }

    private fun userId(email: String) = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long::class.java, email)!!
    private fun staffRole(email: String) = if (email in setOf(CLINIC_ADMIN, RECEPTIONIST, STAFF)) "CLINIC_STAFF" else "DOCTOR"
    private fun principal(email: String): Any = principals.getPrincipalForToken(userId(email), staffRole(email))
    private fun seedClinic(): Long =
        jdbc.queryForObject("SELECT id FROM clinics WHERE name = 'Shifa Dev Clinic' ORDER BY id LIMIT 1", Long::class.java)!!
    private fun jasur(): Long =
        jdbc.queryForObject("SELECT id FROM patient_profiles WHERE full_name = 'Jasur Aliyev' ORDER BY id LIMIT 1", Long::class.java)!!
    private fun doctorId(email: String): Long =
        jdbc.queryForObject("SELECT id FROM doctor_profiles WHERE user_id = ?", Long::class.java, userId(email))!!
    private fun patientPrincipal() = principals.getPrincipalForToken(userId("seed.patient1@shifa.dev"), "PATIENT") as PatientPrincipal

    private fun now(): Instant = Instant.now()

    /** A visit inserted by SQL; `created_at` is the transaction's start. */
    private fun visit(
        doctorId: Long,
        start: Instant = now().minus(1, DAYS),
        amount: Long? = PRICE,
        currency: String? = "UZS",
        status: String = "CONFIRMED",
        paymentStatus: String = "PAY_IN_CLINIC",
    ): Long {
        em.flush()
        return jdbc.queryForObject(
            """INSERT INTO appointments (doctor_id, patient_id, start_at, end_at, location, status, payment_status,
                   payment_amount_minor, payment_currency, service_title)
               VALUES (?, ?, ?, ?, 'Clinic', ?, ?, ?, ?, 'Consultation') RETURNING id""",
            Long::class.java, doctorId, jasur(), Timestamp.from(start), Timestamp.from(start.plusSeconds(1800)),
            status, paymentStatus, amount, currency,
        )!!
    }

    private fun confirm(p: Any, clinicId: Long, visitId: Long, amount: Long = PRICE, note: String? = null): ConfirmedPayment =
        confirmation.confirm(p, clinicId, visitId, ConfirmPaymentCommand(amount, TreatmentPlanPayment.PaymentMethod.CASH, null, note, null, null))

    private fun coded(block: () -> Unit): CodedStatusException = assertThrows<CodedStatusException> { block() }

    private fun statusOf(block: () -> Unit): Int = assertThrows<ResponseStatusException> { block() }.statusCode.value()

    private fun count(sql: String, vararg args: Any): Long {
        em.flush()
        return jdbc.queryForObject(sql, Long::class.java, *args)!!
    }

    private fun settlements(visitId: Long) = count(
        "SELECT count(*) FROM treatment_plan_payments WHERE linked_appointment_id = ? AND kind = 'APPOINTMENT_SETTLEMENT'", visitId,
    )

    private fun paymentStatus(visitId: Long): String {
        em.flush()
        return jdbc.queryForObject("SELECT payment_status FROM appointments WHERE id = ?", String::class.java, visitId)!!
    }

    private fun queueIds(p: Any, clinicId: Long): Set<Long> =
        approvals.approvals(p, clinicId, ApprovalsQuery(size = 200)).content.map { it.appointment.id }.toSet()

    /** A clinic made by the test: an owner doctor and a second doctor, both members since now. */
    private inner class World(name: String) {
        val clinic = Clinic(name = "$marker $name").also { em.persist(it) }
        val owner = doctor("owner-$name", clinic, MembershipRole.OWNER)
        val other = doctor("doc-$name", clinic, MembershipRole.DOCTOR)
        val id: Long get() = clinic.id
        val principal: Any get() = principals.getPrincipalForToken(owner.user.id, "DOCTOR")
    }

    private fun doctor(name: String, practice: Clinic?, role: MembershipRole?, since: OffsetDateTime = OffsetDateTime.now()): DoctorProfile {
        val user = User(email = "$marker-$name@t.dev", passwordHash = "x", role = Role.DOCTOR).also { em.persist(it) }
        val doctor = DoctorProfile(user = user, firstName = name, lastName = "Test", practiceClinic = practice).also { em.persist(it) }
        if (role != null && practice != null) member(doctor, practice, role, since)
        em.flush()
        return doctor
    }

    private fun member(doctor: DoctorProfile, clinic: Clinic, role: MembershipRole, since: OffsetDateTime, active: Boolean = true) = em.persist(
        ClinicMembership(clinic = clinic, user = doctor.user, membershipRole = role, doctorProfile = doctor, active = active, createdAt = since),
    )

    private fun visitPlan(clinicId: Long, status: String = "ACTIVE"): Long {
        em.flush()
        return jdbc.queryForObject(
            "INSERT INTO treatment_plans (clinic_id, patient_id, status, title, plan_kind) VALUES (?, ?, ?, 'Visit charges', 'VISIT') RETURNING id",
            Long::class.java, clinicId, jasur(), status,
        )!!
    }

    private fun ledgerRow(p: Any, clinicId: Long, visitId: Long): ClinicFinanceController.AppointmentLedgerRowDto? {
        em.flush()
        @Suppress("UNCHECKED_CAST")
        val rows = financeController.appointmentLedger(p, clinicId, null, null, 0, 100, null)["content"]
            as List<ClinicFinanceController.AppointmentLedgerRowDto>
        return rows.singleOrNull { it.appointmentId == visitId }
    }

    // ---------- HTTP helpers ----------

    /** A signed token with a session row in the test's transaction. */
    private fun bearer(email: String): String {
        val issued = jwt.generate(userId(email), email, staffRole(email))
        jdbc.update("INSERT INTO user_sessions (user_id, token_jti, expires_at) VALUES (?, ?, now() + interval '1 hour')", userId(email), issued.jti)
        return "Bearer ${issued.token}"
    }

    private fun confirmCall(
        auth: String,
        clinicId: Long,
        visitId: Long,
        amount: Long = PRICE,
        key: String? = UUID.randomUUID().toString(),
    ): MockHttpServletResponse {
        val request = post("/api/clinics/$clinicId/finance/appointments/$visitId/confirm-payment")
            .header("Authorization", auth)
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"amountMinor":$amount,"method":"CASH"}""")
        key?.let { request.header("Idempotency-Key", it) }
        return mockMvc.perform(request).andReturn().response
    }

    private fun MockHttpServletResponse.json(path: String): Any? = JsonPath.read<Any?>(contentAsString, path)

    private fun receiptPath(clinicId: Long, ref: String) = "/api/clinics/$clinicId/finance/payment-history/$ref/receipt"

    /** Confirms a seed-clinic visit, uploads [bytes] as its receipt and runs [block]; the stored file is deleted after. */
    private fun withReceipt(bytes: ByteArray, block: (paymentNumber: Long, auth: String) -> Unit) {
        val auth = bearer(RECEPTIONIST)
        val paid = confirm(principal(RECEPTIONIST), seedClinic(), visit(doctorId(OWNER)))
        val number = requireNotNull(paid.payment.paymentNumber)
        val upload = mockMvc.perform(
            multipart(receiptPath(seedClinic(), "PAY-$number")).file(MockMultipartFile("file", "scan.pdf", "application/pdf", bytes))
                .header("Authorization", auth),
        ).andReturn().response
        assertEquals(200, upload.status, upload.contentAsString)
        em.flush()
        val key = jdbc.queryForObject("SELECT file_path FROM clinic_payment_receipts WHERE payment_id = ?", String::class.java, paid.payment.id)!!
        try {
            block(number, auth)
        } finally {
            receipts.discardFile(key)
        }
    }

    // ---------- confirm: what is written ----------

    @Test
    fun `confirming writes one ledger row with a number, one line, one audit row and marks the visit paid`() = rolledBack {
        val v = visit(doctorId(OWNER))
        val paid = confirm(principal(OWNER), seedClinic(), v)
        assertEquals(1L, settlements(v))
        assertEquals(1L, count("SELECT count(*) FROM treatment_plan_payments WHERE linked_appointment_id = ? AND payment_number IS NOT NULL", v))
        assertEquals(1L, count("SELECT count(*) FROM treatment_plan_lines WHERE linked_appointment_id = ? AND origin = 'APPOINTMENT_SETTLEMENT'", v))
        assertEquals(
            listOf("$PRICE"),
            jdbc.queryForList(
                "SELECT details->>'amountMinor' FROM clinic_finance_audit_log WHERE action_type = 'CONFIRM_APPOINTMENT_PAYMENT' AND entity_id = ?",
                String::class.java, paid.payment.id,
            ),
        )
        assertEquals("PAID", paymentStatus(v))
        assertEquals(PRICE, jdbc.queryForObject("SELECT payment_amount_minor FROM appointments WHERE id = ?", Long::class.java, v))
    }

    @Test
    fun `the old payments list shows the confirmed payment`() = rolledBack {
        val w = World("list")
        val paid = confirm(w.principal, w.id, visit(w.owner.id))
        val row = financeController.listPayments(w.principal, w.id, 0, 50, null, null).single { it.id == paid.payment.id }
        assertEquals("PAY-${paid.payment.paymentNumber}", row.paymentRef)
        assertEquals(TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT, row.kind)
        assertEquals(w.owner.user.id, row.recordedByUserId)
    }

    @Test
    fun `the old appointment ledger and month dashboard count it once`() = rolledBack {
        val w = World("ledger")
        val start = now().minus(1, DAYS)
        val v = visit(w.owner.id, start)
        val month = start.atOffset(ZoneOffset.UTC).toLocalDate().withDayOfMonth(1)
        val from = month.atStartOfDay().toInstant(ZoneOffset.UTC).toString()
        val to = month.plusMonths(1).atStartOfDay().toInstant(ZoneOffset.UTC).toString()
        val before = financeController.getDashboard(w.principal, w.id, from, to).totalRevenueMinor
        assertNull(ledgerRow(w.principal, w.id, v))

        confirm(w.principal, w.id, v)

        val row = requireNotNull(ledgerRow(w.principal, w.id, v))
        assertEquals(PRICE, row.visitTotalMinor)
        assertEquals(PRICE, row.visitCollectedMinor)
        assertEquals("PAID", row.planPaymentStatus)
        em.flush()
        assertEquals(before + PRICE, financeController.getDashboard(w.principal, w.id, from, to).totalRevenueMinor)
    }

    @Test
    fun `another visit's numbers in the same plan do not move`() = rolledBack {
        val w = World("pool")
        val v1 = visit(w.owner.id, paymentStatus = "NOT_REQUIRED", amount = null, currency = null)
        val plan = visitPlan(w.id)
        jdbc.update(
            """INSERT INTO treatment_plan_lines (plan_id, title, unit_price_minor, currency, linked_appointment_id, status)
               VALUES (?, 'X-ray', 100000, 'UZS', ?, 'COMPLETED')""",
            plan, v1,
        )
        jdbc.update("INSERT INTO treatment_plan_payments (plan_id, amount_minor, currency, method) VALUES (?, 100000, 'UZS', 'CASH')", plan)
        assertEquals(100_000L, ledgerRow(w.principal, w.id, v1)?.visitCollectedMinor)

        val settled = confirm(w.principal, w.id, visit(w.owner.id), amount = 100_000, note = "Price changed")

        assertEquals(plan, settled.treatmentPlanId) // the set-up of correction C3: one pooled plan
        assertEquals(100_000L, ledgerRow(w.principal, w.id, v1)?.visitCollectedMinor)
    }

    @Test
    fun `the patient's appointment reads paid`() = rolledBack {
        val v = visit(doctorId(OWNER))
        confirm(principal(OWNER), seedClinic(), v)
        em.flush()
        em.clear()
        val dto = patientAppointments.getById(patientPrincipal(), v)
        assertEquals("PAID", dto.paymentStatus)
        assertEquals("PAID", dto.paymentBadge)
    }

    @Test
    fun `no notification row is written for the patient`() = rolledBack {
        val v = visit(doctorId(OWNER))
        val notices = "SELECT count(*) FROM notifications WHERE patient_id = ?"
        val before = count(notices, jasur())
        confirm(principal(OWNER), seedClinic(), v)
        assertEquals(before, count(notices, jasur()))
    }

    // ---------- confirm: the idempotency key ----------

    @Test
    fun `the same key replays the same payment`() = rolledBack {
        val v = visit(doctorId(OWNER))
        val auth = bearer(OWNER)
        val key = UUID.randomUUID().toString()
        val first = confirmCall(auth, seedClinic(), v, key = key)
        val second = confirmCall(auth, seedClinic(), v, key = key)
        assertEquals(200, first.status, first.contentAsString)
        assertEquals(200, second.status, second.contentAsString)
        assertEquals(first.json("$.paymentRef"), second.json("$.paymentRef"))
        assertNull(first.getHeader("Idempotent-Replayed"))
        assertEquals("true", second.getHeader("Idempotent-Replayed"))
        assertEquals(1L, settlements(v))
    }

    @Test
    fun `the same key with another amount is refused`() = rolledBack {
        val v = visit(doctorId(OWNER))
        val auth = bearer(OWNER)
        val key = UUID.randomUUID().toString()
        assertEquals(200, confirmCall(auth, seedClinic(), v, key = key).status)
        val reused = confirmCall(auth, seedClinic(), v, amount = PRICE + 1, key = key)
        assertEquals(409, reused.status)
        assertEquals("IDEMPOTENCY_KEY_REUSED", reused.json("$.code"))
        assertEquals(1L, settlements(v))
    }

    @Test
    fun `a second confirm with a new key is refused with the first reference`() = rolledBack {
        val v = visit(doctorId(OWNER))
        val auth = bearer(OWNER)
        val first = confirmCall(auth, seedClinic(), v)
        val second = confirmCall(auth, seedClinic(), v)
        assertEquals(409, second.status)
        assertEquals("PAYMENT_ALREADY_CONFIRMED", second.json("$.code"))
        assertEquals("CLINIC", second.json("$.paymentChannel"))
        assertEquals(first.json("$.paymentRef"), second.json("$.paymentRef"))
        assertEquals(1L, settlements(v))
    }

    /** A desk payment of 5,000 on [plan] through the filter chain, with [key] and [accept]. */
    private fun deskPayment(auth: String, path: String, plan: Long?, key: String, accept: String = "application/json"): MockHttpServletResponse {
        val target = plan?.let { """"treatmentPlanId":$it,""" }.orEmpty()
        return mockMvc.perform(
            post(path).header("Authorization", auth).header("Idempotency-Key", key).accept(accept)
                .contentType(MediaType.APPLICATION_JSON).content("""{$target"amountMinor":5000,"currency":"UZS","method":"CASH","memo":null}"""),
        ).andReturn().response
    }

    @Test
    fun `a money write whose answer cannot be JSON is refused before it records anything`() = rolledBack {
        val plan = planWithLine()
        val auth = bearer(OWNER)
        val key = UUID.randomUUID().toString()
        val path = "/api/clinics/${seedClinic()}/finance/payments"
        assertEquals(406, deskPayment(auth, path, plan, key, accept = "image/png").status)
        assertEquals(0L, planPaid(plan))
        val first = deskPayment(auth, path, plan, key)
        assertEquals(200, first.status, first.contentAsString)
        assertEquals("true", deskPayment(auth, path, plan, key, accept = "*/*").getHeader("Idempotent-Replayed"))
        assertEquals(5_000L, planPaid(plan))
    }

    @Test
    fun `a JSON answer asked for in another charset or a vendor type is answered once`() = rolledBack {
        val plan = planWithLine()
        val auth = bearer(OWNER)
        val path = "/api/clinics/${seedClinic()}/finance/payments"
        for (accept in listOf("application/json;charset=ISO-8859-1", "application/vnd.shifa+json")) {
            val key = UUID.randomUUID().toString()
            val first = deskPayment(auth, path, plan, key, accept)
            assertEquals(200, first.status, first.contentAsString)
            assertEquals("true", deskPayment(auth, path, plan, key).getHeader("Idempotent-Replayed"))
        }
        assertEquals(10_000L, planPaid(plan))
    }

    @Test
    fun `an encoded path segment is covered by the key`() = rolledBack {
        val plan = planWithLine()
        val auth = bearer(OWNER)
        val key = UUID.randomUUID().toString()
        repeat(2) {
            val response = mockMvc.perform(
                post(java.net.URI.create("/api/treatment-plans/$plan/%70ayments")).header("Authorization", auth).header("Idempotency-Key", key)
                    .contentType(MediaType.APPLICATION_JSON).content("""{"amountMinor":5000,"currency":"UZS","method":"CASH","memo":null}"""),
            ).andReturn().response
            assertEquals(200, response.status, response.contentAsString)
        }
        assertEquals(5_000L, planPaid(plan))
    }

    @Test
    fun `a plan id written with a plus sign is covered by the key`() = rolledBack {
        val plan = planWithLine()
        val auth = bearer(OWNER)
        val key = UUID.randomUUID().toString()
        repeat(2) {
            val response = deskPayment(auth, "/api/treatment-plans/+$plan/payments", null, key)
            assertEquals(200, response.status, response.contentAsString)
        }
        assertEquals(5_000L, planPaid(plan))
    }

    @Test
    fun `confirm without a key is refused`() = rolledBack {
        val v = visit(doctorId(OWNER))
        val response = confirmCall(bearer(OWNER), seedClinic(), v, key = null)
        assertEquals(400, response.status)
        assertEquals("IDEMPOTENCY_KEY_INVALID", response.json("$.code"))
        assertEquals(0L, settlements(v))
        assertEquals("PAY_IN_CLINIC", paymentStatus(v))
    }

    // ---------- who may confirm ----------

    @Test
    fun `owner, clinic admin and receptionist may confirm`() = rolledBack {
        for (email in listOf(OWNER, CLINIC_ADMIN, RECEPTIONIST)) {
            val v = visit(doctorId(OWNER))
            val response = confirmCall(bearer(email), seedClinic(), v)
            assertEquals(200, response.status, "$email: ${response.contentAsString}")
            assertEquals("PAID", paymentStatus(v), email)
        }
    }

    @Test
    fun `a doctor and a staff member without finance role may not confirm`() = rolledBack {
        for (email in listOf(DOCTOR, STAFF)) {
            val v = visit(doctorId(OWNER))
            val response = confirmCall(bearer(email), seedClinic(), v)
            assertEquals(403, response.status, email)
            assertEquals("FORBIDDEN", response.json("$.code"))
            assertEquals("PAYMENT_CONFIRM_ROLE_REQUIRED", response.json("$.reason"))
            assertEquals(0L, settlements(v))
        }
    }

    @Test
    fun `a member of another clinic cannot confirm`() = rolledBack {
        val outsider = World("outsider")
        val v = visit(doctorId(OWNER))
        assertTrue(statusOf { confirm(outsider.principal, seedClinic(), v) } in setOf(403, 404))
        assertEquals(404, statusOf { confirm(outsider.principal, outsider.id, v) })
        assertEquals(0L, settlements(v))
        assertEquals("PAY_IN_CLINIC", paymentStatus(v))
    }

    // ---------- approvals ----------

    @Test
    fun `approvals is for owner and clinic admin only`() = rolledBack {
        val routes = listOf("/api/clinics/${seedClinic()}/finance/approvals", "/api/clinics/${seedClinic()}/finance/approvals/count")
        for (email in listOf(OWNER, CLINIC_ADMIN, RECEPTIONIST, DOCTOR, STAFF)) {
            val auth = bearer(email)
            for (route in routes) {
                val response = mockMvc.perform(get(route).header("Authorization", auth)).andReturn().response
                if (email == OWNER || email == CLINIC_ADMIN) {
                    assertEquals(200, response.status, "$email $route: ${response.contentAsString}")
                } else {
                    assertEquals(403, response.status, "$email $route")
                    assertEquals("FINANCE_ADMIN_REQUIRED", response.json("$.reason"), "$email $route")
                }
            }
        }
    }

    @Test
    fun `the queue groups the test's own visits by clinic day`() = rolledBack {
        val w = World("queue")
        val d = w.owner.id
        val overdue2 = visit(d, now().minus(2, DAYS))
        val overdue1 = visit(d, now().minus(1, DAYS))
        val today = visit(d, now())
        val tomorrow = visit(d, now().plus(1, DAYS))
        val later = visit(w.other.id, now().plus(3, DAYS))
        visit(d, now().minus(1, DAYS), status = "CANCELLED")
        visit(d, now().minus(1, DAYS), amount = 0)

        val answer = approvals.approvals(w.principal, w.id, ApprovalsQuery())
        assertEquals(setOf(overdue2, overdue1, today, tomorrow, later), answer.content.map { it.appointment.id }.toSet())
        assertEquals(2L, answer.counts.overdue)
        assertEquals(1L, answer.counts.today)
        assertEquals(2L, answer.counts.upcoming)
        assertEquals(3L, approvals.count(w.principal, w.id).count)
        val next = answer.content.single { it.appointment.id == tomorrow }
        assertEquals("TOMORROW", next.bucket)
        assertFalse(next.canConfirm)
    }

    @Test
    fun `a marked visit does not use up the queue's row limit`() = rolledBack {
        val w = World("limit")
        val earlier = visit(w.owner.id, now().minus(2, DAYS))
        val unmarked = visit(w.owner.id, now().minus(1, DAYS))
        notCollected.mark(w.principal, w.id, earlier, "Left without paying")
        em.flush()
        val page = appointments.findAwaitingClinicPayment(w.id, AppointmentPaymentRules.OPEN_VISIT_STATUSES, PageRequest.of(0, 1))
        assertEquals(listOf(unmarked), page.map { it.id })
    }

    @Test
    fun `a visit tomorrow cannot be confirmed`() = rolledBack {
        val v = visit(doctorId(OWNER), now().plus(1, DAYS))
        val e = coded { confirm(principal(OWNER), seedClinic(), v) }
        assertEquals(ErrorCode.PAYMENT_TOO_EARLY, e.code)
        assertEquals(0L, settlements(v))
    }

    // ---------- the shared clinic rule ----------

    @Test
    fun `a moved doctor's earlier visit belongs to no clinic`() = rolledBack {
        val a = World("A")
        val b = World("B")
        val moved = doctor("moved", b.clinic, null)
        member(moved, a.clinic, MembershipRole.DOCTOR, OffsetDateTime.now().minusDays(60), active = false)
        member(moved, b.clinic, MembershipRole.DOCTOR, OffsetDateTime.now().minusDays(10))
        val x = visit(moved.id)
        jdbc.update("UPDATE appointments SET created_at = now() - interval '30 days' WHERE id = ?", x)
        val y = visit(moved.id)
        em.clear()

        assertFalse(x in queueIds(b.principal, b.id))
        for (world in listOf(a, b)) {
            assertEquals(404, statusOf { confirm(world.principal, world.id, x) })
            assertEquals(404, statusOf { notCollected.mark(world.principal, world.id, x, "Not paid") })
        }
        val facts = requireNotNull(paymentFacts.factsFor(listOf(appointments.findById(x).orElseThrow()), b.principal)[x])
        assertFalse(facts.canConfirmPayment)
        assertNull(facts.clinicId)

        assertTrue(y in queueIds(b.principal, b.id))
        confirm(b.principal, b.id, y)
        assertEquals("PAID", paymentStatus(y))
    }

    @Test
    fun `a first clinic can confirm visits booked before the doctor joined`() = rolledBack {
        val clinic = Clinic(name = "$marker first").also { em.persist(it) }
        val owner = doctor("first", clinic, MembershipRole.OWNER, since = OffsetDateTime.now().minusDays(10))
        val p = principals.getPrincipalForToken(owner.user.id, "DOCTOR")
        val v = visit(owner.id)
        jdbc.update("UPDATE appointments SET created_at = now() - interval '40 days' WHERE id = ?", v)
        em.clear()

        assertTrue(v in queueIds(p, clinic.id))
        assertTrue(requireNotNull(paymentFacts.factsFor(listOf(appointments.findById(v).orElseThrow()), p)[v]).canConfirmPayment)
        confirm(p, clinic.id, v)
        assertEquals("PAID", paymentStatus(v))
    }

    @Test
    fun `a doctor with a practice clinic and no membership row is still served`() = rolledBack {
        val w = World("norow")
        val v = visit(w.other.id)
        jdbc.update("DELETE FROM clinic_memberships WHERE user_id = ?", w.other.user.id)
        em.clear()
        assertTrue(v in queueIds(w.principal, w.id))
        confirm(w.principal, w.id, v)
        assertEquals("PAID", paymentStatus(v))
    }

    @Test
    fun `the queue and the confirm gate agree`() = rolledBack {
        val w = World("agree")
        val visits = listOf(
            visit(w.owner.id, currency = null),
            visit(w.owner.id, amount = null),
            visit(doctorId(OWNER)), // another clinic's
            visit(w.owner.id, status = "CANCELLED"),
            visit(w.owner.id),
        )
        val listed = queueIds(w.principal, w.id)
        assertEquals(1, listed.size)
        for (v in visits) {
            val failure = runCatching { confirm(w.principal, w.id, v) }.exceptionOrNull()
            if (v in listed) {
                assertNull(failure, "listed visit $v")
            } else {
                val refused = (failure as? ResponseStatusException)?.statusCode?.value() == 404 ||
                    (failure as? CodedStatusException)?.code == ErrorCode.PAYMENT_NOT_CONFIRMABLE
                assertTrue(refused, "visit $v: $failure")
            }
        }
    }

    // ---------- visit plans ----------

    @Test
    fun `a visit charge in another currency opens its own visit plan`() = rolledBack {
        val w = World("currency")
        val uzsPlan = confirm(w.principal, w.id, visit(w.owner.id)).treatmentPlanId
        fun totals(planId: Long) = plansController.getPlan(w.principal, planId).let { Triple(it.totalMinor, it.paidMinor, it.owedMinor) }
        val uzsBefore = totals(uzsPlan)

        val usdPlan = confirm(w.principal, w.id, visit(w.owner.id, amount = 2_000, currency = "USD"), amount = 2_000).treatmentPlanId

        assertNotEquals(uzsPlan, usdPlan)
        em.flush()
        assertEquals(uzsBefore, totals(uzsPlan))
        assertEquals(uzsPlan, confirm(w.principal, w.id, visit(w.owner.id)).treatmentPlanId)
    }

    @Test
    fun `a settlement never lands in a draft plan`() = rolledBack {
        val w = World("draft")
        val draft = visitPlan(w.id, status = "DRAFT")
        val paid = confirm(w.principal, w.id, visit(w.owner.id))
        assertNotEquals(draft, paid.treatmentPlanId)
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT status FROM treatment_plans WHERE id = ?", String::class.java, paid.treatmentPlanId))
        assertTrue(financeController.listPayments(w.principal, w.id, 0, 50, null, null).any { it.id == paid.payment.id })
    }

    @Test
    fun `an instalment cannot be collected twice`() = rolledBack {
        val w = World("instalment")
        val plan = visitPlan(w.id)
        jdbc.update("INSERT INTO treatment_plan_lines (plan_id, title, unit_price_minor, currency) VALUES (?, 'Filling', 100000, 'UZS')", plan)
        val schedule = jdbc.queryForObject(
            """INSERT INTO installment_plans (treatment_plan_id, total_amount_minor, num_installments, start_date)
               VALUES (?, 100000, 2, current_date) RETURNING id""",
            Long::class.java, plan,
        )
        val item = jdbc.queryForObject(
            "INSERT INTO installment_items (installment_plan_id, sequence_number, due_date, amount_minor) VALUES (?, 1, current_date, 50000) RETURNING id",
            Long::class.java, schedule,
        )!!
        deskPayments.recordInstallment(w.principal, w.id, item, TreatmentPlanPayment.PaymentMethod.CASH, null)
        em.flush()
        jdbc.update("UPDATE installment_items SET status = 'PENDING' WHERE id = ?", item) // what a stale save does
        em.clear()

        val e = assertThrows<ResponseStatusException> {
            deskPayments.recordInstallment(w.principal, w.id, item, TreatmentPlanPayment.PaymentMethod.CASH, null)
        }
        assertEquals(400, e.statusCode.value())
        assertEquals("Already paid", e.reason)
        assertEquals(1L, count("SELECT count(*) FROM treatment_plan_payments WHERE plan_id = ?", plan))
    }

    @Test
    fun `an instalment saved with a currency that is not a code is refused`() = rolledBack {
        val w = World("instalment-currency")
        val plan = visitPlan(w.id)
        val schedule = jdbc.queryForObject(
            """INSERT INTO installment_plans (treatment_plan_id, total_amount_minor, currency, num_installments, start_date)
               VALUES (?, 100000, 'US', 2, current_date) RETURNING id""",
            Long::class.java, plan,
        )
        val item = jdbc.queryForObject(
            """INSERT INTO installment_items (installment_plan_id, sequence_number, due_date, amount_minor, currency)
               VALUES (?, 1, current_date, 50000, 'US') RETURNING id""",
            Long::class.java, schedule,
        )!!
        val e = assertThrows<ResponseStatusException> {
            deskPayments.recordInstallment(w.principal, w.id, item, TreatmentPlanPayment.PaymentMethod.CASH, null)
        }
        assertEquals(400, e.statusCode.value())
        assertEquals("Currency must be a three-letter code", e.reason)
        assertEquals(0L, count("SELECT count(*) FROM treatment_plan_payments WHERE plan_id = ?", plan))
    }

    @Test
    fun `schedule rows are validated as whole amounts within the bound`() = rolledBack {
        val plan = planWithLine()
        fun schedule(first: String, second: String) = moneyCall(
            "/api/clinics/${seedClinic()}/finance/installment-plans",
            """{"treatmentPlanId":$plan,"totalAmountMinor":1,"startDate":"2027-01-10","notes":null,
               "scheduleItems":[{"dueDate":"2027-01-10","amountMinor":$first},{"dueDate":"2027-02-10","amountMinor":$second}]}""",
        )
        val unbounded = schedule("${MAX_AMOUNT_MINOR + 1}", "1")
        assertEquals(400, unbounded.status, unbounded.contentAsString)
        assertEquals("VALIDATION", unbounded.json("$.code"))
        assertTrue("scheduleItems[0].amountMinor" in unbounded.contentAsString, unbounded.contentAsString) // the row's own bound
        assertMalformed(schedule("0.5", "0.5"))
        assertEquals(0L, count("SELECT count(*) FROM installment_plans WHERE treatment_plan_id = ?", plan))
    }

    @Test
    fun `a schedule that does not add up is refused without the amounts in the message`() = rolledBack {
        val plan = planWithLine()
        val response = moneyCall(
            "/api/clinics/${seedClinic()}/finance/installment-plans",
            """{"treatmentPlanId":$plan,"totalAmountMinor":100000,"startDate":"2027-01-10","notes":null,
               "scheduleItems":[{"dueDate":"2027-01-10","amountMinor":30000},{"dueDate":"2027-02-10","amountMinor":30000}]}""",
        )
        assertEquals(400, response.status, response.contentAsString)
        val message = response.json("$.message") as String
        assertTrue("do not add up" in message, message)
        assertFalse(message.any { it.isDigit() }, message)
    }

    // ---------- refusals and amounts ----------

    @Test
    fun `a paid visit is refused without a reference for a clinic that does not hold the payment`() = rolledBack {
        val v = visit(doctorId(OWNER), paymentStatus = "PAID")
        val e = coded { confirm(principal(OWNER), seedClinic(), v) }
        assertEquals(ErrorCode.PAYMENT_ALREADY_CONFIRMED, e.code)
        assertEquals("APP", e.extra["paymentChannel"])
        assertFalse("paymentRef" in e.extra)
    }

    @Test
    fun `a different amount without a note is refused and with a note is stored`() = rolledBack {
        val v = visit(doctorId(OWNER))
        assertEquals(ErrorCode.PAYMENT_NOTE_REQUIRED, coded { confirm(principal(OWNER), seedClinic(), v, amount = 40_000) }.code)
        val paid = confirm(principal(OWNER), seedClinic(), v, amount = 40_000, note = "Discount for a returning patient")
        em.flush()
        val row = jdbc.queryForMap("SELECT memo, expected_amount_minor, amount_minor FROM treatment_plan_payments WHERE id = ?", paid.payment.id)
        assertEquals("Discount for a returning patient", row["memo"])
        assertEquals(PRICE, row["expected_amount_minor"])
        assertEquals(40_000L, row["amount_minor"])
    }

    // ---------- not collected ----------

    @Test
    fun `not collected removes the visit from the queue and writes no money`() = rolledBack {
        val w = World("notcollected")
        val v = visit(w.owner.id)
        assertTrue(v in queueIds(w.principal, w.id))
        notCollected.mark(w.principal, w.id, v, "Patient left")
        assertFalse(v in queueIds(w.principal, w.id))
        assertEquals(0L, count("SELECT count(*) FROM treatment_plan_payments WHERE linked_appointment_id = ?", v))
        assertEquals("PAY_IN_CLINIC", paymentStatus(v))
        assertEquals(
            1L,
            count(
                "SELECT count(*) FROM clinic_finance_audit_log WHERE action_type = 'MARK_NOT_COLLECTED' AND entity_type = 'APPOINTMENT' AND entity_id = ?",
                v,
            ),
        )
        em.clear()
        assertEquals("PAY_IN_CLINIC", patientAppointments.getById(patientPrincipal(), v).paymentBadge)
    }

    @Test
    fun `a not collected visit can still be confirmed`() = rolledBack {
        val v = visit(doctorId(OWNER))
        notCollected.mark(principal(RECEPTIONIST), seedClinic(), v, "Card terminal down")
        confirm(principal(RECEPTIONIST), seedClinic(), v)
        assertEquals("PAID", paymentStatus(v))
    }

    // ---------- receipts ----------

    @Test
    fun `a receipt can be attached after confirming and is served to staff`() = rolledBack {
        val bytes = "%PDF-1.4 desk receipt".toByteArray()
        val documentsBefore = count("SELECT count(*) FROM patient_documents")
        withReceipt(bytes) { number, auth ->
            val download = mockMvc.perform(get(receiptPath(seedClinic(), "PAY-$number")).header("Authorization", auth)).andReturn().response
            assertEquals(200, download.status)
            assertArrayEquals(bytes, download.contentAsByteArray)
            assertEquals("application/pdf", download.contentType)
            assertEquals(documentsBefore, count("SELECT count(*) FROM patient_documents"))
            val key = jdbc.queryForObject(
                "SELECT r.file_path FROM clinic_payment_receipts r JOIN treatment_plan_payments p ON p.id = r.payment_id WHERE p.payment_number = ?",
                String::class.java, number,
            )!!
            assertTrue(key.startsWith("clinic-receipts/"), key)
            for (header in listOf(bearer(STAFF), null)) {
                val request = get("/$key").apply { header?.let { header("Authorization", it) } }
                assertNotEquals(200, mockMvc.perform(request).andReturn().response.status)
            }
        }
    }

    @Test
    fun `a receipt is found by PAY-12, pay-12 and 12`() = rolledBack {
        val bytes = "%PDF-1.4 three refs".toByteArray()
        withReceipt(bytes) { number, auth ->
            for (ref in listOf("PAY-$number", "pay-$number", "$number")) {
                val download = mockMvc.perform(get(receiptPath(seedClinic(), ref)).header("Authorization", auth)).andReturn().response
                assertEquals(200, download.status, ref)
                assertArrayEquals(bytes, download.contentAsByteArray, ref)
            }
        }
    }

    @Test
    fun `a doctor cannot read or attach a receipt`() = rolledBack {
        withReceipt("%PDF-1.4 doctor".toByteArray()) { number, _ ->
            val auth = bearer(DOCTOR)
            val read = mockMvc.perform(get(receiptPath(seedClinic(), "PAY-$number")).header("Authorization", auth)).andReturn().response
            val attach = mockMvc.perform(
                multipart(receiptPath(seedClinic(), "PAY-$number"))
                    .file(MockMultipartFile("file", "x.pdf", "application/pdf", "%PDF-1.4 x".toByteArray()))
                    .header("Authorization", auth),
            ).andReturn().response
            assertEquals(403, read.status)
            assertEquals(403, attach.status)
        }
    }

    // ---------- writers that could undo a paid visit ----------

    @Test
    fun `completing the visit after a confirm keeps it paid`() = rolledBack {
        val v = visit(doctorId(OWNER))
        val detached = em.find(Appointment::class.java, v).also { em.detach(it) }
        assertEquals(Appointment.PaymentStatus.PAY_IN_CLINIC, detached.paymentStatus)
        confirm(principal(OWNER), seedClinic(), v)
        em.flush()
        detached.status = Appointment.Status.COMPLETED
        appointments.save(detached)
        assertEquals("PAID", paymentStatus(v))
    }

    @Test
    fun `a doctor-side cancel of a confirmed visit asks for a refund`() = rolledBack {
        val v = visit(doctorId(OWNER))
        confirm(principal(OWNER), seedClinic(), v)
        em.flush()
        // The visit was confirmed on its day; a doctor cancels only a visit still ahead, so it is moved ahead first.
        jdbc.update("UPDATE appointments SET start_at = now() + interval '1 day', end_at = now() + interval '1 day 30 minutes' WHERE id = ?", v)
        em.clear()
        assertTrue(cancellation.cancelByDoctorManual(appointments.findById(v).orElseThrow()))
        em.flush()
        assertEquals(true, jdbc.queryForObject("SELECT refund_required FROM appointments WHERE id = ?", Boolean::class.java, v))
    }

    @Test
    fun `a late gateway answer leaves a refunded visit refunded`() = rolledBack {
        val v = visit(doctorId(OWNER), paymentStatus = "PENDING")
        jdbc.update("UPDATE appointments SET payment_status = 'REFUNDED' WHERE id = ?", v)
        gateway.onGatewayFailed(v, expired = false)
        assertEquals("REFUNDED", paymentStatus(v))
        gateway.onGatewayPaid(v)
        assertEquals("REFUNDED", paymentStatus(v))
    }

    @Test
    fun `after a confirm, sending the plan's lines back changes nothing`() = rolledBack {
        val w = World("lines")
        val v = visit(w.owner.id)
        val planId = confirm(w.principal, w.id, v).treatmentPlanId
        em.flush()
        jdbc.update("INSERT INTO treatment_plan_lines (plan_id, title, unit_price_minor, currency) VALUES (?, 'X-ray', 30000, 'UZS')", planId)
        val settlementLines = "SELECT id FROM treatment_plan_lines WHERE plan_id = ? AND origin = 'APPOINTMENT_SETTLEMENT'"
        val lineBefore = jdbc.queryForList(settlementLines, Long::class.java, planId)
        val before = plansController.getPlan(w.principal, planId)
        val auth = bearer(requireNotNull(w.owner.user.email))

        // What an installed build does: read the detail and send its `lines` back unchanged.
        val detail = mockMvc.perform(get("/api/treatment-plans/$planId/detail").header("Authorization", auth)).andReturn().response
        assertEquals(200, detail.status, detail.contentAsString)
        val lines = JsonPath.parse(detail.contentAsString).read<Any>("$.lines")
        assertEquals(1, (lines as List<*>).size)
        val replaced = mockMvc.perform(
            post("/api/treatment-plans/$planId/lines").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                .content(JsonPath.parse(lines).jsonString()),
        ).andReturn().response
        assertEquals(200, replaced.status, replaced.contentAsString)

        em.flush()
        em.clear()
        assertEquals(lineBefore, jdbc.queryForList(settlementLines, Long::class.java, planId))
        val after = plansController.getPlan(w.principal, planId)
        assertEquals(before.totalMinor, after.totalMinor)
        assertEquals(before.paidMinor, after.paidMinor)
        val row = requireNotNull(ledgerRow(w.principal, w.id, v))
        assertEquals(row.visitTotalMinor, row.visitCollectedMinor)
    }

    @Test
    fun `an old-style plan payment without the new flag may exceed the balance`() = rolledBack {
        val plan = planWithLine()
        // The body an installed build sends: no allowOverpayment, no Idempotency-Key.
        val response = mockMvc.perform(
            post("/api/treatment-plans/$plan/payments").header("Authorization", bearer(OWNER)).contentType(MediaType.APPLICATION_JSON)
                .content("""{"amountMinor":150000,"currency":"UZS","method":"CASH","memo":null}"""),
        ).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(150_000L, count("SELECT sum(amount_minor) FROM treatment_plan_payments WHERE plan_id = ?", plan))
    }

    // ---------- money amounts are whole minor units ----------

    private fun moneyCall(path: String, body: String): MockHttpServletResponse = mockMvc.perform(
        post(path).header("Authorization", bearer(OWNER)).header("Idempotency-Key", UUID.randomUUID().toString())
            .contentType(MediaType.APPLICATION_JSON).content(body),
    ).andReturn().response

    /** The answer the refund route gives a fractional amount. */
    private fun assertMalformed(response: MockHttpServletResponse) {
        assertEquals(400, response.status, response.contentAsString)
        assertEquals("MALFORMED_BODY", response.json("$.code"))
    }

    private fun planWithLine(): Long = jdbc.queryForObject(
        "INSERT INTO treatment_plans (clinic_id, patient_id, status, title) VALUES (?, ?, 'ACTIVE', 'Whole units') RETURNING id",
        Long::class.java, seedClinic(), jasur(),
    )!!.also { jdbc.update("INSERT INTO treatment_plan_lines (plan_id, title, unit_price_minor, currency) VALUES (?, 'Filling', 100000, 'UZS')", it) }

    private fun planPaid(plan: Long) = count("SELECT COALESCE(sum(amount_minor), 0) FROM treatment_plan_payments WHERE plan_id = ?", plan)

    @Test
    fun `confirm refuses a fractional amount and accepts one written with a zero fraction`() = rolledBack {
        val v = visit(doctorId(OWNER))
        val path = "/api/clinics/${seedClinic()}/finance/appointments/$v/confirm-payment"
        assertMalformed(moneyCall(path, """{"amountMinor":$PRICE.5,"method":"CASH"}"""))
        assertEquals(0L, settlements(v))
        val ok = moneyCall(path, """{"amountMinor":$PRICE.0,"method":"CASH"}""")
        assertEquals(200, ok.status, ok.contentAsString)
        assertEquals(PRICE, count("SELECT amount_minor FROM treatment_plan_payments WHERE linked_appointment_id = ?", v))
    }

    @Test
    fun `a desk payment refuses a fractional amount and accepts one written with a zero fraction`() = rolledBack {
        val plan = planWithLine()
        val path = "/api/clinics/${seedClinic()}/finance/payments"
        assertMalformed(moneyCall(path, """{"treatmentPlanId":$plan,"amountMinor":5000.5,"method":"CASH","memo":null}"""))
        assertEquals(0L, planPaid(plan))
        val ok = moneyCall(path, """{"treatmentPlanId":$plan,"amountMinor":5000.0,"method":"CASH","memo":null}""")
        assertEquals(200, ok.status, ok.contentAsString)
        assertEquals(5_000L, planPaid(plan))
    }

    @Test
    fun `a plan payment refuses a fractional amount and accepts one written with a zero fraction`() = rolledBack {
        val plan = planWithLine()
        val path = "/api/treatment-plans/$plan/payments"
        assertMalformed(moneyCall(path, """{"amountMinor":5000.5,"currency":"UZS","method":"CASH","memo":null}"""))
        assertEquals(0L, planPaid(plan))
        val ok = moneyCall(path, """{"amountMinor":5000.0,"currency":"UZS","method":"CASH","memo":null}""")
        assertEquals(200, ok.status, ok.contentAsString)
        assertEquals(5_000L, planPaid(plan))
    }

    @Test
    fun `compose refuses a fractional first payment and accepts one written with a zero fraction`() = rolledBack {
        fun compose(amount: String) = moneyCall(
            "/api/treatment-plans/compose",
            """{"plan":{"clinicId":${seedClinic()},"patientId":${jasur()},"attendingDoctorId":null,"title":"$marker compose",
               "diagnosis":null,"notes":null,"paymentReminderDays":null},
               "lines":[{"catalogItemId":null,"title":"Filling","quantity":1,"unitPriceMinor":100000}],
               "initialPayment":{"amountMinor":$amount,"method":"CASH","memo":null}}""",
        )
        fun composedPaid() = count(
            "SELECT COALESCE(sum(p.amount_minor), 0) FROM treatment_plan_payments p JOIN treatment_plans t ON t.id = p.plan_id WHERE t.title = ?",
            "$marker compose",
        )
        assertMalformed(compose("5000.5"))
        assertEquals(0L, count("SELECT count(*) FROM treatment_plans WHERE title = ?", "$marker compose"))
        val ok = compose("5000.0")
        assertEquals(200, ok.status, ok.contentAsString)
        assertEquals(5_000L, composedPaid())
    }

    @Test
    fun `an amount above the shared upper bound is refused`() = rolledBack {
        val over = MAX_AMOUNT_MINOR + 1
        val v = visit(doctorId(OWNER))
        val confirm = moneyCall("/api/clinics/${seedClinic()}/finance/appointments/$v/confirm-payment", """{"amountMinor":$over,"method":"CASH"}""")
        assertEquals(400, confirm.status, confirm.contentAsString)
        assertEquals("VALIDATION", confirm.json("$.code"))
        assertEquals(0L, settlements(v))
        val plan = planWithLine()
        val desk = moneyCall(
            "/api/clinics/${seedClinic()}/finance/payments",
            """{"treatmentPlanId":$plan,"amountMinor":$over,"method":"CASH","memo":null}""",
        )
        assertEquals(400, desk.status, desk.contentAsString)
        assertEquals("VALIDATION", desk.json("$.code"))
        assertEquals(0L, planPaid(plan))
    }

    @Test
    fun `a price or quantity above the shared upper bound is refused on every route that stores one`() = rolledBack {
        val over = MAX_AMOUNT_MINOR + 1
        val tooMany = MAX_LINE_QUANTITY + 1
        val clinic = seedClinic()
        val plan = planWithLine()
        val catalogItem = jdbc.queryForObject(
            "INSERT INTO treatment_plan_catalog_items (clinic_id, title, default_price_minor) VALUES (?, 'Bounded', 1000) RETURNING id",
            Long::class.java, clinic,
        )!!
        fun send(request: MockHttpServletRequestBuilder, body: String) = mockMvc.perform(
            request.header("Authorization", bearer(OWNER)).contentType(MediaType.APPLICATION_JSON).content(body),
        ).andReturn().response
        fun assertRefused(response: MockHttpServletResponse) = assertEquals(400, response.status, response.contentAsString)
        assertRefused(send(post("/api/treatment-plans/$plan/lines"), """[{"title":"X","quantity":$tooMany,"unitPriceMinor":1}]"""))
        assertRefused(send(post("/api/treatment-plans/$plan/lines"), """[{"title":"X","quantity":1,"unitPriceMinor":$over}]"""))
        // Each bound holds, but the line total does not: plan sums must not overflow.
        assertRefused(send(post("/api/treatment-plans/$plan/lines"), """[{"title":"X","quantity":2,"unitPriceMinor":$MAX_AMOUNT_MINOR}]"""))
        assertRefused(send(post("/api/treatment-plans/catalog-items"), """{"clinicId":$clinic,"title":"X","defaultPriceMinor":$over}"""))
        assertRefused(send(patch("/api/treatment-plans/catalog-items/$catalogItem"), """{"defaultPriceMinor":$over}"""))
        assertRefused(send(post("/api/doctors/me/services"), """{"title":"X","prices":[{"amountMinor":$over,"currency":"UZS"}]}"""))
        assertRefused(send(patch("/api/doctors/me/profile"), """{"consultationPriceMinor":$over}"""))
        val v = visit(doctorId(OWNER))
        listOf(
            """{"catalogItemId":$catalogItem,"quantity":$tooMany}""",
            """{"catalogItemId":$catalogItem,"unitPriceMinor":$over}""",
            """{"catalogItemId":$catalogItem,"unitPriceMinor":-1}""",
        ).forEach {
            val charge = moneyCall("/api/clinics/$clinic/appointments/$v/visit-charges", "[$it]")
            assertRefused(charge)
            assertEquals("VALIDATION", charge.json("$.code")) // the bound, not the catalog check
        }
        assertEquals(1000L, count("SELECT default_price_minor FROM treatment_plan_catalog_items WHERE id = ?", catalogItem))
    }

    // ---------- the doctor-side answers ----------

    @Test
    fun `the appointment and calendar answers carry the payment facts`() = rolledBack {
        val start = now().minus(1, DAYS)
        val v = visit(doctorId(DOCTOR), start)
        val receptionist = bearer(RECEPTIONIST)
        fun appointment(auth: String) = mockMvc.perform(get("/api/appointments/$v").header("Authorization", auth)).andReturn().response
        val day = start.atZone(ZoneId.of("Asia/Tashkent")).toLocalDate()
        fun calendarEntry(auth: String): Map<*, *> {
            val calendar = mockMvc.perform(
                get("/api/calendar").param("day", day.toString()).param("doctorId", doctorId(DOCTOR).toString()).header("Authorization", auth),
            ).andReturn().response
            assertEquals(200, calendar.status, calendar.contentAsString)
            return (calendar.json("$[?(@.appointmentId == $v)]") as List<*>).single() as Map<*, *>
        }
        val doctorAuth = bearer(DOCTOR)
        assertEquals(true, appointment(receptionist).json("$.canConfirmPayment"))
        assertEquals(false, appointment(doctorAuth).json("$.canConfirmPayment"))
        assertEquals(true, calendarEntry(receptionist)["canConfirmPayment"])
        assertEquals(false, calendarEntry(doctorAuth)["canConfirmPayment"])

        val paid = confirm(principal(RECEPTIONIST), seedClinic(), v)
        em.flush()
        em.clear()

        val ref = "PAY-${paid.payment.paymentNumber}"
        val dto = appointment(receptionist)
        assertEquals(200, dto.status, dto.contentAsString)
        assertEquals("CLINIC", dto.json("$.paymentChannel"))
        assertEquals(ref, dto.json("$.paymentRef"))
        assertNotNull(dto.json("$.paidAt"))
        assertEquals(seedClinic(), (dto.json("$.clinicId") as Number).toLong())

        val fields = calendarEntry(receptionist)
        assertEquals("CLINIC", fields["paymentChannel"])
        assertEquals(ref, fields["paymentRef"])
        assertNotNull(fields["paidAt"])
        assertEquals(seedClinic(), (fields["clinicId"] as Number).toLong())
    }

    // ---------- desk booking (D7) ----------

    /** Books a free slot of seed doctor 1's schedule (Monday to Friday, 9 to 17 in Tashkent) three weeks ahead. */
    private fun book(serviceId: Long?): Long {
        val zone = ZoneId.of("Asia/Tashkent")
        var day = java.time.LocalDate.now(zone).plusDays(21)
        while (day.dayOfWeek.value > 5) day = day.plusDays(1)
        val start = day.atTime(10, 0).atZone(zone).toInstant()
        val service = serviceId?.let { ""","serviceId":$it""" }.orEmpty()
        val response = mockMvc.perform(
            post("/api/schedule/book").header("Authorization", bearer(OWNER)).contentType(MediaType.APPLICATION_JSON)
                .content("""{"startAt":"$start","slotMinutes":30,"patientId":${jasur()},"isVideo":false$service}"""),
        ).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        return (response.json("$.id") as Number).toLong()
    }

    @Test
    fun `a desk booking with a service reaches approvals`() = rolledBack {
        val service = jdbc.queryForObject(
            "SELECT id FROM doctor_services WHERE doctor_id = ? AND title = 'Follow-up visit' ORDER BY id LIMIT 1", Long::class.java, doctorId(OWNER),
        )!!
        val price = jdbc.queryForObject(
            "SELECT amount_minor FROM doctor_service_prices WHERE service_id = ? ORDER BY id LIMIT 1", Long::class.java, service,
        )
        val v = book(service)
        em.flush()
        val row = jdbc.queryForMap("SELECT payment_status, payment_amount_minor FROM appointments WHERE id = ?", v)
        assertEquals("PAY_IN_CLINIC", row["payment_status"])
        assertEquals(price, row["payment_amount_minor"])
        assertTrue(v in queueIds(principal(OWNER), seedClinic()))
        em.clear()
        assertEquals("PAY_IN_CLINIC", patientAppointments.getById(patientPrincipal(), v).paymentBadge)
    }

    @Test
    fun `a desk booking without a service is as before`() = rolledBack {
        val v = book(null)
        assertEquals("NOT_REQUIRED", paymentStatus(v))
        assertFalse(v in queueIds(principal(OWNER), seedClinic()))
    }

    // ---------- numbers ----------

    @Test
    fun `desk and online payments share one number sequence`() = rolledBack {
        val online = jdbc.queryForObject(
            """INSERT INTO payments (external_ref, gateway, kind, status, amount_minor, currency, created_at, updated_at)
               VALUES (?, 'CLICK', 'CONSULTATION', 'PENDING', 1000, 'UZS', now(), now()) RETURNING payment_number""",
            Long::class.java, "w13-${UUID.randomUUID()}",
        )!!
        val currval = "SELECT currval('payment_number_seq')"
        assertEquals(online, jdbc.queryForObject(currval, Long::class.java)) // this session drew the online number from it
        val desk = requireNotNull(confirm(principal(OWNER), seedClinic(), visit(doctorId(OWNER))).payment.paymentNumber)
        assertEquals(desk, jdbc.queryForObject(currval, Long::class.java)) // and then the desk number
        assertNotEquals(online, desk)
        for (number in listOf(online, desk)) {
            assertEquals(
                1L,
                count(
                    "SELECT (SELECT count(*) FROM payments WHERE payment_number = ?) + (SELECT count(*) FROM treatment_plan_payments WHERE payment_number = ?)",
                    number, number,
                ),
            )
        }
    }

    @Test
    fun `no settlement exists for a visit that is not paid`() {
        // Every test above also runs this query at the end of its own transaction (see rolledBack).
        assertEquals(emptyList<Long>(), jdbc.queryForList(RECONCILIATION, Long::class.java))
    }
}
