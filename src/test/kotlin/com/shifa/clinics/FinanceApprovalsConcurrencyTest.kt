package com.shifa.clinics

import com.shifa.ApplicationContextTest
import com.shifa.clinics.application.AppointmentPaymentConfirmationService
import com.shifa.clinics.application.AppointmentPaymentNotCollectedService
import com.shifa.clinics.application.ConfirmPaymentCommand
import com.shifa.clinics.application.DeskPaymentAccess
import com.shifa.clinics.application.DeskPaymentCommand
import com.shifa.clinics.application.DeskPaymentService
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.TreatmentPlanRepository
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import com.shifa.shared.security.JwtService
import com.shifa.shared.security.PrincipalResolverService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit.DAYS
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * BE-W13 with committed rows: what only two real transactions can show (row locks, the unique index, a failed confirm
 * leaving nothing behind, the plan re-read under its lock). Every test works on a patient it creates, so nothing it
 * deletes can belong to another test; `@AfterEach` deletes what it made, children first.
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
class FinanceApprovalsConcurrencyTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var dataSource: javax.sql.DataSource
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var principals: PrincipalResolverService
    @Autowired lateinit var confirmation: AppointmentPaymentConfirmationService
    @Autowired lateinit var notCollected: AppointmentPaymentNotCollectedService
    @Autowired lateinit var deskPayments: DeskPaymentService
    @Autowired lateinit var plans: TreatmentPlanRepository
    @Autowired lateinit var jwt: JwtService
    @Autowired lateinit var mockMvc: MockMvc

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()

        const val PRICE = 50_000L
    }

    private var patientId = 0L

    private fun userId(email: String) = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long::class.java, email)!!
    private fun owner() = principals.getPrincipalForToken(userId("seed.doctor1@shifa.dev"), "DOCTOR")
    private fun receptionist() = principals.getPrincipalForToken(userId("seed.receptionist@shifa.dev"), "CLINIC_STAFF")
    private fun clinicId(): Long = jdbc.queryForObject("SELECT id FROM clinics WHERE name = 'Shifa Dev Clinic' ORDER BY id LIMIT 1", Long::class.java)!!
    private fun doctorId(): Long =
        jdbc.queryForObject("SELECT id FROM doctor_profiles WHERE user_id = ?", Long::class.java, userId("seed.doctor1@shifa.dev"))!!

    @BeforeEach
    fun createPatient() {
        patientId = jdbc.queryForObject(
            "INSERT INTO patient_profiles (full_name) VALUES (?) RETURNING id", Long::class.java, "W13 ${UUID.randomUUID()}",
        )!!
    }

    /** Children first: audit rows, receipts, marks, records, plans (lines and payments cascade), visits, the patient. */
    @AfterEach
    fun deleteWhatTheTestMade() {
        val visits = "SELECT id FROM appointments WHERE patient_id = $patientId"
        val plansOf = "SELECT id FROM treatment_plans WHERE patient_id = $patientId"
        jdbc.update(
            """DELETE FROM clinic_finance_audit_log
               WHERE (entity_type = 'TREATMENT_PLAN_PAYMENT' AND entity_id IN (SELECT id FROM treatment_plan_payments WHERE plan_id IN ($plansOf)))
                  OR (entity_type = 'APPOINTMENT' AND entity_id IN ($visits))""",
        )
        jdbc.update("DELETE FROM clinic_payment_receipts WHERE payment_id IN (SELECT id FROM treatment_plan_payments WHERE plan_id IN ($plansOf))")
        jdbc.update("DELETE FROM appointment_payment_not_collected WHERE appointment_id IN ($visits)")
        jdbc.update("DELETE FROM financial_records WHERE patient_id = ?", patientId)
        jdbc.update("DELETE FROM notifications WHERE patient_id = ?", patientId)
        jdbc.update("DELETE FROM treatment_plans WHERE patient_id = ?", patientId)
        jdbc.update("DELETE FROM appointments WHERE patient_id = ?", patientId)
        jdbc.update("DELETE FROM patient_profiles WHERE id = ?", patientId)
    }

    /** A committed pay-in-clinic visit of seed doctor 1, yesterday. */
    private fun visit(): Long {
        val start = Instant.now().minus(1, DAYS)
        return jdbc.queryForObject(
            """INSERT INTO appointments (doctor_id, patient_id, start_at, end_at, location, status, payment_status,
                   payment_amount_minor, payment_currency)
               VALUES (?, ?, ?, ?, 'Clinic', 'CONFIRMED', 'PAY_IN_CLINIC', $PRICE, 'UZS') RETURNING id""",
            Long::class.java, doctorId(), patientId, Timestamp.from(start), Timestamp.from(start.plusSeconds(1800)),
        )!!
    }

    /** A committed VISIT plan of the seed clinic for the test's patient; a confirm uses it (one plan per currency). */
    private fun visitPlan(): Long = jdbc.queryForObject(
        "INSERT INTO treatment_plans (clinic_id, patient_id, status, title, plan_kind) VALUES (?, ?, 'ACTIVE', 'Visit charges', 'VISIT') RETURNING id",
        Long::class.java, clinicId(), patientId,
    )!!

    private fun confirm(principal: Any, visitId: Long, reference: String? = null) = confirmation.confirm(
        principal, clinicId(), visitId, ConfirmPaymentCommand(PRICE, TreatmentPlanPayment.PaymentMethod.CASH, null, null, reference, null),
    )

    private fun count(sql: String, vararg args: Any): Long = jdbc.queryForObject(sql, Long::class.java, *args)!!

    private fun settlements(visitId: Long) =
        count("SELECT count(*) FROM treatment_plan_payments WHERE linked_appointment_id = ? AND kind = 'APPOINTMENT_SETTLEMENT'", visitId)

    private fun paymentStatus(visitId: Long) =
        jdbc.queryForObject("SELECT payment_status FROM appointments WHERE id = ?", String::class.java, visitId)

    /** Runs both actions on two threads released together; the failures (null = success). */
    private fun race(first: () -> Unit, second: () -> Unit): List<Throwable?> {
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf(first, second).map { action ->
                pool.submit<Throwable?> { ready.countDown(); start.await(); runCatching(action).exceptionOrNull() }
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS))
            start.countDown()
            return futures.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `two confirms at the same time with different keys write one payment`() {
        val v = visit()
        val (owner, receptionist) = owner() to receptionist()
        val failures = race({ confirm(owner, v) }, { confirm(receptionist, v) })
        assertEquals(1, failures.count { it == null }, failures.toString())
        assertEquals(ErrorCode.PAYMENT_ALREADY_CONFIRMED, (failures.single { it != null } as CodedStatusException).code)
        assertEquals(1L, settlements(v))
        assertEquals(1L, count("SELECT count(*) FROM treatment_plan_lines WHERE linked_appointment_id = ? AND origin = 'APPOINTMENT_SETTLEMENT'", v))
        assertEquals(
            1L,
            count(
                """SELECT count(*) FROM clinic_finance_audit_log WHERE action_type = 'CONFIRM_APPOINTMENT_PAYMENT'
                   AND entity_id IN (SELECT id FROM treatment_plan_payments WHERE linked_appointment_id = ?)""",
                v,
            ),
        )
    }

    @Test
    fun `confirm and not collected at the same time leave one consistent state`() {
        val v = visit()
        val (owner, receptionist, clinicId) = Triple(owner(), receptionist(), clinicId())
        val (confirmFailure, markFailure) = race({ confirm(receptionist, v) }, { notCollected.mark(owner, clinicId, v, "Left without paying") })
        // The confirm always succeeds (a mark does not block it); the mark is refused only when the confirm came first.
        assertEquals(null, confirmFailure)
        markFailure?.let { assertEquals(ErrorCode.PAYMENT_ALREADY_CONFIRMED, (it as CodedStatusException).code) }
        assertEquals("PAID", paymentStatus(v))
        assertEquals(1L, settlements(v))
        val paidAt = jdbc.queryForObject(
            "SELECT recorded_at FROM treatment_plan_payments WHERE linked_appointment_id = ?", OffsetDateTime::class.java, v,
        )!!
        val markedAt = jdbc.queryForList("SELECT created_at FROM appointment_payment_not_collected WHERE appointment_id = ?", OffsetDateTime::class.java, v)
        assertEquals(if (markFailure == null) 1 else 0, markedAt.size)
        markedAt.forEach { assertFalse(it?.isAfter(paidAt) == true, "a mark written after the settlement") }
    }

    @Test
    fun `a confirm that fails writes nothing`() {
        val v = visit()
        // Longer than the column (64); bean validation is bypassed by calling the service. The insert fails after the line.
        val failure = runCatching { confirm(owner(), v, reference = "R".repeat(100)) }.exceptionOrNull()
        assertTrue(generateSequence(failure) { it.cause }.any { it.message?.contains("character varying(64)") == true }, "$failure")
        assertEquals(0L, count("SELECT count(*) FROM treatment_plan_lines WHERE linked_appointment_id = ?", v))
        assertEquals(0L, count("SELECT count(*) FROM treatment_plan_payments WHERE linked_appointment_id = ?", v))
        assertEquals(
            0L,
            count(
                "SELECT count(*) FROM clinic_finance_audit_log WHERE action_type = 'CONFIRM_APPOINTMENT_PAYMENT' AND details->>'appointmentId' = ?",
                v.toString(),
            ),
        )
        assertEquals("PAY_IN_CLINIC", paymentStatus(v))
    }

    /**
     * Orchestrator item 1: the plan row is re-read under its lock. The plan is loaded first (as `visitPlanFor` does),
     * another transaction then commits a status, and the payment's totals save must not write the old status back.
     */
    @Test
    fun `a payment after a concurrent status change keeps the new status`() {
        val planId = visitPlan()
        jdbc.update("INSERT INTO treatment_plan_lines (plan_id, title, unit_price_minor, currency) VALUES (?, 'Filling', 100000, 'UZS')", planId)
        TransactionTemplate(tx).executeWithoutResult {
            assertEquals("ACTIVE", plans.findById(planId).orElseThrow().status.name) // now managed, with the old status
            TransactionTemplate(tx).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }.executeWithoutResult {
                jdbc.update("UPDATE treatment_plans SET status = 'ON_HOLD' WHERE id = ?", planId)
            }
            deskPayments.record(
                DeskPaymentCommand(owner(), DeskPaymentAccess.FINANCE_ROUTE, planId, 10_000, "UZS", TreatmentPlanPayment.PaymentMethod.CASH, null),
            )
        }
        assertEquals("ON_HOLD", jdbc.queryForObject("SELECT status FROM treatment_plans WHERE id = ?", String::class.java, planId))
        assertEquals(10_000L, count("SELECT paid_amount_minor FROM treatment_plans WHERE id = ?", planId))
    }

    @Test
    fun `a plan cancelled while a confirm waits for it does not get the settlement`() = closedWhileConfirmWaits("CANCELLED")

    @Test
    fun `a plan put back to draft while a confirm waits for it does not get the settlement`() = closedWhileConfirmWaits("DRAFT")

    /** Sequential: the plan is [status] before the confirm starts, so the rule skips it and opens a new ACTIVE one. */
    private fun closedWhileConfirmWaits(status: String) {
        val planId = visitPlan()
        val v = visit()
        val used = confirmWhilePlanChanges(planId, status, v).getOrThrow()
        assertTrue(used != planId, "the settlement landed in the $status plan")
        assertEquals(
            listOf("ACTIVE" to "VISIT"),
            jdbc.query("SELECT status, plan_kind FROM treatment_plans WHERE id = ?", { rs, _ -> rs.getString(1) to rs.getString(2) }, used),
        )
        assertEquals(0L, count("SELECT count(*) FROM treatment_plan_lines WHERE plan_id = ?", planId))
        assertEquals(1L, settlements(v))
    }

    /** An older fitting plan and a newer one the rule takes first; the newer one is closed while the confirm waits. */
    private fun olderAndNewerPlan(): Pair<Long, Long> {
        val older = visitPlan()
        jdbc.update("UPDATE treatment_plans SET created_at = now() - interval '1 day' WHERE id = ?", older)
        return older to visitPlan()
    }

    @Test
    fun `when the chosen plan is closed meanwhile the rule run again under the lock picks the next fitting plan`() {
        val (older, newer) = olderAndNewerPlan()
        val v = visit()
        assertEquals(older, confirmWhilePlanChanges(newer, "ON_HOLD", v).getOrThrow())
        assertEquals(1L, settlements(v))
    }

    @Test
    fun `a confirm does not wait for a second plan while it holds the first, it answers 409 and writes nothing`() {
        val (older, newer) = olderAndNewerPlan()
        val v = visit()
        dataSource.connection.use { other ->
            other.autoCommit = false
            other.createStatement().execute("SELECT id FROM treatment_plans WHERE id = $older FOR UPDATE")
            try {
                val failure = confirmWhilePlanChanges(newer, "ON_HOLD", v).exceptionOrNull()
                assertEquals(HttpStatus.CONFLICT, (failure as ResponseStatusException).statusCode)
            } finally {
                other.rollback()
            }
        }
        assertEquals(0L, settlements(v))
        assertEquals(0L, count("SELECT count(*) FROM treatment_plan_lines WHERE linked_appointment_id = ?", v))
        assertEquals("PAY_IN_CLINIC", paymentStatus(v))
    }

    /**
     * FU-B2: another transaction holds [planId] with a new [status]; it commits only once the confirm of [visitId] waits
     * for that plan's lock. The plan the settlement went to, or the confirm's failure.
     */
    private fun confirmWhilePlanChanges(planId: Long, status: String, visitId: Long): Result<Long> {
        val owner = owner()
        dataSource.connection.use { statusChange ->
            statusChange.autoCommit = false
            statusChange.createStatement().execute("UPDATE treatment_plans SET status = '$status' WHERE id = $planId")
            val blocker = statusChange.createStatement().executeQuery("SELECT pg_backend_pid()").use { it.next(); it.getInt(1) }
            val pool = Executors.newSingleThreadExecutor()
            try {
                val done = pool.submit<Result<Long>> { runCatching { confirm(owner, visitId).treatmentPlanId } }
                awaitWaitingOn("%from treatment_plans%for no key update%", blocker)
                statusChange.commit()
                return done.get(60, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
                statusChange.rollback()
            }
        }
    }

    /**
     * FU-B2: a desk payment holds the plan uncommitted; `PATCH /api/treatment-plans/{id}/status` waits behind it. Its
     * whole-row save must keep the totals the payment committed, as well as set the new status.
     */
    @Test
    fun `a status change that waits behind a payment keeps the payment's totals`() {
        val planId = visitPlan()
        visit() // the patient is the seed doctor's
        jdbc.update("INSERT INTO treatment_plan_lines (plan_id, title, unit_price_minor, currency) VALUES (?, 'Filling', 100000, 'UZS')", planId)
        val ownerUserId = userId("seed.doctor1@shifa.dev")
        val issued = jwt.generate(ownerUserId, "seed.doctor1@shifa.dev", "DOCTOR")
        jdbc.update("INSERT INTO user_sessions (user_id, token_jti, expires_at) VALUES (?, ?, now() + interval '1 hour')", ownerUserId, issued.jti)
        val owner = owner()
        val paid = CountDownLatch(1)
        val release = CountDownLatch(1)
        var payerPid = 0
        val pool = Executors.newFixedThreadPool(2)
        try {
            val payment = pool.submit {
                TransactionTemplate(tx).executeWithoutResult {
                    deskPayments.record(
                        DeskPaymentCommand(owner, DeskPaymentAccess.FINANCE_ROUTE, planId, 10_000, "UZS", TreatmentPlanPayment.PaymentMethod.CASH, null),
                    )
                    payerPid = jdbc.queryForObject("SELECT pg_backend_pid()", Int::class.java)!!
                    paid.countDown()
                    assertTrue(release.await(30, TimeUnit.SECONDS))
                }
            }
            assertTrue(paid.await(30, TimeUnit.SECONDS))
            val patch = pool.submit<Int> {
                mockMvc.perform(
                    patch("/api/treatment-plans/$planId/status").header("Authorization", "Bearer ${issued.token}")
                        .contentType(MediaType.APPLICATION_JSON).content("""{"status":"ON_HOLD"}"""),
                ).andReturn().response.status
            }
            awaitWaitingOn("%treatment_plans%", payerPid)
            release.countDown()
            payment.get(60, TimeUnit.SECONDS)
            assertEquals(200, patch.get(60, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
            jdbc.update("DELETE FROM user_sessions WHERE token_jti = ?", issued.jti)
        }
        assertEquals(
            listOf(Triple("ON_HOLD", 10_000L, 90_000L)),
            jdbc.query("SELECT status, paid_amount_minor, remaining_amount_minor FROM treatment_plans WHERE id = ?", { rs, _ ->
                Triple(rs.getString(1), rs.getLong(2), rs.getLong(3))
            }, planId),
        )
    }

    /** Waits until a statement like [pattern] waits for a lock (one the session [blockerPid] holds, when given). */
    private fun awaitWaitingOn(pattern: String, blockerPid: Int? = null) {
        val blocked = blockerPid?.let { " AND $it = ANY(pg_blocking_pids(pid))" }.orEmpty()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (count("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE ?$blocked", pattern) == 0L) {
            assertTrue(System.nanoTime() < deadline, "no confirm statement waits on $pattern")
            Thread.sleep(20)
        }
    }

    /** Final check 7: the clause of the row locks a confirm takes, read from the statement while it waits for each lock. */
    @Test
    fun `a confirm locks the visit and then the plan with FOR NO KEY UPDATE`() {
        val planId = visitPlan()
        val v = visit()
        val owner = owner()
        dataSource.connection.use { visitLock ->
            dataSource.connection.use { planLock ->
                visitLock.autoCommit = false
                planLock.autoCommit = false
                visitLock.createStatement().execute("SELECT id FROM appointments WHERE id = $v FOR UPDATE")
                planLock.createStatement().execute("SELECT id FROM treatment_plans WHERE id = $planId FOR UPDATE")
                val pool = Executors.newSingleThreadExecutor()
                try {
                    val done = pool.submit<Long> { confirm(owner, v).treatmentPlanId }
                    awaitWaitingOn("%from appointments%for no key update%")
                    visitLock.commit()
                    awaitWaitingOn("%from treatment_plans%for no key update%")
                    planLock.commit()
                    assertEquals(planId, done.get(60, TimeUnit.SECONDS))
                } finally {
                    pool.shutdownNow()
                    visitLock.rollback()
                    planLock.rollback()
                }
            }
        }
    }
}
