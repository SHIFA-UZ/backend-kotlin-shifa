package com.shifa.appointments.application

import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.User
import com.shifa.clinics.application.ClinicFinanceAccessService
import com.shifa.clinics.application.ClinicVisits
import com.shifa.clinics.application.NotCollectedMarks
import com.shifa.clinics.application.TreatmentPlanPayments
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.patients.domain.PatientProfile
import com.shifa.payments.application.AppointmentOnlinePayments
import com.shifa.payments.application.OnlinePaid
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** BE-W10: the payment facts of the doctor-side appointment answers, with mocked doors. */
class AppointmentPaymentFactsTest {

    private val clinicA = Clinic(id = 3L, name = "A").apply { timeZone = "Asia/Tashkent" }
    private val clinicB = Clinic(id = 4L, name = "B").apply { timeZone = "Asia/Tashkent" }
    private val doctor = DoctorProfile(id = 20L, user = User(id = 6L, passwordHash = "x"), firstName = "D", lastName = "D", practiceClinic = clinicB)
    private val patient = PatientProfile(id = 77L, fullName = "Patient")
    private val principal = "principal"
    // 2026-12-22 15:00 in Tashkent.
    private val clock = Clock.fixed(Instant.parse("2026-12-22T10:00:00Z"), ZoneOffset.UTC)

    private var settlementRows = listOf<TreatmentPlanPayment>()
    private var marks = mapOf<Long, Long>()
    private var online = mapOf<Long, OnlinePaid>()
    private var ruleClinics: Map<Long, Long>? = null // null = every visit belongs to clinic B

    private val settlements = mock(TreatmentPlanPayments::class.java) { settlementRows }
    private val notCollected = mock(NotCollectedMarks::class.java) { marks }
    private val onlinePayments = mock(AppointmentOnlinePayments::class.java) { inv ->
        @Suppress("UNCHECKED_CAST")
        online.filterKeys { it in (inv.arguments[0] as Collection<Long>) }
    }
    private val clinicVisits = mock(ClinicVisits::class.java) { inv ->
        @Suppress("UNCHECKED_CAST")
        ruleClinics ?: (inv.arguments[0] as Collection<Appointment>).associate { it.id to clinicB.id }
    }
    private val financeAccess = mock(ClinicFinanceAccessService::class.java)
    private val facts = AppointmentPaymentFacts(settlements, notCollected, onlinePayments, clinicVisits, financeAccess, clock)

    init {
        `when`(financeAccess.mayConfirmPayments(principal, clinicB.id)).thenReturn(true)
    }

    private fun visit(
        id: Long = 8L,
        start: String = "2026-12-22T12:00:00Z",
        status: Appointment.PaymentStatus = Appointment.PaymentStatus.PAY_IN_CLINIC,
        amount: Long? = 100_000,
        of: DoctorProfile = doctor,
    ) = Appointment(
        id = id, doctor = of, patient = patient, startAt = Instant.parse(start), endAt = Instant.parse(start).plusSeconds(1800),
        location = "Clinic", status = Appointment.Status.CONFIRMED,
    ).apply {
        paymentStatus = status
        paymentAmountMinor = amount
        paymentCurrency = "UZS"
    }

    private fun settlementOf(appointment: Appointment, clinic: Clinic = clinicB, number: Long = 7L, at: String = "2026-12-22T09:30:00Z") =
        TreatmentPlanPayment(
            id = 100L, plan = TreatmentPlan(id = 1L, clinic = clinic, patient = patient), amountMinor = 100_000,
            method = TreatmentPlanPayment.PaymentMethod.CASH, linkedAppointment = appointment, paymentNumber = number,
            recordedAt = OffsetDateTime.parse(at), kind = TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT,
        )

    private fun factsOf(a: Appointment) = requireNotNull(facts.factsFor(listOf(a), principal)[a.id])

    @Test
    fun `a visit confirmed at the desk reads clinic, its reference and its time`() {
        val v = visit(status = Appointment.PaymentStatus.PAID)
        settlementRows = listOf(settlementOf(v))

        val f = factsOf(v)

        assertEquals("CLINIC", f.paymentChannel)
        assertEquals("PAY-7", f.paymentRef)
        assertEquals(7L, f.paymentNumber)
        assertEquals(Instant.parse("2026-12-22T09:30:00Z"), f.paidAt)
        assertFalse(f.canConfirmPayment)
    }

    @Test
    fun `a visit paid in the app reads app and the online payment's reference`() {
        val v = visit(status = Appointment.PaymentStatus.PAID)
        online = mapOf(v.id to OnlinePaid(paymentId = 5L, paymentNumber = 12L, paidAt = Instant.parse("2026-12-20T08:00:00Z"), clinicId = null))

        val f = factsOf(v)

        assertEquals("APP", f.paymentChannel)
        assertEquals("PAY-12", f.paymentRef)
        assertEquals(Instant.parse("2026-12-20T08:00:00Z"), f.paidAt)
        assertFalse(f.canConfirmPayment)
    }

    @Test
    fun `an unpaid pay-in-clinic visit has no channel and no reference`() {
        val f = factsOf(visit())

        assertNull(f.paymentChannel)
        assertNull(f.paymentRef)
        assertNull(f.paymentNumber)
        assertNull(f.paidAt)
        assertEquals(clinicB.id, f.clinicId)
    }

