package com.shifa.clinics.application

import com.shifa.appointments.application.Appointments
import com.shifa.appointments.domain.Appointment
import com.shifa.auth.application.Users
import com.shifa.auth.domain.User
import com.shifa.clinics.api.dto.MarkNotCollectedRequest
import com.shifa.clinics.domain.AppointmentPaymentNotCollected
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.AppointmentPaymentNotCollectedRepository
import com.shifa.clinics.infrastructure.ClinicMembershipRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.patients.domain.PatientProfile
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import jakarta.validation.Validation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional

/** BE-W7: "not collected", without a database. */
class AppointmentPaymentNotCollectedServiceTest {

    private val clinic = Clinic(id = 3L, name = "Clinic").apply { timeZone = "Asia/Tashkent" }
    private val otherClinic = Clinic(id = 4L, name = "Other")
    private val actor = User(id = 5L, passwordHash = "x")
    private val doctor = DoctorProfile(id = 20L, user = User(id = 6L, passwordHash = "x"), firstName = "D", lastName = "D", practiceClinic = clinic)
    private val patient = PatientProfile(id = 77L, fullName = "Patient")
    private val principal = "principal"

    // 2026-12-22 15:00 in Tashkent.
    private val clock: Clock = Clock.fixed(Instant.parse("2026-12-22T10:00:00Z"), ZoneOffset.UTC)
    private var stored: AppointmentPaymentNotCollected? = null
    private val audits = mutableListOf<Map<String, Any?>>()

    private var visit = visit()

    private fun visit(start: String = "2026-12-22T12:00:00Z", of: DoctorProfile = doctor) = Appointment(
        id = 8L, doctor = of, patient = patient, startAt = Instant.parse(start), endAt = Instant.parse(start).plusSeconds(1800),
        location = "Clinic", status = Appointment.Status.CONFIRMED,
    ).apply {
        paymentStatus = Appointment.PaymentStatus.PAY_IN_CLINIC
        paymentAmountMinor = 100_000
        paymentCurrency = "UZS"
    }

    private val appointments = mock(Appointments::class.java) { inv ->
        if (inv.method.name == "findByIdForUpdate") Optional.of(visit).filter { it.id == inv.arguments[0] } else RETURNS_DEFAULTS.answer(inv)
    }
    private val membershipRepo = mock(ClinicMembershipRepository::class.java)
    private val clinicAccess = mock(ClinicAccessService::class.java)
    private val financeAccess = mock(ClinicFinanceAccessService::class.java)
    private val users = mock(Users::class.java)
    private val marks = mock(AppointmentPaymentNotCollectedRepository::class.java) { inv ->
        when (inv.method.name) {
            "findByAppointment_Id" -> stored
            "save" -> (inv.arguments[0] as AppointmentPaymentNotCollected).also { stored = it }
            else -> RETURNS_DEFAULTS.answer(inv)
        }
    }
    private val paymentsRepo = mock(TreatmentPlanPaymentRepository::class.java)
    private val audit = mock(ClinicFinanceAuditService::class.java) { inv ->
        if (inv.method.name == "record") {
            assertEquals("MARK_NOT_COLLECTED", inv.arguments[2])
            @Suppress("UNCHECKED_CAST")
            audits += inv.arguments[5] as Map<String, Any?>
        }
        RETURNS_DEFAULTS.answer(inv)
    }
    private val actorNames = mock(ClinicActorNames::class.java)

    private val service = AppointmentPaymentNotCollectedService(
        appointments, ClinicVisits(membershipRepo, clock), clinicAccess, financeAccess, users, marks, paymentsRepo, audit, actorNames, clock,
    )

    init {
        `when`(clinicAccess.resolveBookingActorUserId(principal)).thenReturn(5L)
        `when`(users.findById(5L)).thenReturn(Optional.of(actor))
        `when`(actorNames.displayName(actor)).thenReturn("Desk Person")
    }

    private fun mark() = service.mark(principal, 3L, 8L, "  Patient left without paying  ")

    private fun saves() = mockingDetails(marks).invocations.count { it.method.name == "save" }

    private fun conflict(block: () -> Unit): CodedStatusException =
        assertThrows<CodedStatusException> { block() }.also { assertEquals(HttpStatus.CONFLICT, it.statusCode) }

    @Test
    fun `marking writes one row and one audit row and leaves the visit as it is`() {
        val result = mark()

        val row = requireNotNull(stored)
        assertEquals("Patient left without paying", row.reason)
        assertEquals(100_000L, row.expectedAmountMinor)
        assertEquals("UZS", row.currency)
        assertEquals(actor, row.createdByUser)
        assertEquals(clinic, row.clinic)
        assertEquals(listOf(mapOf<String, Any?>("expectedAmountMinor" to 100_000L, "currency" to "UZS")), audits)
        verify(audit).record(3L, 5L, "MARK_NOT_COLLECTED", "APPOINTMENT", 8L, audits.single())
        assertEquals(Appointment.PaymentStatus.PAY_IN_CLINIC, visit.paymentStatus)
        verify(appointments, never()).save(visit)
        verifyNoInteractions(paymentsRepo)
        assertEquals(8L, result.appointmentId)
        assertEquals(3L, result.clinicId)
        assertEquals(5L, result.markedByUserId)
        assertEquals("Desk Person", result.markedByName)
        assertEquals(Instant.parse("2026-12-22T10:00:00Z"), result.markedAt.toInstant())
    }

    @Test
    fun `marking twice returns the first row`() {
        val first = mark()
        val second = service.mark(principal, 3L, 8L, "another reason")

        assertEquals(1, saves())
        assertEquals(1, audits.size)
        assertEquals(first, second)
        assertEquals("Patient left without paying", second.reason)
    }

