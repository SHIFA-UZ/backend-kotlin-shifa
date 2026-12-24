package com.shifa.clinics.application

import com.shifa.appointments.application.Appointments
import com.shifa.appointments.domain.Appointment
import com.shifa.auth.application.Users
import com.shifa.auth.domain.User
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.ClinicMembership
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanCatalogItem
import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.domain.TreatmentPlanPayment.PaymentMethod
import com.shifa.clinics.infrastructure.ClinicMembershipRepository
import com.shifa.clinics.infrastructure.TreatmentPlanCatalogItemRepository
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.clinics.infrastructure.TreatmentPlanRepository
import com.shifa.doctors.application.DoctorServices
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.doctors.domain.DoctorService
import com.shifa.patients.domain.PatientProfile
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Optional

/** BE-W6: confirming a pay-in-clinic visit, without a database. The database cases are in BE-W13. */
class AppointmentPaymentConfirmationServiceTest {

    private val clinic = Clinic(id = 3L, name = "Clinic").apply { timeZone = "Asia/Tashkent" }
    private val otherClinic = Clinic(id = 4L, name = "Other")
    private val actor = User(id = 5L, passwordHash = "x")
    private val doctorUser = User(id = 6L, passwordHash = "x")
    private val doctor = DoctorProfile(id = 20L, user = doctorUser, firstName = "D", lastName = "D", practiceClinic = clinic)
    private val patient = PatientProfile(id = 77L, fullName = "Patient")
    private val plan = TreatmentPlan(id = 1L, clinic = clinic, patient = patient, status = TreatmentPlan.Status.ACTIVE, planKind = TreatmentPlan.PlanKind.VISIT)
    private val principal = "principal"

    // 2026-12-22 15:00 in Tashkent.
    private var clock: Clock = Clock.fixed(Instant.parse("2026-12-22T10:00:00Z"), ZoneOffset.UTC)
    private val memberships = mutableListOf<ClinicMembership>()
    private var settlement: TreatmentPlanPayment? = null
    private var command: DeskPaymentCommand? = null
    private val savedLines = mutableListOf<TreatmentPlanLine>()
    private var linesAtLock: Int? = null

    private val visit = visit()

    private fun visit(
        start: String = "2026-12-22T12:00:00Z",
        of: DoctorProfile = doctor,
    ) = Appointment(
        id = 8L, doctor = of, patient = patient, startAt = Instant.parse(start), endAt = Instant.parse(start).plusSeconds(1800),
        location = "Clinic", status = Appointment.Status.CONFIRMED,
    ).apply {
        paymentStatus = Appointment.PaymentStatus.PAY_IN_CLINIC
        paymentAmountMinor = 100_000
        paymentCurrency = "UZS"
        serviceId = 40L
        serviceTitle = "Consultation"
    }

    private var current: Appointment = visit
    private val appointments = mock(Appointments::class.java) { inv ->
        when (inv.method.name) {
            "findByIdForUpdate" -> Optional.of(current).filter { it.id == inv.arguments[0] }
            "save" -> inv.arguments[0]
            else -> RETURNS_DEFAULTS.answer(inv)
        }
    }
    private val membershipRepo = mock(ClinicMembershipRepository::class.java) { inv ->
        if (inv.method.name == "findByUserIdIn") memberships.toList() else RETURNS_DEFAULTS.answer(inv)
    }
    private val clinicAccess = mock(ClinicAccessService::class.java)
    private val financeAccess = mock(ClinicFinanceAccessService::class.java)
    private val users = mock(Users::class.java)
    private val paymentsRepo = mock(TreatmentPlanPaymentRepository::class.java) { inv ->
        if (inv.method.name == "findSettlementByAppointmentId") settlement else RETURNS_DEFAULTS.answer(inv)
    }
    private val linesRepo = mock(TreatmentPlanLineRepository::class.java) { inv ->
        when (inv.method.name) {
            "save" -> (inv.arguments[0] as TreatmentPlanLine).also { savedLines += it }
            "findByPlan_IdOrderBySortOrderAscIdAsc" -> listOf(line(sortOrder = 4))
            else -> RETURNS_DEFAULTS.answer(inv)
        }
    }
    private val plans = mock(TreatmentPlanRepository::class.java) { inv ->
        if (inv.method.name != "findByIdForUpdate") return@mock RETURNS_DEFAULTS.answer(inv)
        linesAtLock = savedLines.size
        Optional.of(plan)
    }
    private val catalogItems = mock(TreatmentPlanCatalogItemRepository::class.java)
    private val doctorServices = mock(DoctorServices::class.java)
    private val visitCharges = mock(VisitChargeService::class.java) { inv ->
        if (inv.method.name == "visitPlanFor") plan else RETURNS_DEFAULTS.answer(inv)
    }
    private val deskPayments = mock(DeskPaymentService::class.java) { inv ->
        if (inv.method.name != "record") return@mock RETURNS_DEFAULTS.answer(inv)
        val cmd = inv.arguments[0] as DeskPaymentCommand
        command = cmd
        TreatmentPlanPayment(
            id = 100L, plan = plan, amountMinor = cmd.amountMinor, currency = cmd.currency, method = cmd.method, memo = cmd.memo,
            recordedByUser = actor, linkedAppointment = cmd.linkedAppointment, paymentNumber = 131L,
            kind = TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT, reference = cmd.settlement?.reference,
            serviceId = cmd.settlement?.serviceId, serviceTitle = cmd.settlement?.serviceTitle,
            expectedAmountMinor = cmd.settlement?.expectedAmountMinor,
        )
    }
    private val actorNames = mock(ClinicActorNames::class.java)