    @Test
    fun `a not collected visit is flagged until it is confirmed`() {
        val v = visit()
        marks = mapOf(v.id to clinicB.id)
        assertTrue(factsOf(v).paymentNotCollected)
        assertTrue(factsOf(v).canConfirmPayment, "a marked visit can still be confirmed")

        v.paymentStatus = Appointment.PaymentStatus.PAID
        settlementRows = listOf(settlementOf(v))
        assertFalse(factsOf(v).paymentNotCollected)
    }

    @Test
    fun `a receptionist may confirm from the visit day on`() {
        assertTrue(factsOf(visit()).canConfirmPayment)
        // 19:30 UTC is still today in UTC but already 2026-12-23 00:30 in Tashkent: tomorrow for the clinic.
        assertFalse(factsOf(visit(start = "2026-12-22T19:30:00Z")).canConfirmPayment)
        // 2026-12-21 23:30 UTC is 2026-12-22 04:30 in Tashkent: today for the clinic.
        assertTrue(factsOf(visit(start = "2026-12-21T23:30:00Z")).canConfirmPayment)
    }

    @Test
    fun `a doctor without a finance role may not confirm`() {
        `when`(financeAccess.mayConfirmPayments(principal, clinicB.id)).thenReturn(false)

        assertFalse(factsOf(visit()).canConfirmPayment)
    }

    @Test
    fun `a visit of a doctor without a clinic cannot be confirmed`() {
        ruleClinics = emptyMap() // ClinicVisits gives no clinic to a doctor without a practice clinic
        val solo = DoctorProfile(id = 21L, user = User(id = 9L, passwordHash = "x"), firstName = "S", lastName = "S")

        val f = factsOf(visit(of = solo))

        assertNull(f.clinicId)
        assertFalse(f.canConfirmPayment)
    }

    @Test
    fun `a visit the clinic rule rejects has no clinic and cannot be confirmed`() {
        ruleClinics = emptyMap() // a moved doctor's earlier visit
        marks = mapOf(8L to clinicA.id)

        val f = factsOf(visit())

        assertNull(f.clinicId)
        assertFalse(f.canConfirmPayment)
        assertFalse(f.paymentNotCollected)
    }

    @Test
    fun `a confirmed visit reads the clinic of its settlement`() {
        val v = visit(status = Appointment.PaymentStatus.PAID)
        settlementRows = listOf(settlementOf(v, clinic = clinicA)) // the doctor is in clinic B now

        assertEquals(clinicA.id, factsOf(v).clinicId)
    }

    @Test
    fun `a visit paid in the app reads the clinic of its payment`() {
        val v = visit(status = Appointment.PaymentStatus.PAID)
        online = mapOf(v.id to OnlinePaid(5L, 12L, Instant.parse("2026-12-20T08:00:00Z"), clinicId = 7L))
        assertEquals(7L, factsOf(v).clinicId)

        online = mapOf(v.id to OnlinePaid(5L, 12L, Instant.parse("2026-12-20T08:00:00Z"), clinicId = null))
        assertNull(factsOf(v).clinicId, "never the doctor's clinic for a payment that has none")
    }

    @Test
    fun `another clinic's not-collected mark is not shown`() {
        val v = visit()
        marks = mapOf(v.id to clinicA.id)

        assertFalse(factsOf(v).paymentNotCollected)
    }

    @Test
    fun `twenty visits cost the same number of queries as one`() {
        val visits = (1L..20L).map { visit(id = it, status = if (it % 2 == 0L) Appointment.PaymentStatus.PAID else Appointment.PaymentStatus.PAY_IN_CLINIC) }
        settlementRows = listOf(settlementOf(visits[1]))
        online = mapOf(4L to OnlinePaid(5L, 12L, null, null))

        val result = facts.factsFor(visits, principal)

        assertEquals(20, result.size)
        for (door in listOf(settlements, notCollected, onlinePayments, clinicVisits, financeAccess)) {
            assertEquals(1, mockingDetails(door).invocations.size, "one call on ${door.javaClass.simpleName}")
        }
        // Only paid visits without a settlement are asked online (visit 2 is settled).
        assertEquals((4L..20L step 2).toSet(), (mockingDetails(onlinePayments).invocations.single().arguments[0] as Collection<*>).toSet())
        assertEquals("CLINIC", result.getValue(2L).paymentChannel)
        assertEquals("PAY-12", result.getValue(4L).paymentRef)
        assertNull(result.getValue(6L).paymentChannel)
        assertNull(result.getValue(6L).clinicId, "a paid visit without a payment row is held by no clinic")
        assertTrue(result.getValue(1L).canConfirmPayment)
    }

    @Test
    fun `visits without a price cost no query`() {
        val result = facts.factsFor(listOf(visit(amount = null), visit(id = 9L, amount = 0)), principal)

        assertTrue(result.isEmpty())
        for (door in listOf(settlements, notCollected, onlinePayments, clinicVisits, financeAccess)) {
            assertTrue(mockingDetails(door).invocations.isEmpty(), "no call on ${door.javaClass.simpleName}")
        }
    }
}
