package com.shifa.clinics.application

import com.shifa.appointments.application.Appointments
import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.User
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.patients.domain.PatientProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.springframework.data.domain.Pageable
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Optional

/** BE-W9 without a database: fixed clock 2026-12-22T07:00Z = 12:00 in Tashkent. The set itself is the SQL's (integration test). */
class ApprovalsQueryServiceTest {

    private val clinic = Clinic(id = 3L, name = "Clinic", timeZone = "Asia/Tashkent")
    private val clock = Clock.fixed(Instant.parse("2026-12-22T07:00:00Z"), ZoneOffset.UTC)
    private val drA = DoctorProfile(id = 21L, user = User(id = 1L, passwordHash = "x"), firstName = "Aziz", lastName = "Karimov")
    private val drB = DoctorProfile(id = 22L, user = User(id = 2L, passwordHash = "x"), firstName = "Bobur", lastName = "Nazarov")

    private var queue: List<Appointment> = emptyList()
    private var settlements: List<TreatmentPlanPayment> = emptyList()
    private var settlementsSince: OffsetDateTime? = null

    private val appointments = mock(Appointments::class.java) { inv ->
        if (inv.method.name == "findAwaitingClinicPayment") queue.take((inv.arguments[2] as Pageable).pageSize) else RETURNS_DEFAULTS.answer(inv)
    }
    private val clinics = mock(Clinics::class.java) { inv ->
        if (inv.method.name == "findById") Optional.of(clinic) else RETURNS_DEFAULTS.answer(inv)
    }
    private val payments = mock(TreatmentPlanPayments::class.java) { inv ->
        if (inv.method.name == "findSettlementsByClinicSince") {
            settlementsSince = inv.arguments[1] as OffsetDateTime
            settlements
        } else {
            RETURNS_DEFAULTS.answer(inv)
        }
    }
    private var receiptFor: Long? = null
    private val receipts = mock(PaymentReceipts::class.java) { inv ->
        if (inv.method.name == "latestFor" && inv.arguments[0] is Collection<*>) {
            (inv.arguments[0] as Collection<*>).filter { it == receiptFor }.associate {
                it as Long to ReceiptInfo(1L, it, "r.pdf", "application/pdf", 10L, OffsetDateTime.parse("2026-12-22T06:10:00Z"))
            }
        } else {
            RETURNS_DEFAULTS.answer(inv)
        }
    }
    private val names = mock(ClinicActorNames::class.java) { inv ->
        if (inv.method.name == "displayName") "Desk User" else RETURNS_DEFAULTS.answer(inv)
    }
    private val clinicAccess = mock(ClinicAccessService::class.java)
    private var denied: RuntimeException? = null
    private val financeAccess = mock(ClinicFinanceAccessService::class.java) { inv ->
        denied?.takeIf { inv.method.name == "assertFinanceAdmin" }?.let { throw it }
        RETURNS_DEFAULTS.answer(inv)
    }
    private val principal = "principal"
    private val service = ApprovalsQueryService(appointments, clinics, payments, receipts, names, clinicAccess, financeAccess, clock)

    private fun visit(
        id: Long,
        start: String,
        doctor: DoctorProfile = drA,
        patient: PatientProfile = PatientProfile(id = 900L + id, fullName = "Patient $id"),
        service: String? = "Consultation",
        amount: Long = 100_000,
        currency: String = "UZS",
    ) = Appointment(
        id = id, doctor = doctor, patient = patient,
        startAt = Instant.parse(start), endAt = Instant.parse(start).plusSeconds(1800), location = "Clinic",
        status = Appointment.Status.CONFIRMED, paymentStatus = Appointment.PaymentStatus.PAY_IN_CLINIC,
        paymentAmountMinor = amount, paymentCurrency = currency, serviceTitle = service,
    )

    private val overdue = visit(1, "2026-12-20T05:00:00Z")
    private val today = visit(2, "2026-12-21T19:30:00Z") // 00:30 on the 22nd in Tashkent
    private val tomorrow = visit(3, "2026-12-23T05:00:00Z")
    private val later = visit(4, "2026-12-27T05:00:00Z")

    private fun list(query: ApprovalsQuery = ApprovalsQuery()) = service.approvals(principal, clinic.id, query)

    @Test
    fun `both routes check clinic access and the finance-admin role before reading`() {
        list()
        service.count(principal, clinic.id)
        verify(clinicAccess, times(2)).assertPrincipalMayAccessClinic(principal, clinic.id)
        verify(financeAccess, times(2)).assertFinanceAdmin(principal, clinic.id)
        denied = IllegalStateException("forbidden")
        assertThrows<IllegalStateException> { list() }
        assertThrows<IllegalStateException> { service.count(principal, clinic.id) }
        assertEquals(2, mockingDetails(appointments).invocations.count { it.method.name == "findAwaitingClinicPayment" })
    }

