package com.shifa.clinics.application

import com.shifa.auth.application.Users
import com.shifa.auth.domain.User
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.FinancialRecord
import com.shifa.clinics.domain.InstallmentItem
import com.shifa.clinics.domain.InstallmentPlan
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.FinancialRecordRepository
import com.shifa.clinics.infrastructure.InstallmentItemRepository
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.clinics.infrastructure.TreatmentPlanRepository
import com.shifa.patients.domain.PatientProfile
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDate
import java.util.Optional

/** BE-W1: the desk recorder's rules, without a database. */
class DeskPaymentServiceTest {

    private val clinic = Clinic(id = 3L, name = "Clinic")
    private val patient = PatientProfile(id = 77L, fullName = "Patient")
    private val plan = TreatmentPlan(id = 1L, clinic = clinic, patient = patient, status = TreatmentPlan.Status.ACTIVE)
    private val actor = User(id = 5L, passwordHash = "x")
    private val principal = "principal"
    private val payment = TreatmentPlanPayment(
        id = 100L, plan = plan, amountMinor = 1, method = TreatmentPlanPayment.PaymentMethod.CASH, paymentNumber = 42L,
    )

    // What the finance service answers; the tests set these.
    private var remainingMinor = 100_000L
    private var planCurrency: String? = "UZS"
    private var recordFailure: RuntimeException? = null

    private val plans = mock(TreatmentPlanRepository::class.java)
    private val linesRepo = mock(TreatmentPlanLineRepository::class.java)
    private val paymentsRepo = mock(TreatmentPlanPaymentRepository::class.java)
    private val financialRecords = mock(FinancialRecordRepository::class.java)
    private val installmentItems = mock(InstallmentItemRepository::class.java)
    private val financeService = mock(TreatmentPlanFinanceService::class.java) { inv ->
        when (inv.method.name) {
            "recordPaymentAndSync" -> recordFailure?.let { throw it } ?: payment
            "planLiveTotals" -> TreatmentPlanFinanceService.PlanLiveTotals(0, 0, remainingMinor, "UZS")
            "planCurrency" -> planCurrency
            else -> RETURNS_DEFAULTS.answer(inv)
        }
    }
    private val installmentService = mock(InstallmentService::class.java) { inv ->
        if (inv.method.name == "markInstallmentPaid") item else RETURNS_DEFAULTS.answer(inv)
    }
    private var auditFailure: RuntimeException? = null
    private val auditService = mock(ClinicFinanceAuditService::class.java) { inv ->
        auditFailure?.takeIf { inv.method.name == "record" }?.let { throw it }
        RETURNS_DEFAULTS.answer(inv)
    }
    private val clinicAccess = mock(ClinicAccessService::class.java)
    private val financeAccess = mock(ClinicFinanceAccessService::class.java)
    private val users = mock(Users::class.java)
    private val service = DeskPaymentService(
        plans, linesRepo, paymentsRepo, financialRecords, installmentItems, financeService, installmentService, auditService,
        clinicAccess, financeAccess, users,
    )

    private val visit = com.shifa.appointments.domain.Appointment(
        id = 8L, doctor = com.shifa.doctors.domain.DoctorProfile(user = actor, firstName = "D", lastName = "D"), patient = patient,
        startAt = java.time.Instant.EPOCH, endAt = java.time.Instant.EPOCH.plusSeconds(60), location = "Clinic",
    )

    private val item = InstallmentItem(
        id = 11L,
        installmentPlan = InstallmentPlan(treatmentPlan = plan, totalAmountMinor = 100_000, numInstallments = 2, startDate = LocalDate.now()),
        sequenceNumber = 1,
        dueDate = LocalDate.now(),
        amountMinor = 50_000,
        currency = "UZS",
    )