    private val service get() = AppointmentPaymentConfirmationService(
        appointments, ClinicVisits(membershipRepo, clock), clinicAccess, financeAccess, users, paymentsRepo, linesRepo, plans, catalogItems,
        doctorServices, visitCharges, deskPayments, actorNames, clock,
    )

    init {
        `when`(clinicAccess.resolveBookingActorUserId(principal)).thenReturn(5L)
        `when`(users.findById(5L)).thenReturn(Optional.of(actor))
        `when`(actorNames.displayName(actor)).thenReturn("Desk Person")
    }

    private fun line(sortOrder: Int) = TreatmentPlanLine(plan = plan, title = "x", unitPriceMinor = 1, sortOrder = sortOrder)

    private fun cmd(
        amountMinor: Long = 100_000,
        method: PaymentMethod = PaymentMethod.CASH,
        currency: String? = null,
        note: String? = null,
        reference: String? = null,
        serviceKey: String? = null,
    ) = ConfirmPaymentCommand(amountMinor, method, currency, note, reference, serviceKey)

    private fun confirm(c: ConfirmPaymentCommand = cmd(), clinicId: Long = 3L) = service.confirm(principal, clinicId, 8L, c)

    private fun refused(c: ConfirmPaymentCommand = cmd(), clinicId: Long = 3L): ResponseStatusException =
        assertThrows<ResponseStatusException> { confirm(c, clinicId) }

    private fun coded(c: ConfirmPaymentCommand = cmd()): CodedStatusException = refused(c) as CodedStatusException

    private fun assertNothingWritten() {
        assertTrue(savedLines.isEmpty())
        assertNull(command)
        assertEquals(0, calls(appointments, "save"))
    }

    private fun calls(mock: Any, name: String) = mockingDetails(mock).invocations.count { it.method.name == name }

    private fun settlementIn(planClinic: Clinic) = TreatmentPlanPayment(
        id = 99L, plan = TreatmentPlan(id = 2L, clinic = planClinic, patient = patient), amountMinor = 100_000,
        method = PaymentMethod.CASH, paymentNumber = 77L, kind = TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT,
    )

    @Test
    fun `confirming writes one line, one payment and marks the visit paid`() {
        val result = confirm(cmd(reference = " R-1 ", note = "  "))

        val line = savedLines.single()
        assertEquals(TreatmentPlanLine.ORIGIN_APPOINTMENT_SETTLEMENT, line.origin)
        assertEquals(100_000, line.unitPriceMinor)
        assertEquals(1, line.quantity)
        assertEquals(0, line.discountMinor)
        assertEquals("UZS", line.currency)
        assertEquals(5, line.sortOrder)
        assertEquals(TreatmentPlanLine.LineStatus.COMPLETED, line.status)
        assertEquals("Consultation", line.title)
        assertNull(line.catalogItem)
        assertEquals(visit, line.linkedAppointment)
        assertNull(visit.linkedTreatmentPlanLine)

        val c = requireNotNull(command)
        assertEquals(1, calls(deskPayments, "record"))
        assertEquals(principal, c.principal)
        assertEquals(DeskPaymentAccess.CONFIRM_ROUTE, c.access)
        assertEquals(true, c.allowOverpayment)
        assertEquals("CONFIRM_APPOINTMENT_PAYMENT", c.auditAction)
        assertEquals(1L, c.planId)
        assertEquals(visit, c.linkedAppointment)
        assertNull(c.memo)
        assertEquals(TreatmentPlanFinanceService.SettlementDetails("R-1", 40L, "Consultation", 100_000), c.settlement)

        assertEquals(Appointment.PaymentStatus.PAID, visit.paymentStatus)
        assertEquals(1, calls(appointments, "save"))
        assertEquals(131L, result.payment.paymentNumber)
        assertEquals(3L, result.clinicId)
        assertEquals(1L, result.treatmentPlanId)
        assertEquals(5L, result.confirmedByUserId)
        assertEquals("Desk Person", result.confirmedByName)
    }

