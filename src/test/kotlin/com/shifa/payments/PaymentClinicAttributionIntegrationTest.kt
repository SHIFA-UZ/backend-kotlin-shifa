package com.shifa.payments

import com.shifa.ApplicationContextTest
import com.shifa.appointments.application.Appointments
import com.shifa.auth.domain.Role
import com.shifa.auth.domain.User
import com.shifa.clinics.application.ClinicVisits
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.ClinicMembership
import com.shifa.clinics.domain.ClinicMembership.MembershipRole
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.payments.application.AppointmentOnlinePayments
import com.shifa.payments.domain.Payment
import com.shifa.payments.domain.PaymentGatewayCode
import com.shifa.payments.domain.PaymentKind
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * BE-R1 against PostgreSQL: the V145 backfill case by case (rule 4a), run again on rows written before it, and the live
 * rule for new payments next to it. Every test runs in one rolled-back transaction; every date is set by the test.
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
class PaymentClinicAttributionIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var em: EntityManager
    @Autowired lateinit var appointments: Appointments
    @Autowired lateinit var clinicVisits: ClinicVisits
    @Autowired lateinit var onlinePayments: AppointmentOnlinePayments

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()

        const val A_JOINED = "2020-01-01T00:00:00Z"
        const val B_JOINED = "2021-01-01T00:00:00Z"
        val V145: String = ClassPathResource("db/migration/V145__payments_clinic_attribution.sql")
            .inputStream.use { String(it.readAllBytes()) }
    }

    private val marker = "r1-" + UUID.randomUUID().toString().take(8)

    private fun rolledBack(block: () -> Unit) {
        TransactionTemplate(tx).executeWithoutResult { status ->
            status.setRollbackOnly()
            block()
        }
    }

    private fun clinic(name: String) = Clinic(name = "$marker $name").also { em.persist(it) }

    private fun doctor(name: String, practice: Clinic?): DoctorProfile {
        val user = User(email = "$marker-$name@t.dev", passwordHash = "x", role = Role.DOCTOR).also { em.persist(it) }
        return DoctorProfile(user = user, firstName = name, lastName = "Test", practiceClinic = practice).also { em.persist(it) }
    }

    private fun member(doctor: DoctorProfile, clinic: Clinic, since: String, active: Boolean = true) = em.persist(
        ClinicMembership(
            clinic = clinic, user = doctor.user, membershipRole = MembershipRole.DOCTOR, doctorProfile = doctor,
            active = active, createdAt = OffsetDateTime.parse(since),
        ),
    )

    /** Moved A → B: practice clinic B, A's row (left, inactive unless [aActive]) from 2020, B's from 2021. */
    private fun moved(name: String, a: Clinic, b: Clinic, aActive: Boolean = false) = doctor(name, b).also {
        member(it, a, A_JOINED, active = aActive)
        member(it, b, B_JOINED)
    }

    /** Returned A → B → A: practice clinic A, A's row keeps its 2020 date, B's row (left) from 2021. */
    private fun returned(name: String, a: Clinic, b: Clinic) = doctor(name, a).also {
        member(it, a, A_JOINED)
        member(it, b, B_JOINED, active = false)
    }

    /** A visit of [doctor] whose `created_at` is [createdAt]. */
    private fun visit(doctor: DoctorProfile, createdAt: String): Long {
        em.flush()
        val start = Instant.parse(createdAt).plusSeconds(86_400)
        val id = jdbc.queryForObject(
            """INSERT INTO appointments (doctor_id, patient_id, start_at, end_at, location, status, payment_status,
                   payment_amount_minor, payment_currency)
               VALUES (?, (SELECT id FROM patient_profiles ORDER BY id LIMIT 1), ?, ?, 'Online', 'CONFIRMED', 'PAID', 50000, 'UZS')
               RETURNING id""",
            Long::class.java, doctor.id, Timestamp.from(start), Timestamp.from(start.plusSeconds(1800)),
        )!!
        jdbc.update("UPDATE appointments SET created_at = ?::timestamptz WHERE id = ?", createdAt, id)
        return id
    }

    /** A payment written as before V145 (no clinic); `payment_number` is left to its default. */
    private fun payment(
        appointmentId: Long?,
        payee: DoctorProfile? = null,
        createdAt: String = "2024-01-01T00:00:00Z",
        kind: String = "CONSULTATION",
        status: String = "PAID",
        clinicId: Long? = null,
    ): Long = jdbc.queryForObject(
        """INSERT INTO payments (external_ref, gateway, kind, status, amount_minor, currency, appointment_id, payee_doctor_id,
               paid_at, clinic_id, created_at, updated_at)
           VALUES (?, 'CLICK', ?, ?, 50000, 'UZS', ?, ?, ?::timestamptz, ?, ?::timestamptz, ?::timestamptz) RETURNING id""",
        Long::class.java, "$marker-${UUID.randomUUID()}", kind, status, appointmentId, payee?.id, createdAt, clinicId, createdAt, createdAt,
    )!!

    /**
     * A paid consultation payment of a visit of [doctor] created at [visitCreated], with the payee set as checkout sets it and
     * paid in 2024 (after every membership): only the visit's date can decide, so the second statement must not touch it.
     */
    private fun paidVisit(doctor: DoctorProfile, visitCreated: String): Long = payment(visit(doctor, visitCreated), doctor)

    private fun backfill() {
        em.flush()
        jdbc.execute(V145)
    }

    private fun clinicOf(paymentId: Long): Long? =
        jdbc.queryForObject("SELECT clinic_id FROM payments WHERE id = ?", Long::class.java, paymentId)

    // ---------- rule 4a, one test per row ----------

    @Test
    fun `1 a doctor's only clinic gets every old payment`() = rolledBack {
        val a = clinic("A")
        val since = doctor("since", a).also { member(it, a, A_JOINED) }
        val older = doctor("older", a).also { member(it, a, A_JOINED) }
        val inactive = doctor("inactive", a).also { member(it, a, A_JOINED, active = false) }
        val payments = listOf(
            paidVisit(since, "2022-01-01T00:00:00Z"),
            paidVisit(older, "2019-01-01T00:00:00Z"), // visit older than the membership
            paidVisit(inactive, "2022-01-01T00:00:00Z"),
        )
        backfill()
        payments.forEach { assertEquals(a.id, clinicOf(it)) }
    }

    @Test
    fun `2 a doctor without a membership row gets the practice clinic`() = rolledBack {
        val a = clinic("A")
        val p = paidVisit(doctor("norow", a), "2022-01-01T00:00:00Z")
        backfill()
        assertEquals(a.id, clinicOf(p))
    }

    @Test
    fun `3 moved doctor, visit during the first clinic's stay`() = rolledBack {
        val p = paidVisit(moved("m", clinic("A"), clinic("B")), "2020-06-01T00:00:00Z")
        backfill()
        assertNull(clinicOf(p))
    }

    @Test
    fun `4 moved doctor, visit after joining the present clinic`() = rolledBack {
        val a = clinic("A")
        val b = clinic("B")
        val left = paidVisit(moved("left", a, b), "2022-01-01T00:00:00Z")
        val stillActive = paidVisit(moved("both", a, b, aActive = true), "2022-01-01T00:00:00Z")
        backfill()
        assertEquals(b.id, clinicOf(left))
        assertEquals(b.id, clinicOf(stillActive))
    }

    @Test
    fun `5 returning doctor, visit during the first stay`() = rolledBack {
        val a = clinic("A")
        val p = paidVisit(returned("r", a, clinic("B")), "2020-06-01T00:00:00Z")
        backfill()
        assertEquals(a.id, clinicOf(p))
    }

    @Test
    fun `6 returning doctor, visit while away`() = rolledBack {
        val p = paidVisit(returned("r", clinic("A"), clinic("B")), "2021-06-01T00:00:00Z")
        backfill()
        assertNull(clinicOf(p))
    }

    @Test
    fun `7 returning doctor, visit after the return`() = rolledBack {
        val p = paidVisit(returned("r", clinic("A"), clinic("B")), "2023-01-01T00:00:00Z")
        backfill()
        assertNull(clinicOf(p))
    }

    @Test
    fun `8 a doctor without a practice clinic`() = rolledBack {
        val a = clinic("A")
        val p = paidVisit(doctor("none", null).also { member(it, a, A_JOINED) }, "2022-01-01T00:00:00Z")
        backfill()
        assertNull(clinicOf(p))
    }

    // ---------- the second statement, and what the backfill leaves alone ----------

    @Test
    fun `the payee doctor and the payment's creation time are used when the appointment is gone`() = rolledBack {
        val a = clinic("A")
        val b = clinic("B")
        val only = doctor("only", a).also { member(it, a, A_JOINED) }
        val m = moved("m", a, b)
        val r = returned("r", a, b)
        val row1 = payment(null, only, createdAt = "2019-01-01T00:00:00Z")
        val row3 = payment(null, m, createdAt = "2020-06-01T00:00:00Z")
        val row4 = payment(null, m, createdAt = "2022-01-01T00:00:00Z")
        val row6 = payment(null, r, createdAt = "2021-06-01T00:00:00Z")
        backfill()
        assertEquals(a.id, clinicOf(row1))
        assertNull(clinicOf(row3))
        assertEquals(b.id, clinicOf(row4))
        assertNull(clinicOf(row6))
    }

    @Test
    fun `backfill takes every status of a consultation row`() = rolledBack {
        val a = clinic("A")
        val d = doctor("d", a).also { member(it, a, A_JOINED) }
        val rows = listOf("PENDING", "FAILED", "CANCELLED").map { payment(visit(d, "2022-01-01T00:00:00Z"), status = it) }
        backfill()
        rows.forEach { assertEquals(a.id, clinicOf(it)) }
    }

    @Test
    fun `backfill never touches treatment plan or subscription payments`() = rolledBack {
        val a = clinic("A")
        val d = doctor("d", a).also { member(it, a, A_JOINED) }
        val plan = payment(visit(d, "2022-01-01T00:00:00Z"), payee = d, kind = "TREATMENT_PLAN")
        val subscription = payment(null, payee = d, kind = "SUBSCRIPTION")
        backfill()
        assertNull(clinicOf(plan))
        assertNull(clinicOf(subscription))
    }

    @Test
    fun `backfill does not overwrite an existing clinic`() = rolledBack {
        val a = clinic("A")
        val b = clinic("B")
        val d = doctor("d", a).also { member(it, a, A_JOINED) }
        val p = payment(visit(d, "2022-01-01T00:00:00Z"), clinicId = b.id)
        backfill()
        backfill() // and a second run changes nothing
        assertEquals(b.id, clinicOf(p))
    }

    // ---------- the live rule beside the backfill ----------

    @Test
    fun `the backfill and the live rule agree on rows 1 to 5 and 8, and differ on 6 and 7 as stated`() = rolledBack {
        val a = clinic("A")
        val b = clinic("B")
        val only = doctor("only", a).also { member(it, a, A_JOINED) }
        val m = moved("m", a, b)
        val r = returned("r", a, b)
        val norow = doctor("norow", a)
        val none = doctor("none", null)
        val visits = listOf(
            visit(only, "2019-01-01T00:00:00Z") to only, // 1
            visit(norow, "2022-01-01T00:00:00Z") to norow, // 2
            visit(m, "2020-06-01T00:00:00Z") to m, // 3
            visit(m, "2022-01-01T00:00:00Z") to m, // 4
            visit(r, "2020-06-01T00:00:00Z") to r, // 5
            visit(none, "2022-01-01T00:00:00Z") to none, // 8
        ).toMap()
        val differ = listOf(visit(r, "2021-06-01T00:00:00Z"), visit(r, "2023-01-01T00:00:00Z")).associateWith { r } // 6, 7
        val paymentOf = (visits + differ).mapValues { (v, d) -> payment(v, d) }
        backfill()
        em.clear()
        for (v in visits.keys) {
            assertEquals(clinicOf(paymentOf.getValue(v)), clinicVisits.clinicIdOf(appointments.findById(v).orElseThrow()), "visit $v")
        }
        for (v in differ.keys) {
            assertEquals(a.id, clinicVisits.clinicIdOf(appointments.findById(v).orElseThrow()))
            assertNull(clinicOf(paymentOf.getValue(v)))
        }
    }

    // ---------- the entity and the door ----------

    @Test
    fun `the entity maps clinic_id`() = rolledBack {
        val a = clinic("A")
        val p = Payment(
            externalRef = "$marker-entity", gateway = PaymentGatewayCode.CLICK, kind = PaymentKind.CONSULTATION,
            amountMinor = 50_000, currency = "UZS", clinicId = a.id,
        ).also { em.persist(it) }
        em.flush()
        assertEquals(a.id, clinicOf(p.id))
    }

    @Test
    fun `paidByAppointmentIds gives the payment's clinic`() = rolledBack {
        val a = clinic("A")
        val d = doctor("d", a)
        val withClinic = visit(d, "2022-01-01T00:00:00Z").also { payment(it, clinicId = a.id) }
        val without = visit(d, "2022-01-01T00:00:00Z").also { payment(it) }
        val paid = onlinePayments.paidByAppointmentIds(listOf(withClinic, without))
        assertEquals(a.id, paid.getValue(withClinic).clinicId)
        assertNull(paid.getValue(without).clinicId)
    }
}