    @BeforeEach
    fun setUp() {
        `when`(plans.findByIdForUpdate(1L)).thenReturn(Optional.of(plan))
        `when`(clinicAccess.resolveBookingActorUserId(principal)).thenReturn(5L)
        `when`(users.findById(5L)).thenReturn(Optional.of(actor))
        `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(1L)).thenReturn(listOf(mock(TreatmentPlanLine::class.java)))
        `when`(installmentItems.findTreatmentPlanIdByItemId(11L)).thenReturn(1L)
        `when`(installmentItems.findByIdForUpdate(11L)).thenReturn(Optional.of(item))
    }

    private fun command(
        amountMinor: Long = 100_000,
        currency: String = "UZS",
        access: DeskPaymentAccess = DeskPaymentAccess.FINANCE_ROUTE,
        allowOverpayment: Boolean? = null,
        financialRecordId: Long? = null,
    ) = DeskPaymentCommand(
        principal, access, 1L, amountMinor, currency, TreatmentPlanPayment.PaymentMethod.CASH, " note ",
        financialRecordId = financialRecordId, allowOverpayment = allowOverpayment,
    )

    private fun calls(mock: Any, name: String) = mockingDetails(mock).invocations.count { it.method.name == name }

    @Suppress("UNCHECKED_CAST")
    private fun auditDetails(): Map<String, Any?> =
        mockingDetails(auditService).invocations.single { it.method.name == "record" }.arguments[5] as Map<String, Any?>

    private fun assertNothingWritten() {
        assertEquals(0, calls(financeService, "recordPaymentAndSync"))
        assertEquals(0, calls(auditService, "record"))
    }

    private fun record(record: FinancialRecord) {
        `when`(financialRecords.findByIdForUpdate(record.id)).thenReturn(Optional.of(record))
    }

    private fun financialRecord(
        id: Long = 9L,
        recordClinic: Clinic = clinic,
        recordPlan: TreatmentPlan? = plan,
        currency: String = "UZS",
        status: FinancialRecord.Status = FinancialRecord.Status.ISSUED,
    ) = FinancialRecord(
        id = id, clinic = recordClinic, patient = patient, treatmentPlan = recordPlan,
        recordType = FinancialRecord.RecordType.INVOICE, status = status, currency = currency,
    )

    @Test
    fun `records the payment and writes one audit row with the amounts`() {
        assertSame(payment, service.record(command(amountMinor = 60_000)))
        val write = mockingDetails(financeService).invocations.single { it.method.name == "recordPaymentAndSync" }.arguments
        assertEquals(listOf<Any?>(1L, 60_000L, "UZS", TreatmentPlanPayment.PaymentMethod.CASH, "note", actor, null, null), write.take(8))
        assertEquals(1, calls(auditService, "record"))
        val details = auditDetails()
        assertEquals(60_000L, details["amountMinor"])
        assertEquals("UZS", details["currency"])
        assertEquals("CASH", details["method"])
        assertEquals(1L, details["treatmentPlanId"])
        assertEquals(100_000L, details["outstandingBeforeMinor"])
        assertEquals(false, details["overpayment"])
    }

    @Test
    fun `the finance route asks for the finance check, the plan route for patient visibility`() {
        service.record(command(access = DeskPaymentAccess.FINANCE_ROUTE))
        assertEquals(1, calls(financeAccess, "assertCanManagePatientFinance"))
        assertEquals(0, calls(clinicAccess, "assertPatientVisible"))
        assertEquals(1, calls(clinicAccess, "assertPrincipalMayAccessClinic"))

        service.record(command(access = DeskPaymentAccess.PLAN_ROUTE))
        assertEquals(1, calls(financeAccess, "assertCanManagePatientFinance"))
        assertEquals(1, calls(clinicAccess, "assertPatientVisible"))
        assertEquals(2, calls(clinicAccess, "assertPrincipalMayAccessClinic"))
    }

    @Test
    fun `a refused access check writes nothing`() {
        doThrow(ResponseStatusException(HttpStatus.FORBIDDEN)).`when`(financeAccess).assertCanManagePatientFinance(principal, 3L, 77L)
        assertEquals(403, assertThrows<ResponseStatusException> { service.record(command()) }.statusCode.value())
        assertNothingWritten()
    }

    @Test
    fun `a principal without a user is 401`() {
        `when`(users.findById(5L)).thenReturn(Optional.empty())
        assertEquals(401, assertThrows<ResponseStatusException> { service.record(command()) }.statusCode.value())
        assertNothingWritten()
    }

    @Test
    fun `rejects a currency that differs from the plan's lines`() {
        val e = assertThrows<CodedStatusException> { service.record(command(currency = "USD")) }
        assertEquals(ErrorCode.PAYMENT_CURRENCY_MISMATCH, e.code)
        assertEquals(400, e.statusCode.value())
        assertEquals("UZS", e.extra["planCurrency"])
        assertNothingWritten()
    }

    @Test
    fun `a currency that is not three letters is refused`() {
        val e = assertThrows<ResponseStatusException> { service.record(command(currency = " us ")) }
        assertEquals(400, e.statusCode.value())
        assertNothingWritten()
    }

    @Test
    fun `an empty plan takes the currency of its first payment`() {
        planCurrency = "USD" // what planCurrency answers for a plan without priced lines and one USD payment
        assertThrows<CodedStatusException> { service.record(command(currency = "UZS")) }
        service.record(command(currency = "USD"))
        assertEquals(1, calls(financeService, "recordPaymentAndSync"))
    }