    @Test
    fun `the snapshot price of the visit is not rewritten`() {
        val result = confirm(cmd(amountMinor = 80_000, note = " less "))
        assertEquals(100_000L, result.payment.expectedAmountMinor)

        assertEquals(100_000L, visit.paymentAmountMinor)
        assertEquals(100_000L, command?.settlement?.expectedAmountMinor)
        assertEquals(80_000L, command?.amountMinor)
        assertEquals("less", command?.memo)
        assertEquals(80_000, savedLines.single().unitPriceMinor)
        assertEquals(40L, visit.serviceId)
        assertEquals("Consultation", visit.serviceTitle)
    }

    @Test
    fun `a different amount needs a note`() {
        val e = coded(cmd(amountMinor = 80_000, note = " "))
        assertEquals(HttpStatus.BAD_REQUEST, e.statusCode)
        assertEquals(ErrorCode.PAYMENT_NOTE_REQUIRED, e.code)
        assertEquals(100_000L, e.extra["expectedAmountMinor"])
        assertEquals("UZS", e.extra["currency"])
        assertNothingWritten()
    }

    @Test
    fun `the same amount needs no note`() {
        confirm(cmd(amountMinor = 100_000))
        assertEquals(Appointment.PaymentStatus.PAID, visit.paymentStatus)
    }

    @Test
    fun `a paid visit is refused with its reference`() {
        visit.paymentStatus = Appointment.PaymentStatus.PAID
        settlement = settlementIn(clinic)
        val e = coded()
        assertEquals(HttpStatus.CONFLICT, e.statusCode)
        assertEquals(ErrorCode.PAYMENT_ALREADY_CONFIRMED, e.code)
        assertEquals("PAY-77", e.extra["paymentRef"])
        assertEquals("CLINIC", e.extra["paymentChannel"])
        assertNothingWritten()
    }

    @Test
    fun `a visit paid in the app is refused without a reference key`() {
        visit.paymentStatus = Appointment.PaymentStatus.PAID
        val e = coded()
        assertEquals(ErrorCode.PAYMENT_ALREADY_CONFIRMED, e.code)
        assertEquals("APP", e.extra["paymentChannel"])
        assertFalse(e.extra.containsKey("paymentRef"))
    }

    @Test
    fun `a settlement held by another clinic is not named`() {
        visit.paymentStatus = Appointment.PaymentStatus.PAID
        settlement = settlementIn(otherClinic)
        val e = coded()
        assertEquals("CLINIC", e.extra["paymentChannel"])
        assertFalse(e.extra.containsKey("paymentRef"))
    }

    @Test
    fun `an existing settlement row is refused even when the visit says pay in clinic`() {
        settlement = settlementIn(clinic)
        val e = coded()
        assertEquals(ErrorCode.PAYMENT_ALREADY_CONFIRMED, e.code)
        assertEquals("PAY-77", e.extra["paymentRef"])
        assertEquals(1, calls(paymentsRepo, "findSettlementByAppointmentId"))
        assertNothingWritten()
    }

    @Test
    fun `a visit the clinic rule rejects is not found`() {
        // The doctor worked at another clinic when the visit was booked (shared clinic rule).
        val booked = OffsetDateTime.parse("2026-12-01T09:00:00Z")
        Appointment::class.java.getDeclaredField("createdAt").apply { isAccessible = true }.set(visit, booked)
        memberships += membership(otherClinic, booked.minusDays(30))
        memberships += membership(clinic, booked.plusDays(1))

        assertEquals(HttpStatus.NOT_FOUND, refused().statusCode)
        assertEquals(1, calls(appointments, "findByIdForUpdate"))
        assertEquals(0, calls(paymentsRepo, "findSettlementByAppointmentId"))
        assertEquals(0, calls(visitCharges, "visitPlanFor"))
        assertNothingWritten()
    }

    private fun membership(of: Clinic, since: OffsetDateTime) = ClinicMembership(
        clinic = of, user = doctorUser, membershipRole = ClinicMembership.MembershipRole.DOCTOR, doctorProfile = doctor,
        active = true, createdAt = since,
    )

    @Test
    fun `a visit of another clinic is not found`() {
        assertEquals(HttpStatus.NOT_FOUND, refused(clinicId = 4L).statusCode)
        assertNothingWritten()
    }