    @Test
    fun `visits are put in overdue, today, tomorrow and later by the clinic's day`() {
        queue = listOf(overdue, today, tomorrow, later)
        val rows = list().content
        assertEquals(listOf("OVERDUE", "TODAY", "TOMORROW", "LATER"), rows.map { it.bucket })
        assertEquals("2026-12-22", rows[1].clinicDay.toString())
    }

    @Test
    fun `only visits of today or earlier can be confirmed`() {
        queue = listOf(overdue, today, tomorrow, later)
        assertEquals(listOf(true, true, false, false), list().content.map { it.canConfirm })
    }

    @Test
    fun `the service adds no filter of its own for marked visits`() {
        queue = listOf(overdue, today)
        list()
        val calls = mockingDetails(appointments).invocations.filter { it.method.name == "findAwaitingClinicPayment" }
        assertEquals(1, calls.size)
        assertEquals(clinic.id, calls.single().arguments[0])
        assertEquals(AppointmentPaymentRules.OPEN_VISIT_STATUSES, calls.single().arguments[1])
        assertEquals(ApprovalsQueryService.CEILING + 1, (calls.single().arguments[2] as Pageable).pageSize)
    }

    @Test
    fun `counts ignore the bucket filter, groups follow it`() {
        queue = listOf(overdue, today, tomorrow, later)
        val r = list(ApprovalsQuery(filter = ApprovalFilter.TODAY))
        assertEquals(ApprovalCounts(all = 4, today = 1, upcoming = 2, overdue = 1), r.counts)
        assertEquals(listOf("TODAY"), r.groups.map { it.bucket })
        assertEquals(listOf(2L), r.content.map { it.appointment.id })
        assertEquals(1, r.totalElements)
    }

    @Test
    fun `the overdue group is one group with a null day`() {
        queue = listOf(overdue, visit(5, "2026-12-15T05:00:00Z"), today).sortedBy { it.startAt }
        val groups = list().groups
        assertEquals(listOf("OVERDUE", "TODAY"), groups.map { it.bucket })
        assertNull(groups[0].clinicDay)
        assertEquals(2, groups[0].count)
    }

    @Test
    fun `sums are kept per currency`() {
        queue = listOf(today, visit(6, "2026-12-22T05:00:00Z", amount = 5_000, currency = "USD"))
        val r = list()
        val expected = listOf(CurrencyTotal("USD", 1, 5_000), CurrencyTotal("UZS", 1, 100_000))
        assertEquals(1, r.groups.size)
        assertEquals(expected, r.groups.single().totals)
        assertEquals(2, r.groups.single().count)
        assertEquals(expected, r.totals)
    }

    @Test
    fun `search matches patient name, service title and a numeric patient id`() {
        queue = listOf(
            visit(1, "2026-12-22T05:00:00Z", patient = PatientProfile(id = 501L, fullName = "Jasur Aliyev")),
            visit(2, "2026-12-22T06:00:00Z", service = "Dental cleaning"),
            visit(3, "2026-12-22T06:30:00Z", patient = PatientProfile(id = 777L, fullName = "Other")),
        )
        assertEquals(listOf(1L), list(ApprovalsQuery(q = " aliyev ")).content.map { it.appointment.id })
        assertEquals(listOf(2L), list(ApprovalsQuery(q = "CLEANING")).content.map { it.appointment.id })
        assertEquals(listOf(3L), list(ApprovalsQuery(q = "777")).content.map { it.appointment.id })
        assertEquals(0, list(ApprovalsQuery(q = "nobody")).totalElements)
    }

    @Test
    fun `doctor and service filters narrow rows and counts but not the doctor and service lists`() {
        queue = listOf(
            visit(1, "2026-12-22T05:00:00Z", doctor = drA, service = "Consultation"),
            visit(2, "2026-12-22T06:00:00Z", doctor = drB, service = "X-ray"),
            visit(3, "2026-12-23T06:00:00Z", doctor = drB, service = "Consultation "),
        )
        val r = list(ApprovalsQuery(doctorId = drB.id, service = " consultation "))
        assertEquals(listOf(3L), r.content.map { it.appointment.id })
        assertEquals(1, r.counts.all)
        assertEquals(listOf(ApprovalDoctor(21, "Aziz Karimov", 1), ApprovalDoctor(22, "Bobur Nazarov", 2)), r.doctors)
        assertEquals(listOf("Consultation", "X-ray"), r.services)
    }