    @Test
    fun `a plan with no lines and no payments accepts any currency`() {
        planCurrency = null
        service.record(command(currency = "EUR"))
        assertEquals(1, calls(financeService, "recordPaymentAndSync"))
    }

    @Test
    fun `compares currencies without regard to case or spaces`() {
        service.record(command(currency = " uzs "))
        assertEquals("UZS", auditDetails()["currency"])
    }

    @Test
    fun `an overpayment without the flag is accepted and audited as one`() {
        service.record(command(amountMinor = 150_000, allowOverpayment = null))
        assertEquals(true, auditDetails()["overpayment"])
    }

    @Test
    fun `an overpayment with the flag false is refused with the outstanding amount`() {
        val e = assertThrows<CodedStatusException> { service.record(command(amountMinor = 150_000, allowOverpayment = false)) }
        assertEquals(ErrorCode.PAYMENT_EXCEEDS_OUTSTANDING, e.code)
        assertEquals(409, e.statusCode.value())
        assertEquals(100_000L, e.extra["outstandingMinor"])
        assertEquals("UZS", e.extra["currency"])
        assertNothingWritten()
    }

    @Test
    fun `an overpayment with the flag true is accepted and audited`() {
        service.record(command(amountMinor = 150_000, allowOverpayment = true))
        assertEquals(true, auditDetails()["overpayment"])
    }

    @Test
    fun `an amount equal to the outstanding balance is not an overpayment`() {
        service.record(command(amountMinor = 100_000, allowOverpayment = false))
        assertEquals(false, auditDetails()["overpayment"])
    }