    @Test
    fun `another clinic's mark is not returned`() {
        stored = AppointmentPaymentNotCollected(appointment = visit, clinic = otherClinic, reason = "theirs")

        val e = conflict { mark() }

        assertEquals(ErrorCode.PAYMENT_NOT_CONFIRMABLE, e.code)
        assertEquals(mapOf("reason" to "MARKED_BY_ANOTHER_CLINIC"), e.extra)
        assertEquals(0, saves())
        assertTrue(audits.isEmpty())
    }

    @Test
    fun `a paid visit cannot be marked`() {
        visit.paymentStatus = Appointment.PaymentStatus.PAID

        val e = conflict { mark() }

        assertEquals(ErrorCode.PAYMENT_ALREADY_CONFIRMED, e.code)
        assertEquals("APP", e.extra["paymentChannel"])
        assertFalse(e.extra.containsKey("paymentRef"))
        assertEquals(0, saves())
    }

    @Test
    fun `a visit paid at the desk is refused with its reference only for the clinic that holds it`() {
        visit.paymentStatus = Appointment.PaymentStatus.PAID
        fun settlementIn(c: Clinic) = TreatmentPlanPayment(
            plan = TreatmentPlan(id = 1L, clinic = c, patient = patient), amountMinor = 100_000, method = TreatmentPlanPayment.PaymentMethod.CASH,
            paymentNumber = 131L, kind = TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT,
        )

        `when`(paymentsRepo.findSettlementByAppointmentId(8L)).thenReturn(settlementIn(clinic))
        assertEquals(mapOf("paymentChannel" to "CLINIC", "paymentRef" to "PAY-131"), conflict { mark() }.extra)

        `when`(paymentsRepo.findSettlementByAppointmentId(8L)).thenReturn(settlementIn(otherClinic))
        assertEquals(mapOf("paymentChannel" to "CLINIC"), conflict { mark() }.extra)
        assertEquals(0, saves())
    }

    @Test
    fun `a cancelled visit cannot be marked`() {
        visit.status = Appointment.Status.CANCELLED

        val e = conflict { mark() }

        assertEquals(ErrorCode.PAYMENT_NOT_CONFIRMABLE, e.code)
        assertEquals("VISIT_NOT_OPEN", e.extra["reason"])
        assertEquals(0, saves())
    }

    @Test
    fun `a visit without a currency cannot be marked`() {
        visit.paymentCurrency = null

        assertEquals("NO_PRICE", conflict { mark() }.extra["reason"])
    }

    @Test
    fun `a future visit cannot be marked`() {
        // 19:30 UTC on the 22nd is the 23rd in Tashkent.
        visit = visit(start = "2026-12-22T19:30:00Z")

        val e = conflict { mark() }

        assertEquals(ErrorCode.PAYMENT_TOO_EARLY, e.code)
        assertEquals(mapOf("visitDay" to "2026-12-23", "today" to "2026-12-22", "timeZone" to "Asia/Tashkent"), e.extra)
        assertEquals(0, saves())
    }

    @Test
    fun `a blank reason is refused`() {
        val validator = Validation.buildDefaultValidatorFactory().validator

        assertFalse(validator.validate(MarkNotCollectedRequest("   ")).isEmpty())
        assertFalse(validator.validate(MarkNotCollectedRequest("x".repeat(301))).isEmpty())
        assertTrue(validator.validate(MarkNotCollectedRequest("x".repeat(300))).isEmpty())
        // No-break spaces pass @NotBlank: the use-case refuses them as VALIDATION before anything is read.
        val e = assertThrows<CodedStatusException> { service.mark(principal, 3L, 8L, "\u00A0\u00A0") }
        assertEquals(HttpStatus.BAD_REQUEST, e.statusCode)
        assertEquals(ErrorCode.VALIDATION, e.code)
        verifyNoInteractions(clinicAccess, appointments)
        assertEquals(0, saves())
    }

    @Test
    fun `a non-member is refused before the visit is read`() {
        doThrow(ResponseStatusException(HttpStatus.FORBIDDEN)).`when`(clinicAccess).assertPrincipalMayAccessClinic(principal, 3L)

        val e = assertThrows<ResponseStatusException> { mark() }

        assertEquals(HttpStatus.FORBIDDEN, e.statusCode)
        verifyNoInteractions(financeAccess)
        verify(appointments, never()).findByIdForUpdate(anyLong())
        assertEquals(0, saves())
        assertTrue(audits.isEmpty())
    }

    @Test
    fun `a doctor may not mark`() {
        doThrow(CodedStatusException(HttpStatus.FORBIDDEN, "Your clinic role cannot confirm payments", ErrorCode.FORBIDDEN))
            .`when`(financeAccess).assertCanConfirmPayments(principal, 3L)

        val e = assertThrows<CodedStatusException> { mark() }

        assertEquals(HttpStatus.FORBIDDEN, e.statusCode)
        verify(appointments, never()).findByIdForUpdate(anyLong())
        assertEquals(0, saves())
    }

    @Test
    fun `a visit of another clinic is not found`() {
        visit = visit(of = DoctorProfile(id = 21L, user = User(id = 7L, passwordHash = "x"), firstName = "O", lastName = "O", practiceClinic = otherClinic))

        val e = assertThrows<ResponseStatusException> { mark() }

        assertEquals(HttpStatus.NOT_FOUND, e.statusCode)
        assertEquals(0, saves())
        assertTrue(audits.isEmpty())
    }
}