    @Test
    fun `pages are stable and totals cover every page`() {
        queue = (1L..5L).map { visit(it, "2026-12-22T0${it}:00:00Z") }
        val first = list(ApprovalsQuery(page = 0, size = 2))
        assertEquals(5, first.totalElements)
        assertFalse(first.last)
        assertEquals(listOf(1L, 2L), first.content.map { it.appointment.id })
        assertEquals(listOf(CurrencyTotal("UZS", 5, 500_000)), first.totals)
        val third = list(ApprovalsQuery(page = 2, size = 2))
        assertTrue(third.last)
        assertEquals(listOf(5L), third.content.map { it.appointment.id })
        assertTrue(list(ApprovalsQuery(page = Int.MAX_VALUE, size = 200)).content.isEmpty())
    }

    @Test
    fun `the hint says passed for earlier days and ended for today's finished visits`() {
        queue = listOf(overdue, visit(7, "2026-12-22T06:00:00Z"), visit(8, "2026-12-22T06:45:00Z"), tomorrow)
        assertEquals(listOf("VISIT_PASSED", "VISIT_ENDED", null, null), list().content.map { it.hint })
    }

    @Test
    fun `the badge count is overdue plus today`() {
        queue = listOf(overdue, today, tomorrow, later)
        assertEquals(ApprovalsCount(2, listOf(CurrencyTotal("UZS", 2, 200_000)), false), service.count(principal, clinic.id))
    }

    @Test
    fun `to approve summary - count for all doctors, totals per currency for the chosen doctor`() {
        queue = listOf(
            visit(1, "2026-12-21T05:00:00Z", doctor = drA, amount = 100_000, currency = "UZS"),
            visit(2, "2026-12-22T05:00:00Z", doctor = drB, amount = 200_000, currency = "UZS"),
            visit(3, "2026-12-22T05:30:00Z", doctor = drB, amount = 3_000, currency = "USD"),
            visit(4, "2026-12-24T05:30:00Z", doctor = drB, amount = 9_000, currency = "USD"),
        )
        val forB = service.toApproveSummary(clinic.id, drB.id)
        assertEquals(3, forB.count)
        assertEquals(listOf(CurrencyTotal("USD", 1, 3_000), CurrencyTotal("UZS", 1, 200_000)), forB.totals)
        val all = service.toApproveSummary(clinic.id, null)
        assertEquals(ToApproveSummary(3, listOf(CurrencyTotal("USD", 1, 3_000), CurrencyTotal("UZS", 2, 300_000))), all)
    }

    private fun settlement(number: Long, amount: Long, appointment: Appointment) = TreatmentPlanPayment(
        id = 300L + number,
        plan = TreatmentPlan(id = 1L, clinic = clinic, patient = appointment.patient, status = TreatmentPlan.Status.ACTIVE),
        amountMinor = amount, currency = appointment.paymentCurrency.orEmpty(), method = TreatmentPlanPayment.PaymentMethod.CASH,
        linkedAppointment = appointment, paymentNumber = number, kind = TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT,
        recordedByUser = User(id = 50L, passwordHash = "x"), recordedAt = OffsetDateTime.parse("2026-12-22T06:00:00Z"),
    )

    @Test
    fun `confirmed today is totalled per currency by the amount paid`() {
        settlements = listOf(settlement(12, 80_000, today), settlement(13, 5_000, visit(9, "2026-12-22T05:00:00Z", currency = "USD")))
        receiptFor = 312L
        val r = list()
        assertEquals(listOf(CurrencyTotal("USD", 1, 5_000), CurrencyTotal("UZS", 1, 80_000)), r.confirmedTodayTotals)
        val row = r.confirmedToday.first()
        assertEquals(12L, row.paymentNumber)
        assertEquals(today.id, row.appointmentId)
        assertEquals("Desk User", row.confirmedByName)
        assertEquals(listOf(true, false), r.confirmedToday.map { it.hasReceipt })
    }

    @Test
    fun `confirmed today starts at midnight in the clinic's zone`() {
        list()
        assertEquals(OffsetDateTime.parse("2026-12-21T19:00:00Z").toInstant(), settlementsSince?.toInstant())
    }

    @Test
    fun `more than the ceiling sets truncated`() {
        queue = (1L..2001L).map { visit(it, "2026-12-22T05:00:00Z") }
        val r = list(ApprovalsQuery(size = 1))
        assertTrue(r.truncated)
        assertEquals(2000, r.totalElements)
        assertTrue(service.count(principal, clinic.id).truncated)
        queue = queue.take(2000)
        assertFalse(list().truncated)
    }
}
