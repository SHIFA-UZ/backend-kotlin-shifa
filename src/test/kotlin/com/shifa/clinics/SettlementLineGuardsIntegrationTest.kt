package com.shifa.clinics

import com.shifa.ApplicationContextTest
import com.shifa.clinics.api.ClinicFinanceController
import com.shifa.clinics.api.TreatmentPlanController
import com.shifa.clinics.api.ClinicFinanceController.AppointmentLedgerRowDto
import com.shifa.clinics.api.dto.BookSlotReq
import com.shifa.clinics.api.dto.LineReq
import com.shifa.clinics.api.dto.LinkAppointmentReq
import com.shifa.clinics.application.TreatmentPlanStatusService
import com.shifa.clinics.application.VisitChargeService
import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.shared.security.DoctorPrincipal
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant

/**
 * BE-W5 against PostgreSQL with the dev seed: no legacy routine deletes, moves, re-bills or duplicates a settlement
 * line, and the old appointment ledger counts this clinic's lines only. The settlement line and payment are written by
 * SQL as the confirm writes them. Same context as [ApplicationContextTest]; every test runs in a rolled-back transaction.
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
class SettlementLineGuardsIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var em: EntityManager
    @Autowired lateinit var principals: com.shifa.shared.security.PrincipalResolverService
    @Autowired lateinit var plansController: TreatmentPlanController
    @Autowired lateinit var financeController: ClinicFinanceController
    @Autowired lateinit var visitCharges: VisitChargeService
    @Autowired lateinit var planStatus: TreatmentPlanStatusService

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()

        const val CHARGE = 50_000L
        const val SETTLED = 100_000L
    }

    private fun userId(email: String) = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long::class.java, email)!!
    private fun doctor1() = principals.getPrincipalForToken(userId("seed.doctor1@shifa.dev"), "DOCTOR") as DoctorPrincipal
    private fun clinicId(): Long = jdbc.queryForObject("SELECT id FROM clinics WHERE name = 'Shifa Dev Clinic' ORDER BY id LIMIT 1", Long::class.java)!!
    private fun patientId(): Long =
        jdbc.queryForObject("SELECT id FROM patient_profiles WHERE full_name = 'Jasur Aliyev' ORDER BY id LIMIT 1", Long::class.java)!!
    private fun doctorId(): Long = doctor1().profile.id

    private fun <T> rolledBack(block: () -> T): T =
        TransactionTemplate(tx).execute { status -> block().also { status.setRollbackOnly() } }!!

    /** Distinct half-hour slots far ahead: a random base per run, then one slot after another. */
    private val nextSlot = java.util.concurrent.atomic.AtomicLong((0L..100_000L).random())
    private fun freeStart(): Instant = Instant.parse("2031-01-01T00:00:00Z").plusSeconds(60L * 30 * nextSlot.getAndIncrement())

    /** A visit of seed doctor 1 far ahead. */
    private fun newVisit(paymentStatus: String = "PAID"): Long {
        val start = freeStart()
        return jdbc.queryForObject(
            """INSERT INTO appointments (doctor_id, patient_id, start_at, end_at, location, status, payment_status,
                   payment_amount_minor, payment_currency)
               VALUES (?, ?, ?, ?, 'Clinic', 'CONFIRMED', ?, $SETTLED, 'UZS') RETURNING id""",
            Long::class.java, doctorId(), patientId(), java.sql.Timestamp.from(start), java.sql.Timestamp.from(start.plusSeconds(1800)), paymentStatus,
        )!!
    }

    private fun newPlan(clinicId: Long = clinicId(), kind: String = "VISIT", title: String = "Visit charges"): Long = jdbc.queryForObject(
        "INSERT INTO treatment_plans (clinic_id, patient_id, status, title, plan_kind) VALUES (?, ?, 'ACTIVE', ?, ?) RETURNING id",
        Long::class.java, clinicId, patientId(), title, kind,
    )!!

    private fun chargeLine(planId: Long, visitId: Long?, status: String = "PLANNED"): Long = jdbc.queryForObject(
        """INSERT INTO treatment_plan_lines (plan_id, title, unit_price_minor, currency, linked_appointment_id, status)
           VALUES (?, 'X-ray', $CHARGE, 'UZS', ?, ?) RETURNING id""",
        Long::class.java, planId, visitId, status,
    )!!

    /** The two rows a confirm writes: the settlement line and its payment, both linked to the visit. */
    private fun settle(planId: Long, visitId: Long): Long {
        jdbc.update(
            """INSERT INTO treatment_plan_payments (plan_id, amount_minor, currency, method, kind, linked_appointment_id)
               VALUES (?, $SETTLED, 'UZS', 'CASH', 'APPOINTMENT_SETTLEMENT', ?)""",
            planId, visitId,
        )
        return jdbc.queryForObject(
            """INSERT INTO treatment_plan_lines (plan_id, title, unit_price_minor, currency, linked_appointment_id, status, origin)
               VALUES (?, 'Consultation', $SETTLED, 'UZS', ?, 'COMPLETED', 'APPOINTMENT_SETTLEMENT') RETURNING id""",
            Long::class.java, planId, visitId,
        )!!
    }

    private fun linkedVisit(lineId: Long): Long? {
        em.flush()
        return jdbc.queryForObject("SELECT linked_appointment_id FROM treatment_plan_lines WHERE id = ?", Long::class.java, lineId)
    }

    private fun lineIds(planId: Long, settlement: Boolean): List<Long> {
        em.flush()
        return jdbc.queryForList(
            "SELECT id FROM treatment_plan_lines WHERE plan_id = ? AND (origin IS NOT NULL) = ? ORDER BY id",
            Long::class.java, planId, settlement,
        ).filterNotNull()
    }

    /** A plan with one unfinished charge (visit C) and one settlement (visit S). */
    private data class Fixture(val planId: Long, val settlementLineId: Long, val settledVisitId: Long)

    private fun fixture(): Fixture {
        val planId = newPlan()
        chargeLine(planId, newVisit("NOT_REQUIRED"))
        val settledVisit = newVisit()
        return Fixture(planId, settle(planId, settledVisit), settledVisit)
    }

    @Test
    fun `reading the plan and sending its lines back changes nothing`() = rolledBack {
        val f = fixture()
        val before = plansController.getPlan(doctor1(), f.planId)
        val detail = plansController.getPlanDetail(doctor1(), f.planId)

        plansController.replaceLines(
            doctor1(),
            f.planId,
            detail.lines.map {
                LineReq(
                    catalogItemId = null, title = it.title, quantity = it.quantity, unitPriceMinor = it.unitPriceMinor,
                    discountMinor = it.discountMinor, currency = it.currency, status = TreatmentPlanLine.LineStatus.valueOf(it.status),
                )
            },
        )

        assertEquals(listOf(f.settlementLineId), lineIds(f.planId, settlement = true))
        assertEquals(1, lineIds(f.planId, settlement = false).size)
        val after = plansController.getPlan(doctor1(), f.planId)
        assertEquals(before.totalMinor, after.totalMinor)
        assertEquals(before.paidMinor, after.paidMinor)
    }

    @Test
    fun `the detail's lines leave the settlement out and the totals keep it`() = rolledBack {
        val f = fixture()

        val detail = plansController.getPlanDetail(doctor1(), f.planId)

        assertEquals(listOf("X-ray"), detail.lines.map { it.title })
        assertEquals(CHARGE + SETTLED, detail.summary.totalMinor)
        assertEquals(SETTLED, detail.summary.paidMinor)
    }

    @Test
    fun `replace-lines with an empty list keeps the settlement`() = rolledBack {
        val f = fixture()

        plansController.replaceLines(doctor1(), f.planId, emptyList())

        assertEquals(listOf(f.settlementLineId), lineIds(f.planId, settlement = true))
        assertEquals(emptyList<Long>(), lineIds(f.planId, settlement = false))
    }

    @Test
    fun `a settlement line cannot be unlinked or moved to another visit`() = rolledBack {
        val f = fixture()

        plansController.linkAppointments(doctor1(), f.planId, listOf(LinkAppointmentReq(f.settlementLineId, null)))
        assertEquals(f.settledVisitId, linkedVisit(f.settlementLineId))

        plansController.linkAppointments(doctor1(), f.planId, listOf(LinkAppointmentReq(f.settlementLineId, newVisit("NOT_REQUIRED"))))
        assertEquals(f.settledVisitId, linkedVisit(f.settlementLineId))
    }

    @Test
    fun `booking a slot on a settlement line does not move it`() = rolledBack {
        val f = fixture()
        val start = freeStart()

        plansController.bookSlots(doctor1(), f.planId, listOf(BookSlotReq(doctorId = doctorId(), startAt = start.toString(), lineId = f.settlementLineId)))

        em.flush()
        val booked = jdbc.queryForObject(
            "SELECT count(*) FROM appointments WHERE patient_id = ? AND start_at = ?",
            Long::class.java, patientId(), java.sql.Timestamp.from(start),
        )
        assertEquals(1L, booked)
        assertEquals(f.settledVisitId, linkedVisit(f.settlementLineId))
    }

    @Test
    fun `dental charges are still added for a visit that was settled first`() = rolledBack {
        val f = fixture()
        jdbc.update(
            """UPDATE appointments SET dental_documentation = '{"teeth":{"11":[{"title":"Filling","amountMinor":30000,"currency":"UZS"}]}}'
               WHERE id = ?""",
            f.settledVisitId,
        )

        visitCharges.addDentalChargesFromDocumentation(doctor1(), clinicId(), f.settledVisitId)

        em.flush()
        val dentalLines = jdbc.queryForObject(
            "SELECT count(*) FROM treatment_plan_lines WHERE linked_appointment_id = ? AND origin IS NULL AND title = 'Filling'",
            Long::class.java, f.settledVisitId,
        )
        assertEquals(1L, dentalLines)
    }

    @Test
    fun `the summary counts ordinary lines only`() = rolledBack {
        val f = fixture()

        val summary = plansController.getPlan(doctor1(), f.planId)

        assertEquals(1, summary.linesTotalCount)
        assertEquals(0, summary.linesCompletedCount)
        assertEquals(CHARGE + SETTLED, summary.totalMinor)
    }

    @Test
    fun `the appointment ledger of another clinic does not show this clinic's settlement`() = rolledBack {
        // The doctor's earlier clinic confirmed the visit; the doctor's present clinic added a charge to it.
        val earlierClinic = jdbc.queryForObject("INSERT INTO clinics (name) VALUES ('W5 earlier clinic') RETURNING id", Long::class.java)!!
        val visitId = newVisit()
        settle(newPlan(earlierClinic), visitId)
        chargeLine(newPlan(), visitId, status = "COMPLETED")

        @Suppress("UNCHECKED_CAST")
        val rows = financeController.appointmentLedger(doctor1(), clinicId(), null, null, 0, 20, null)["content"] as List<AppointmentLedgerRowDto>

        val row = rows.single { it.appointmentId == visitId }
        assertEquals(CHARGE, row.visitTotalMinor)
        assertEquals(0L, row.visitCollectedMinor)
    }

    /** Committed rows: the status service runs in a transaction of its own and cannot see a rolled-back fixture. */
    @Test
    fun `completing a settled visit leaves the visit plan active`() {
        val title = "W5 status test ${java.util.UUID.randomUUID()}"
        val notices = "FROM notifications WHERE patient_id = ? AND title = 'Treatment plan completed' AND message LIKE ?"
        val plans = mutableListOf<Long>()
        val visits = mutableListOf<Long>()
        try {
            val visitPlan = newPlan(title = title).also { plans += it }
            val otherPlan = newPlan(kind = "COMPREHENSIVE", title = title).also { plans += it }
            val settledVisit = newVisit().also { visits += it }
            val otherVisit = newVisit("NOT_REQUIRED").also { visits += it }
            settle(visitPlan, settledVisit)
            chargeLine(otherPlan, otherVisit, status = "COMPLETED")

            planStatus.maybeAutoCompletePlansForAppointment(settledVisit)
            planStatus.maybeAutoCompletePlansForAppointment(otherVisit)

            val status = { planId: Long -> jdbc.queryForObject("SELECT status FROM treatment_plans WHERE id = ?", String::class.java, planId) }
            assertEquals("ACTIVE", status(visitPlan))
            assertEquals("COMPLETED", status(otherPlan)) // control: the same lines complete a plan of another kind
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) $notices", Long::class.java, patientId(), "%$title%"))
        } finally {
            jdbc.update("DELETE $notices", patientId(), "%$title%")
            plans.forEach { jdbc.update("DELETE FROM treatment_plans WHERE id = ?", it) } // lines and payments cascade
            visits.forEach { jdbc.update("DELETE FROM appointments WHERE id = ?", it) }
        }
    }
}
