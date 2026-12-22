package com.shifa.clinics

import com.shifa.ApplicationContextTest
import com.shifa.clinics.api.ClinicFinanceController
import com.shifa.clinics.api.TreatmentPlanController
import com.shifa.clinics.api.dto.ComposeTreatmentPlanRequest
import com.shifa.clinics.api.dto.CreatePlanRequest
import com.shifa.clinics.api.dto.FinanceAuditLogDto
import com.shifa.clinics.api.dto.LineReq
import com.shifa.clinics.api.dto.PaymentReq
import com.shifa.clinics.api.dto.RecordPaymentRequest
import com.shifa.clinics.application.ClinicFinanceAuditService
import com.shifa.clinics.application.DeskPaymentService
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import com.shifa.shared.security.DoctorPrincipal
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * BE-W1 against PostgreSQL with the dev seed: every desk payment goes through [DeskPaymentService], with its audit row,
 * currency and overpayment rules and its row locks. Same context as [ApplicationContextTest] (cached). Writes run in a
 * rolled-back transaction; the race tests need committed rows and delete them in `finally`.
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
class DeskPaymentIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var em: EntityManager
    @Autowired lateinit var principals: com.shifa.shared.security.PrincipalResolverService
    @Autowired lateinit var plansController: TreatmentPlanController
    @Autowired lateinit var financeController: ClinicFinanceController
    @Autowired lateinit var deskPayments: DeskPaymentService
    @Autowired lateinit var auditService: ClinicFinanceAuditService

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()
    }

    private fun userId(email: String) = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long::class.java, email)!!
    private fun doctor1() = principals.getPrincipalForToken(userId("seed.doctor1@shifa.dev"), "DOCTOR") as DoctorPrincipal
    private fun clinicId(): Long = jdbc.queryForObject("SELECT id FROM clinics WHERE name = 'Shifa Dev Clinic' ORDER BY id LIMIT 1", Long::class.java)!!
    private fun patientId(): Long =
        jdbc.queryForObject("SELECT id FROM patient_profiles WHERE full_name = 'Jasur Aliyev' ORDER BY id LIMIT 1", Long::class.java)!!

    private fun <T> rolledBack(block: () -> T): T =
        TransactionTemplate(tx).execute { status -> block().also { status.setRollbackOnly() } }!!

    /** An ACTIVE plan of the seed clinic with one line; committed unless called inside a transaction. */
    private fun newPlan(lineMinor: Long = 100_000, currency: String = "UZS"): Long {
        val planId = jdbc.queryForObject(
            "INSERT INTO treatment_plans (clinic_id, patient_id, status, title) VALUES (?, ?, 'ACTIVE', 'Desk payment test') RETURNING id",
            Long::class.java, clinicId(), patientId(),
        )!!
        jdbc.update("INSERT INTO treatment_plan_lines (plan_id, title, unit_price_minor, currency) VALUES (?, 'Filling', ?, ?)", planId, lineMinor, currency)
        return planId
    }

    private fun cleanUp(planId: Long) {
        jdbc.update(
            """DELETE FROM clinic_finance_audit_log
               WHERE (entity_type = 'TREATMENT_PLAN_PAYMENT' AND entity_id IN (SELECT id FROM treatment_plan_payments WHERE plan_id = ?))
                  OR (entity_type = 'INSTALLMENT_ITEM' AND entity_id IN (
                      SELECT ii.id FROM installment_items ii JOIN installment_plans ip ON ip.id = ii.installment_plan_id
                      WHERE ip.treatment_plan_id = ?))""",
            planId, planId,
        )
        jdbc.update("DELETE FROM financial_records WHERE treatment_plan_id = ?", planId)
        jdbc.update("DELETE FROM notifications WHERE treatment_plan_id = ?", planId)
        jdbc.update("DELETE FROM treatment_plans WHERE id = ?", planId) // lines, payments, instalments cascade
    }

    private fun payment(planId: Long, amountMinor: Long, currency: String = "UZS", allowOverpayment: Boolean? = null, recordId: Long? = null) =
        RecordPaymentRequest(
            treatmentPlanId = planId, amountMinor = amountMinor, currency = currency, method = TreatmentPlanPayment.PaymentMethod.CASH,
            memo = null, financialRecordId = recordId, allowOverpayment = allowOverpayment,
        )

    private fun auditOf(paymentId: Long): Map<String, Any?> {
        em.flush()
        return jdbc.queryForMap(
            """SELECT user_id, details->>'amountMinor' AS amount, details->>'overpayment' AS overpayment
               FROM clinic_finance_audit_log WHERE entity_type = 'TREATMENT_PLAN_PAYMENT' AND entity_id = ?""",
            paymentId,
        )
    }

    private fun paymentCount(planId: Long) =
        jdbc.queryForObject("SELECT count(*) FROM treatment_plan_payments WHERE plan_id = ?", Long::class.java, planId)

    /** Runs [action] on two threads released together once both are ready; the failures (null = success). */
    private fun race(action: () -> Unit): List<Throwable?> {
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = List(2) { pool.submit<Throwable?> { ready.countDown(); start.await(); runCatching(action).exceptionOrNull() } }
            ready.await(30, TimeUnit.SECONDS)
            start.countDown()
            return futures.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun composeRequest(initialMinor: Long, allowOverpayment: Boolean?) = ComposeTreatmentPlanRequest(
        plan = CreatePlanRequest(
            clinicId = clinicId(), patientId = patientId(), attendingDoctorId = null, title = "Desk compose test",
            diagnosis = null, notes = null, paymentReminderDays = null,
        ),
        lines = listOf(LineReq(catalogItemId = null, title = "Filling", quantity = 1, unitPriceMinor = 100_000)),
        initialPayment = PaymentReq(
            amountMinor = initialMinor, method = TreatmentPlanPayment.PaymentMethod.CASH, memo = null, allowOverpayment = allowOverpayment,
        ),
        status = TreatmentPlan.Status.ACTIVE,
    )

    @Test
    fun `the finance route stores an audit row with actor and amounts`() {
        val principal = doctor1()
        rolledBack {
            val planId = newPlan()
            val dto = financeController.recordPayment(principal, clinicId(), payment(planId, 40_000))
            val audit = auditOf(dto.id)
            assertEquals(principal.profile.user.id, audit["user_id"])
            assertEquals("40000", audit["amount"])
            assertEquals(principal.profile.user.id, dto.recordedByUserId)
            assertEquals("Ulugbek Karimov", dto.recordedByName)
        }
    }

    @Test
    fun `the plan route goes through the recorder`() {
        rolledBack {
            val planId = newPlan()
            plansController.recordPayment(doctor1(), planId, PaymentReq(amountMinor = 30_000, method = TreatmentPlanPayment.PaymentMethod.CASH, memo = null))
            em.flush()
            val paymentId = jdbc.queryForObject("SELECT id FROM treatment_plan_payments WHERE plan_id = ?", Long::class.java, planId)!!
            assertEquals("30000", auditOf(paymentId)["amount"])
            assertEquals(
                1L,
                jdbc.queryForObject("SELECT count(*) FROM financial_records WHERE treatment_plan_id = ? AND record_type = 'RECEIPT'", Long::class.java, planId),
            )
        }
    }

    @Test
    fun `the plan route still admits a member without finance access`() {
        val staff = principals.getPrincipalForToken(userId("seed.staff@shifa.dev"), "CLINIC_STAFF")
        rolledBack {
            val planId = newPlan()
            plansController.recordPayment(staff, planId, PaymentReq(amountMinor = 10_000, method = TreatmentPlanPayment.PaymentMethod.CASH, memo = null))
            em.flush()
            assertEquals(1L, paymentCount(planId))
        }
    }

    @Test
    fun `the plan route refuses another currency`() {
        rolledBack {
            val planId = newPlan()
            val e = assertThrows<CodedStatusException> {
                plansController.recordPayment(
                    doctor1(), planId, PaymentReq(amountMinor = 10_000, currency = "USD", method = TreatmentPlanPayment.PaymentMethod.CASH, memo = null),
                )
            }
            assertEquals(ErrorCode.PAYMENT_CURRENCY_MISMATCH, e.code)
            assertEquals("UZS", e.extra["planCurrency"])
        }
    }

    @Test
    fun `a request without the flag may overpay, as installed builds do`() {
        rolledBack {
            val planId = newPlan()
            val dto = financeController.recordPayment(doctor1(), clinicId(), payment(planId, 150_000))
            assertEquals("true", auditOf(dto.id)["overpayment"])
        }
    }

    @Test
    fun `a request with the flag false is refused and nothing is written`() {
        rolledBack {
            val planId = newPlan()
            val e = assertThrows<CodedStatusException> {
                financeController.recordPayment(doctor1(), clinicId(), payment(planId, 150_000, allowOverpayment = false))
            }
            assertEquals(ErrorCode.PAYMENT_EXCEEDS_OUTSTANDING, e.code)
            assertEquals(100_000L, e.extra["outstandingMinor"])
            em.flush()
            assertEquals(0L, paymentCount(planId))
        }
    }

    @Test
    fun `the cap counts only the plan's currency, never a legacy payment in another one`() {
        rolledBack {
            val planId = newPlan(lineMinor = 100, currency = "USD")
            jdbc.update("INSERT INTO treatment_plan_payments (plan_id, amount_minor, currency, method) VALUES (?, 50000, 'UZS', 'CASH')", planId)
            financeController.recordPayment(doctor1(), clinicId(), payment(planId, 60, currency = "USD", allowOverpayment = false))
            val e = assertThrows<CodedStatusException> {
                financeController.recordPayment(doctor1(), clinicId(), payment(planId, 50, currency = "USD", allowOverpayment = false))
            }
            assertEquals(ErrorCode.PAYMENT_EXCEEDS_OUTSTANDING, e.code)
            assertEquals(40L, e.extra["outstandingMinor"])
            assertEquals("USD", e.extra["currency"])
        }
    }

    @Test
    fun `compose with the flag false and a first payment above the balance writes nothing`() {
        val count = { jdbc.queryForObject("SELECT count(*) FROM treatment_plans", Long::class.java) }
        val before = count()
        val e = assertThrows<CodedStatusException> { plansController.composePlan(doctor1(), composeRequest(150_000, allowOverpayment = false)) }
        assertEquals(ErrorCode.PAYMENT_EXCEEDS_OUTSTANDING, e.code)
        assertEquals(before, count())
    }

    @Test
    fun `compose without the flag is accepted as before`() {
        rolledBack {
            val detail = plansController.composePlan(doctor1(), composeRequest(150_000, allowOverpayment = null))
            assertEquals(150_000, detail.summary.paidMinor)
            em.flush()
            val paymentId = jdbc.queryForObject("SELECT id FROM treatment_plan_payments WHERE plan_id = ?", Long::class.java, detail.summary.id)!!
            assertEquals("150000", auditOf(paymentId)["amount"])
        }
    }

    @Test
    fun `two desk payments at the same time cannot both pass the cap`() {
        val principal = doctor1()
        val clinicId = clinicId()
        val planId = newPlan()
        try {
            val failures = race { financeController.recordPayment(principal, clinicId, payment(planId, 100_000, allowOverpayment = false)) }
            assertEquals(1, failures.count { it == null }, failures.toString())
            assertEquals(ErrorCode.PAYMENT_EXCEEDS_OUTSTANDING, (failures.single { it != null } as CodedStatusException).code)
            assertEquals(100_000L, jdbc.queryForObject("SELECT sum(amount_minor) FROM treatment_plan_payments WHERE plan_id = ?", Long::class.java, planId))
        } finally {
            cleanUp(planId)
        }
    }

    @Test
    fun `two requests cannot both pay one instalment`() {
        val principal = doctor1()
        val clinicId = clinicId()
        val planId = newPlan()
        try {
            val installmentPlanId = jdbc.queryForObject(
                """INSERT INTO installment_plans (treatment_plan_id, total_amount_minor, num_installments, start_date)
                   VALUES (?, 100000, 2, current_date) RETURNING id""",
                Long::class.java, planId,
            )
            val itemId = jdbc.queryForObject(
                "INSERT INTO installment_items (installment_plan_id, sequence_number, due_date, amount_minor) VALUES (?, 1, current_date, 50000) RETURNING id",
                Long::class.java, installmentPlanId,
            )!!
            val failures = race { deskPayments.recordInstallment(principal, clinicId, itemId, TreatmentPlanPayment.PaymentMethod.CASH, null) }
            assertEquals(1, failures.count { it == null }, failures.toString())
            assertEquals("Already paid", (failures.single { it != null } as ResponseStatusException).reason)
            assertEquals(1L, paymentCount(planId))
            assertEquals(50_000L, jdbc.queryForObject("SELECT sum(amount_minor) FROM treatment_plan_payments WHERE plan_id = ?", Long::class.java, planId))
        } finally {
            cleanUp(planId)
        }
    }

    @Test
    fun `two payments on one financial record add up`() {
        val principal = doctor1()
        val clinicId = clinicId()
        // Two plans and a record without a plan: only the record's own lock keeps the two payments apart.
        val planIds = listOf(newPlan(), newPlan())
        val recordId = jdbc.queryForObject(
            """INSERT INTO financial_records (clinic_id, patient_id, record_type, status, subtotal_minor, total_minor, remaining_minor)
               VALUES (?, ?, 'INVOICE', 'ISSUED', 100, 100, 100) RETURNING id""",
            Long::class.java, clinicId, patientId(),
        )!!
        try {
            val turn = AtomicInteger()
            val failures = race {
                financeController.recordPayment(principal, clinicId, payment(planIds[turn.getAndIncrement()], 40, recordId = recordId))
            }
            assertEquals(listOf(null, null), failures)
            assertEquals(80L, jdbc.queryForObject("SELECT paid_minor FROM financial_records WHERE id = ?", Long::class.java, recordId))
        } finally {
            planIds.forEach { cleanUp(it) }
            jdbc.update("DELETE FROM financial_records WHERE id = ?", recordId)
        }
    }

    @Test
    fun `the audit list names the actor`() {
        val principal = doctor1()
        rolledBack {
            val planId = newPlan()
            val dto = financeController.recordPayment(principal, clinicId(), payment(planId, 20_000))
            @Suppress("UNCHECKED_CAST")
            val rows = financeController.listAudit(principal, clinicId(), null, 0, 50)["content"] as List<FinanceAuditLogDto>
            val row = rows.single { it.entityType == "TREATMENT_PLAN_PAYMENT" && it.entityId == dto.id }
            assertEquals(principal.profile.user.id, row.actorUserId)
            assertEquals("Ulugbek Karimov", row.actorName)
        }
    }

    @Test
    fun `payment rows name who recorded them`() {
        val principal = doctor1()
        rolledBack {
            val planId = newPlan()
            val desk = financeController.recordPayment(principal, clinicId(), payment(planId, 20_000))
            em.flush()
            val onlineId = jdbc.queryForObject(
                """INSERT INTO payments (external_ref, gateway, kind, status, amount_minor, currency, created_at, updated_at)
                   VALUES (?, 'CLICK', 'TREATMENT_PLAN', 'PAID', 5000, 'UZS', now(), now()) RETURNING id""",
                Long::class.java, "desk-test-${UUID.randomUUID()}",
            )
            val mirrorId = jdbc.queryForObject(
                """INSERT INTO treatment_plan_payments (plan_id, amount_minor, currency, method, recorded_by_user_id, online_payment_id)
                   VALUES (?, 5000, 'UZS', 'CLICK', ?, ?) RETURNING id""",
                Long::class.java, planId, principal.profile.user.id, onlineId,
            )
            val rows = financeController.listPayments(principal, clinicId(), 0, 500, null, null)
            assertEquals(principal.profile.user.id, rows.single { it.id == desk.id }.recordedByUserId)
            val mirror = rows.single { it.id == mirrorId }
            assertNull(mirror.recordedByUserId)
            assertNull(mirror.recordedByName)
        }
    }

    @Test
    fun `an audit row without an entity id and without details can be written`() {
        val userId = userId("seed.doctor1@shifa.dev")
        rolledBack {
            auditService.record(clinicId(), userId, "DESK_TEST", "TEST", null, emptyMap())
            val row = jdbc.queryForMap("SELECT entity_id, details FROM clinic_finance_audit_log WHERE action_type = 'DESK_TEST'")
            assertNull(row["entity_id"])
            assertNull(row["details"])
        }
        assertTrue(jdbc.queryForObject("SELECT count(*) FROM clinic_finance_audit_log WHERE action_type = 'DESK_TEST'", Long::class.java) == 0L)
    }
}