    @Test
    fun `a plan without lines is never an overpayment`() {
        `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(1L)).thenReturn(emptyList())
        remainingMinor = 0
        service.record(command(amountMinor = 50_000, allowOverpayment = false))
        assertEquals(false, auditDetails()["overpayment"])
    }

    @Test
    fun `the financial record is read under the plan lock and must fit the plan`() {
        val fitting = financialRecord()
        record(fitting)
        service.record(command(financialRecordId = 9L))
        inOrder(plans, financialRecords).apply {
            verify(plans).findByIdForUpdate(1L)
            verify(financialRecords).findByIdForUpdate(9L)
        }
        assertSame(fitting, mockingDetails(financeService).invocations.single { it.method.name == "recordPaymentAndSync" }.arguments[6])
        assertEquals(0, calls(financialRecords, "findById"))

        val otherPlan = TreatmentPlan(id = 2L, clinic = clinic, patient = patient)
        record(financialRecord(id = 20L, recordPlan = otherPlan))
        assertEquals(404, assertThrows<ResponseStatusException> { service.record(command(financialRecordId = 20L)) }.statusCode.value())
        record(financialRecord(id = 21L, recordClinic = Clinic(id = 4L, name = "Other")))
        assertEquals(404, assertThrows<ResponseStatusException> { service.record(command(financialRecordId = 21L)) }.statusCode.value())
        record(financialRecord(id = 22L, recordPlan = null))
        service.record(command(financialRecordId = 22L))
        assertEquals(2, calls(financeService, "recordPaymentAndSync"))
    }

    @Test
    fun `a financial record in another currency is refused`() {
        record(financialRecord(currency = "USD"))
        planCurrency = null
        val e = assertThrows<CodedStatusException> { service.record(command(financialRecordId = 9L)) }
        assertEquals(ErrorCode.PAYMENT_CURRENCY_MISMATCH, e.code)
        assertNothingWritten()
    }

    @Test
    fun `a voided financial record takes no payment`() {
        record(financialRecord(status = FinancialRecord.Status.VOIDED))
        val e = assertThrows<ResponseStatusException> { service.record(command(financialRecordId = 9L)) }
        assertEquals(400, e.statusCode.value())
        assertEquals("Financial record is voided", e.reason)
        assertNothingWritten()
    }

    @Test
    fun `a failing audit write fails the payment`() {
        val failure = IllegalStateException("audit insert failed")
        auditFailure = failure
        assertSame(failure, assertThrows<IllegalStateException> { service.record(command()) })
    }

    @Test
    fun `an instalment in another currency than its plan is refused`() {
        item.currency = "USD"
        val e = assertThrows<CodedStatusException> {
            service.recordInstallment(principal, 3L, 11L, TreatmentPlanPayment.PaymentMethod.CASH, null)
        }
        assertEquals(ErrorCode.PAYMENT_CURRENCY_MISMATCH, e.code)
        assertNothingWritten()
        assertEquals(0, calls(installmentService, "markInstallmentPaid"))
    }

    @Test
    fun `an instalment is locked after its plan and checked before the payment`() {
        assertSame(item, service.recordInstallment(principal, 3L, 11L, TreatmentPlanPayment.PaymentMethod.CASH, " memo "))
        inOrder(installmentItems, plans, financeService, installmentService, auditService).apply {
            verify(installmentItems).findTreatmentPlanIdByItemId(11L)
            verify(plans).findByIdForUpdate(1L)
            verify(installmentItems).findByIdForUpdate(11L)
            verify(financeService).recordPaymentAndSync(1L, 50_000L, "UZS", TreatmentPlanPayment.PaymentMethod.CASH, "memo", actor, installmentItemId = 11L)
            verify(installmentService).markInstallmentPaid(11L, payment)
        }
        assertEquals(0, calls(installmentItems, "findById"))
        val details = auditDetails()
        assertEquals(100L, details["paymentId"])
        assertEquals(50_000L, details["amountMinor"])

        item.status = InstallmentItem.Status.PAID
        val e = assertThrows<ResponseStatusException> {
            service.recordInstallment(principal, 3L, 11L, TreatmentPlanPayment.PaymentMethod.CASH, null)
        }
        assertEquals(400, e.statusCode.value())
        assertEquals("Already paid", e.reason)
        assertEquals(1, calls(financeService, "recordPaymentAndSync"))
    }

    @Test
    fun `an instalment with a negative amount is refused`() {
        item.amountMinor = -1
        val e = assertThrows<ResponseStatusException> {
            service.recordInstallment(principal, 3L, 11L, TreatmentPlanPayment.PaymentMethod.CASH, null)
        }
        assertEquals(400, e.statusCode.value())
        assertNothingWritten()
        assertEquals(0, calls(installmentService, "markInstallmentPaid"))
    }

    @Test
    fun `a cancelled instalment cannot be paid`() {
        item.status = InstallmentItem.Status.CANCELLED
        val e = assertThrows<ResponseStatusException> {
            service.recordInstallment(principal, 3L, 11L, TreatmentPlanPayment.PaymentMethod.CASH, null)
        }
        assertEquals(400, e.statusCode.value())
        assertNothingWritten()
    }

    @Test
    fun `an instalment that already has a payment is refused whatever its status says`() {
        `when`(paymentsRepo.existsByInstallmentItemId(11L)).thenReturn(true)
        val e = assertThrows<ResponseStatusException> {
            service.recordInstallment(principal, 3L, 11L, TreatmentPlanPayment.PaymentMethod.CASH, null)
        }
        assertEquals(400, e.statusCode.value())
        assertEquals("Already paid", e.reason)
        assertNothingWritten()
        assertEquals(0, calls(installmentService, "markInstallmentPaid"))
    }

    @Test
    fun `a unique violation on the instalment index reads already paid`() {
        recordFailure = DataIntegrityViolationException("duplicate key value violates unique constraint \"ux_tpp_installment_item\"")
        val e = assertThrows<ResponseStatusException> {
            service.recordInstallment(principal, 3L, 11L, TreatmentPlanPayment.PaymentMethod.CASH, null)
        }
        assertEquals(400, e.statusCode.value())
        assertEquals("Already paid", e.reason)
        assertEquals(0, calls(installmentService, "markInstallmentPaid"))
        assertEquals(0, calls(auditService, "record"))

        val other = DataIntegrityViolationException("violates foreign key constraint")
        recordFailure = other
        assertSame(other, assertThrows<DataIntegrityViolationException> {
            service.recordInstallment(principal, 3L, 11L, TreatmentPlanPayment.PaymentMethod.CASH, null)
        })
    }

    @Test
    fun `a settlement is checked with the confirm rule and audited with its details`() {
        val settlement = TreatmentPlanFinanceService.SettlementDetails(
            reference = "R-7", serviceId = 4L, serviceTitle = "Consultation", expectedAmountMinor = 90_000,
        )
        service.record(
            DeskPaymentCommand(
                principal, DeskPaymentAccess.CONFIRM_ROUTE, 1L, 100_000, "UZS", TreatmentPlanPayment.PaymentMethod.CASH, null,
                linkedAppointment = visit, settlement = settlement,
            ),
        )
        assertEquals(1, calls(financeAccess, "assertCanConfirmPayments"))
        assertEquals(0, calls(financeAccess, "assertCanManagePatientFinance"))
        assertEquals(0, calls(clinicAccess, "assertPatientVisible"))
        assertSame(settlement, mockingDetails(financeService).invocations.single { it.method.name == "recordPaymentAndSync" }.arguments[9])
        val details = auditDetails()
        assertEquals(90_000L, details["expectedAmountMinor"])
        assertEquals(true, details["referenceGiven"])
        assertEquals(42L, details["paymentNumber"])
        assertEquals(8L, details["appointmentId"])
    }
}