    @Test
    fun `a doctor without a practice clinic is not found`() {
        current = visit(of = DoctorProfile(id = 21L, user = doctorUser, firstName = "D", lastName = "D", practiceClinic = null))
        assertEquals(HttpStatus.NOT_FOUND, refused().statusCode)
        assertNothingWritten()
    }

    @Test
    fun `a visit with an amount but no currency is refused`() {
        visit.paymentCurrency = " "
        assertEquals("NO_PRICE", coded().extra["reason"])
    }

    @Test
    fun `a visit without a price is refused`() {
        for (amount in listOf(null, 0L)) {
            visit.paymentAmountMinor = amount
            val e = coded()
            assertEquals(ErrorCode.PAYMENT_NOT_CONFIRMABLE, e.code)
            assertEquals("NO_PRICE", e.extra["reason"])
        }
        assertNothingWritten()
    }

    @Test
    fun `a cancelled, no-show or requested visit is refused`() {
        for (status in listOf(Appointment.Status.CANCELLED, Appointment.Status.NO_SHOW, Appointment.Status.REQUESTED)) {
            visit.status = status
            val e = coded()
            assertEquals(HttpStatus.CONFLICT, e.statusCode)
            assertEquals(ErrorCode.PAYMENT_NOT_CONFIRMABLE, e.code)
            assertEquals("VISIT_NOT_OPEN", e.extra["reason"])
        }
        assertNothingWritten()
    }

    @Test
    fun `a visit that needs no payment or was refunded is refused`() {
        val statuses = listOf(Appointment.PaymentStatus.NOT_REQUIRED, Appointment.PaymentStatus.PENDING, Appointment.PaymentStatus.REFUNDED)
        for (status in statuses) {
            visit.paymentStatus = status
            assertEquals("NOT_PAY_IN_CLINIC", coded().extra["reason"])
        }
        assertNothingWritten()
    }

    @Test
    fun `a visit tomorrow in the clinic's zone is too early`() {
        clock = Clock.fixed(Instant.parse("2026-12-22T18:30:00Z"), ZoneOffset.UTC) // 23:30 on the 22nd in Tashkent
        current = visit(start = "2026-12-22T19:30:00Z") // 00:30 on the 23rd in Tashkent
        val e = coded()
        assertEquals(HttpStatus.CONFLICT, e.statusCode)
        assertEquals(ErrorCode.PAYMENT_TOO_EARLY, e.code)
        assertEquals("2026-12-23", e.extra["visitDay"])
        assertEquals("2026-12-22", e.extra["today"])
        assertEquals("Asia/Tashkent", e.extra["timeZone"])
        assertNothingWritten()
    }

    @Test
    fun `a visit later today is allowed`() {
        current = visit(start = "2026-12-22T17:00:00Z") // 22:00 in Tashkent, the clock says 15:00
        confirm()
        assertEquals(Appointment.PaymentStatus.PAID, current.paymentStatus)
    }

    @Test
    fun `waived, other, click and stripe are not desk methods`() {
        for (method in listOf(PaymentMethod.WAIVED, PaymentMethod.OTHER, PaymentMethod.CLICK, PaymentMethod.STRIPE)) {
            val e = assertThrows<IllegalArgumentException> { confirm(cmd(method = method)) }
            assertEquals("Method must be CASH, CARD_EXTERNAL or TRANSFER", e.message)
        }
        assertNothingWritten()
    }

    @Test
    fun `another currency is refused and the visit's currency in another case is accepted`() {
        val e = coded(cmd(currency = "USD"))
        assertEquals(HttpStatus.BAD_REQUEST, e.statusCode)
        assertEquals(ErrorCode.PAYMENT_CURRENCY_MISMATCH, e.code)
        assertEquals("UZS", e.extra["planCurrency"])
        assertNothingWritten()

        confirm(cmd(currency = "uzs"))
        assertEquals("UZS", command?.currency)
    }

    @Test
    fun `a receptionist may confirm, a doctor may not`() {
        confirm() // the access service lets the receptionist through
        command = null
        savedLines.clear()
        visit.paymentStatus = Appointment.PaymentStatus.PAY_IN_CLINIC
        clearInvocations(appointments)
        doThrow(CodedStatusException(HttpStatus.FORBIDDEN, "no", ErrorCode.FORBIDDEN, extra = mapOf("reason" to "PAYMENT_CONFIRM_ROLE_REQUIRED")))
            .`when`(financeAccess).assertCanConfirmPayments(principal, 3L)

        assertEquals(HttpStatus.FORBIDDEN, refused().statusCode)
        assertEquals(0, calls(appointments, "findByIdForUpdate"))
        assertNothingWritten()
    }

