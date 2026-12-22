package com.shifa.clinics

import com.shifa.ApplicationContextTest
import com.shifa.appointments.application.Appointments
import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.Role
import com.shifa.auth.domain.User
import com.shifa.clinics.application.AppointmentPaymentRules
import com.shifa.clinics.application.ClinicVisits
import com.shifa.clinics.domain.AppointmentPaymentNotCollected
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.ClinicMembership
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.patients.domain.PatientProfile
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.PageRequest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * BE-W9 against PostgreSQL: the approvals JPQL (membership subqueries, `a.createdAt`, the `NOT EXISTS` on another
 * feature's entity) runs, and it picks exactly the visits the pure clinic rule picks, on the cases of the ruling
 * (RULINGS-round2, refinement of the shared clinic rule). Every test runs in a rolled-back transaction.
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
class ApprovalsQueueIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var em: EntityManager
    @Autowired lateinit var appointments: Appointments
    @Autowired lateinit var clinicVisits: ClinicVisits

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()
    }

    private val marker = "w9-" + UUID.randomUUID().toString().take(8)
    private var slot = 0L

    private fun <T> rolledBack(block: () -> T): T =
        TransactionTemplate(tx).execute { status -> block().also { status.setRollbackOnly() } }!!

    private fun at(day: String) = OffsetDateTime.parse("${day}T12:00:00Z")

    private fun clinic(name: String) = Clinic(name = "$marker $name").also { em.persist(it) }

    private fun doctor(name: String, practice: Clinic?): DoctorProfile {
        val user = User(email = "$marker-$name@t.dev", passwordHash = "x", role = Role.DOCTOR).also { em.persist(it) }
        return DoctorProfile(user = user, firstName = name, lastName = "Test", practiceClinic = practice).also { em.persist(it) }
    }

    private fun member(doctor: DoctorProfile, clinic: Clinic, since: OffsetDateTime, active: Boolean = true) = em.persist(
        ClinicMembership(
            clinic = clinic, user = doctor.user, membershipRole = ClinicMembership.MembershipRole.DOCTOR,
            doctorProfile = doctor, active = active, createdAt = since,
        ),
    )

    private fun patient(): PatientProfile = em.find(
        PatientProfile::class.java,
        jdbc.queryForObject("SELECT id FROM patient_profiles WHERE full_name = 'Jasur Aliyev' ORDER BY id LIMIT 1", Long::class.java),
    )

    /** A priced pay-in-clinic visit; [createdOn] = null keeps the database default (this transaction's start). */
    private fun visit(
        doctor: DoctorProfile,
        createdOn: String?,
        start: Instant = Instant.parse("2031-01-01T00:00:00Z").plusSeconds(3600 * slot++),
        status: Appointment.Status = Appointment.Status.CONFIRMED,
        paymentStatus: Appointment.PaymentStatus = Appointment.PaymentStatus.PAY_IN_CLINIC,
        amount: Long? = 50_000,
        currency: String? = "UZS",
    ): Long {
        val a = Appointment(
            doctor = doctor, patient = patient(), startAt = start, endAt = start.plusSeconds(1800), location = "Clinic",
            status = status, paymentStatus = paymentStatus, paymentAmountMinor = amount, paymentCurrency = currency,
        )
        em.persist(a)
        em.flush()
        createdOn?.let { jdbc.update("UPDATE appointments SET created_at = ? WHERE id = ?", at(it), a.id) }
        return a.id
    }

    private fun ordered(clinic: Clinic): List<Long> =
        appointments.findAwaitingClinicPayment(clinic.id, AppointmentPaymentRules.OPEN_VISIT_STATUSES, PageRequest.of(0, 2001)).map { it.id }

    private fun queueOf(clinic: Clinic): Set<Long> = ordered(clinic).toSet()

    @Test
    fun `the queue and the pure clinic rule pick the same visits`() {
        rolledBack {
            val a = clinic("A")
            val b = clinic("B")
            // Moved from A to B: the A-stay visit belongs to no clinic, the later one to B.
            val moved = doctor("moved", b).also { member(it, a, at("2026-01-01"), active = false); member(it, b, at("2026-03-01")) }
            val movedDuringA = visit(moved, "2026-02-01")
            val movedAfter = visit(moved, "2026-04-01")
            // First clinic ever, visit booked before joining.
            val first = doctor("first", b).also { member(it, b, at("2026-03-01")) }
            val firstBefore = visit(first, "2026-02-01")
            // No membership row at all.
            val noRow = visit(doctor("norow", b), "2026-02-01")
            // Membership and visit in one transaction: the visit's date is the transaction start, the membership's is later.
            val same = doctor("same", b).also { member(it, b, OffsetDateTime.now()) }
            val sameTx = visit(same, null)
            // Back at A after a stay at B: A's row keeps its first date, so a visit booked while away passes for A.
            val back = doctor("back", a).also { member(it, a, at("2026-01-01")); member(it, b, at("2026-03-01"), active = false) }
            val backAway = visit(back, "2026-04-01")
            // Practises at A but was a member only of B when the visit was booked.
            val elsewhere = doctor("elsewhere", a).also { member(it, b, at("2026-01-01")) }
            val elsewhereVisit = visit(elsewhere, "2026-02-01")
            em.flush()
            em.clear()

            val all = listOf(movedDuringA, movedAfter, firstBefore, noRow, sameTx, backAway, elsewhereVisit)
            assertEquals(setOf(movedAfter, firstBefore, noRow, sameTx), queueOf(b))
            assertEquals(setOf(backAway), queueOf(a))
            for (clinic in listOf(a, b)) {
                val loaded = appointments.findAllById(all)
                assertEquals(clinicVisits.clinicIdsOf(loaded).filterValues { it == clinic.id }.keys, queueOf(clinic), clinic.name)
            }
        }
    }

    @Test
    fun `the queue leaves out free, unpriced, closed, paid and marked visits`() {
        rolledBack {
            val c = clinic("C")
            val d = doctor("rules", c)
            val listed = visit(d, "2026-02-01", status = Appointment.Status.COMPLETED)
            visit(d, "2026-02-01", amount = 0)
            visit(d, "2026-02-01", amount = null)
            visit(d, "2026-02-01", currency = null)
            visit(d, "2026-02-01", currency = " ")
            visit(d, "2026-02-01", status = Appointment.Status.CANCELLED)
            visit(d, "2026-02-01", paymentStatus = Appointment.PaymentStatus.PAID)
            val marked = visit(d, "2026-02-01")
            em.persist(
                AppointmentPaymentNotCollected(
                    appointment = em.find(Appointment::class.java, marked), clinic = c, reason = "Left without paying",
                ),
            )
            em.flush()
            em.clear()
            assertEquals(setOf(listed), queueOf(c))
        }
    }

    @Test
    fun `the queue is ordered by start, then by id`() {
        rolledBack {
            val c = clinic("D")
            val d1 = doctor("order1", c)
            val d2 = doctor("order2", c)
            val noon = Instant.parse("2031-06-01T12:00:00Z")
            val late = visit(d1, "2026-02-01", start = noon.plusSeconds(3600))
            val tieFirst = visit(d1, "2026-02-01", start = noon)
            val tieSecond = visit(d2, "2026-02-01", start = noon)
            val early = visit(d2, "2026-02-01", start = noon.minusSeconds(3600))
            em.flush()
            em.clear()
            assertEquals(listOf(early, tieFirst, tieSecond, late), ordered(c))
        }
    }
}