    @Test
    fun `the plan always comes from the shared function, in the visit's currency`() {
        visit.paymentCurrency = "uzs"
        confirm()
        // Run twice: the choice, then once more on the state read under the plan lock (FU-B2); same plan, so done.
        val calls = mockingDetails(visitCharges).invocations.filter { it.method.name == "visitPlanFor" }
        assertEquals(2, calls.size)
        calls.forEach { assertEquals(listOf(clinic, patient, doctor, "UZS", 8L, true), it.arguments.toList()) }
        assertEquals(plan, savedLines.single().plan)
        assertEquals(1L, command?.planId)
        // No plan list read and no plan saved here: the only plan call is the row lock, before the line is written.
        assertEquals(listOf("findByIdForUpdate"), mockingDetails(plans).invocations.map { it.method.name })
        assertEquals(1L, mockingDetails(plans).invocations.single().arguments[0])
        assertEquals(0, linesAtLock) // locked before the settlement line was written
    }

    @Test
    fun `a catalogue key sets the service of the payment`() {
        val item = TreatmentPlanCatalogItem(id = 50L, clinic = clinic, title = "X-ray")
        `when`(catalogItems.findById(50L)).thenReturn(Optional.of(item))
        `when`(doctorServices.findByDoctor_IdAndSourceCatalogItem_Id(20L, 50L))
            .thenReturn(DoctorService(id = 41L, doctor = doctor, title = "X-ray"))

        confirm(cmd(serviceKey = " catalog:50 "))

        assertEquals(TreatmentPlanFinanceService.SettlementDetails(null, 41L, "X-ray", 100_000), command?.settlement)
        assertEquals("X-ray", savedLines.single().title)
        assertEquals(40L, visit.serviceId)
        assertEquals("Consultation", visit.serviceTitle)
    }

    @Test
    fun `a catalogue item of another clinic is refused`() {
        `when`(catalogItems.findById(50L)).thenReturn(Optional.of(TreatmentPlanCatalogItem(id = 50L, clinic = otherClinic, title = "X")))
        assertEquals("Selected service not found", assertThrows<IllegalArgumentException> { confirm(cmd(serviceKey = "catalog:50")) }.message)
        assertNothingWritten()
    }

    @Test
    fun `a doctor-service key of a colleague in this clinic names the service without its id`() {
        val colleague = DoctorProfile(id = 30L, user = User(id = 7L, passwordHash = "x"), firstName = "C", lastName = "C", practiceClinic = clinic)
        `when`(doctorServices.findById(60L)).thenReturn(Optional.of(DoctorService(id = 60L, doctor = colleague, title = "Cleaning")))

        confirm(cmd(serviceKey = "doctor:30:service:60"))

        assertEquals(TreatmentPlanFinanceService.SettlementDetails(null, null, "Cleaning", 100_000), command?.settlement)
    }

    @Test
    fun `a doctor-service key of another clinic is refused`() {
        val elsewhere = DoctorProfile(id = 31L, user = User(id = 8L, passwordHash = "x"), firstName = "E", lastName = "E", practiceClinic = otherClinic)
        `when`(doctorServices.findById(61L)).thenReturn(Optional.of(DoctorService(id = 61L, doctor = elsewhere, title = "Other")))
        for (key in listOf("doctor:31:service:61", "doctor:20:service:61", "doctor-service:61", "catalog:x")) {
            assertEquals("Selected service not found", assertThrows<IllegalArgumentException> { confirm(cmd(serviceKey = key)) }.message)
        }
        assertNothingWritten()
    }

    @Test
    fun `a marked not-collected visit can still be confirmed`() {
        // A mark is a row of its own and leaves payment_status PAY_IN_CLINIC: the confirm never reads marks.
        val types = AppointmentPaymentConfirmationService::class.java.declaredConstructors.single().parameterTypes
        assertTrue(types.none { it == NotCollectedMarks::class.java })
        confirm()
        assertEquals(Appointment.PaymentStatus.PAID, visit.paymentStatus)
    }

    @Test
    fun `a blank service key is refused, not read as the booked service`() {
        assertEquals("Selected service not found", assertThrows<IllegalArgumentException> { confirm(cmd(serviceKey = "  ")) }.message)
        assertNothingWritten()
    }

    @Test
    fun `no notification is sent`() {
        val types = AppointmentPaymentConfirmationService::class.java.declaredConstructors.single().parameterTypes
        assertTrue(types.none { it.packageName.startsWith("com.shifa.notifications") })
    }
}
