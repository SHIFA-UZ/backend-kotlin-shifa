package com.shifa.clinics.application

import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.User
import com.shifa.clinics.domain.Clinic
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.FinancialRecordRepository
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.clinics.infrastructure.TreatmentPlanRepository
import com.shifa.patients.domain.PatientProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.`when`
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import java.util.Optional

class TreatmentPlanFinanceServiceTest {

    /** `save` answers with the row it was given, as the real repositories do. */
    private fun <T> savingMock(type: Class<T>): T =
        mock(type) { inv -> if (inv.method.name == "save") inv.arguments[0] else RETURNS_DEFAULTS.answer(inv) }

    private val plans = savingMock(TreatmentPlanRepository::class.java)
    private val linesRepo = mock(TreatmentPlanLineRepository::class.java)
    private val paymentsRepo = savingMock(TreatmentPlanPaymentRepository::class.java)
    private val financialRecords = savingMock(FinancialRecordRepository::class.java)
    private val service = TreatmentPlanFinanceService(plans, linesRepo, paymentsRepo, financialRecords)

    @Test
    fun `planLiveTotals sums lines and payments`() {
        val line1 = mock(TreatmentPlanLine::class.java)
        `when`(line1.unitPriceMinor).thenReturn(500_000L)
        `when`(line1.quantity).thenReturn(1)
        `when`(line1.discountMinor).thenReturn(0L)
        `when`(line1.currency).thenReturn("UZS")

        val line2 = mock(TreatmentPlanLine::class.java)
        `when`(line2.unitPriceMinor).thenReturn(263_000L)
        `when`(line2.quantity).thenReturn(1)
        `when`(line2.discountMinor).thenReturn(0L)
        `when`(line2.currency).thenReturn("UZS")

        `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(42L)).thenReturn(listOf(line1, line2))

        val payment = mock(TreatmentPlanPayment::class.java)
        `when`(payment.amountMinor).thenReturn(763_000L)
        `when`(paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(42L)).thenReturn(listOf(payment))

        val totals = service.planLiveTotals(42L)

        assertEquals(763_000L, totals.estimatedMinor)
        assertEquals(763_000L, totals.paidMinor)
        assertEquals(0L, totals.remainingMinor)
        assertEquals("UZS", totals.currency)
    }

    @Test
    fun `planLiveTotals reflects partial initial payment`() {
        val line = mock(TreatmentPlanLine::class.java)
        `when`(line.unitPriceMinor).thenReturn(1_000_000L)
        `when`(line.quantity).thenReturn(1)
        `when`(line.discountMinor).thenReturn(0L)
        `when`(line.currency).thenReturn("UZS")

        `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(7L)).thenReturn(listOf(line))

        val initial = mock(TreatmentPlanPayment::class.java)
        `when`(initial.amountMinor).thenReturn(200_000L)
        `when`(paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(7L)).thenReturn(listOf(initial))

        val totals = service.planLiveTotals(7L)

        assertEquals(1_000_000L, totals.estimatedMinor)
        assertEquals(200_000L, totals.paidMinor)
        assertEquals(800_000L, totals.remainingMinor)
        assertEquals("UZS", totals.currency)
    }

    private fun line(priceMinor: Long, currency: String): TreatmentPlanLine = mock(TreatmentPlanLine::class.java).also {
        `when`(it.unitPriceMinor).thenReturn(priceMinor)
        `when`(it.quantity).thenReturn(1)
        `when`(it.discountMinor).thenReturn(0L)
        `when`(it.currency).thenReturn(currency)
    }

    private fun payment(currency: String): TreatmentPlanPayment =
        mock(TreatmentPlanPayment::class.java).also { `when`(it.currency).thenReturn(currency) }

    @Test
    fun `a zero-price placeholder line does not set the plan's currency`() {
        val placeholder = line(0, "UZS") // stubbed before use: Mockito forbids stubbing inside thenReturn
        val priced = line(100, "USD")
        val usdPayment = payment("USD")
        `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(1L)).thenReturn(listOf(placeholder, priced))
        assertEquals("USD", service.planCurrency(1L))

        `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(2L)).thenReturn(listOf(placeholder))
        `when`(paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(2L)).thenReturn(listOf(usdPayment))
        assertEquals("USD", service.planCurrency(2L))

        `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(3L)).thenReturn(listOf(placeholder))
        `when`(paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(3L)).thenReturn(emptyList())
        assertNull(service.planCurrency(3L))
    }

    private val plan = TreatmentPlan(id = 42L, clinic = Clinic(id = 3L, name = "Clinic"), patient = PatientProfile(id = 7L, fullName = "P"))

    private fun stubPlan() {
        `when`(plans.findByIdForUpdate(42L)).thenReturn(Optional.of(plan))
        `when`(plans.findById(42L)).thenReturn(Optional.of(plan))
    }

    private fun savedPayment(): TreatmentPlanPayment =
        mockingDetails(paymentsRepo).invocations.first { it.method.name == "save" }.arguments[0] as TreatmentPlanPayment

    private val visit = Appointment(
        id = 8L, doctor = DoctorProfile(user = User(id = 1L, passwordHash = "x"), firstName = "D", lastName = "D"), patient = plan.patient,
        startAt = java.time.Instant.EPOCH, endAt = java.time.Instant.EPOCH.plusSeconds(60), location = "Clinic",
    )

    private fun record(
        onlinePaymentId: Long? = null,
        settlement: TreatmentPlanFinanceService.SettlementDetails? = null,
        itemId: Long? = null,
        appointment: Appointment? = settlement?.let { visit },
    ) = service.recordPaymentAndSync(
        42L, 50_000, "UZS", TreatmentPlanPayment.PaymentMethod.CASH, null, null,
        linkedAppointment = appointment, onlinePaymentId = onlinePaymentId, settlement = settlement, installmentItemId = itemId,
    )

    @Test
    fun `the application sets no payment number`() {
        stubPlan()
        record()
        assertNull(savedPayment().paymentNumber)
        assertTrue(TreatmentPlanPaymentRepository::class.java.methods.none { it.name.contains("PaymentNumber") && !it.name.startsWith("find") })
    }

    @Test
    fun `an instalment collection carries the item id`() {
        stubPlan()
        record(itemId = 11L)
        assertEquals(11L, savedPayment().installmentItemId)
        clearInvocations(paymentsRepo)
        record()
        assertNull(savedPayment().installmentItemId)
    }

    @Test
    fun `settlement details mark the row as an appointment settlement`() {
        stubPlan()
        record(settlement = TreatmentPlanFinanceService.SettlementDetails("R-1", 5L, "C".repeat(200), 60_000))
        val row = savedPayment()
        assertEquals(TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT, row.kind)
        assertSame(visit, row.linkedAppointment)
        assertEquals("R-1", row.reference)
        assertEquals(5L, row.serviceId)
        assertEquals("C".repeat(160), row.serviceTitle) // the column holds 160; catalogue titles may be longer
        assertEquals(60_000L, row.expectedAmountMinor)
        clearInvocations(paymentsRepo)
        record()
        assertNull(savedPayment().kind)

        clearInvocations(paymentsRepo)
        assertThrows<IllegalArgumentException> {
            record(settlement = TreatmentPlanFinanceService.SettlementDetails(null, null, null, null), appointment = null)
        }
        assertTrue(mockingDetails(paymentsRepo).invocations.none { it.method.name == "save" })
    }

    @Test
    fun `the plan is locked before the online payment check`() {
        stubPlan()
        record(onlinePaymentId = 9L)
        inOrder(plans, paymentsRepo).apply {
            verify(plans).findByIdForUpdate(42L)
            verify(paymentsRepo).findByOnlinePaymentId(9L)
        }
    }

    @Test
    fun `a second delivery of one online payment returns the first row`() {
        stubPlan()
        val first = TreatmentPlanPayment(id = 1L, plan = plan, amountMinor = 50_000, method = TreatmentPlanPayment.PaymentMethod.CLICK, onlinePaymentId = 9L)
        `when`(paymentsRepo.findByOnlinePaymentId(9L)).thenReturn(first)
        assertSame(first, record(onlinePaymentId = 9L))
        assertTrue(mockingDetails(paymentsRepo).invocations.none { it.method.name == "save" })
    }

    @Test
    fun `a gateway payment above the balance is still written`() {
        stubPlan()
        val paidLine = line(10_000, "UZS")
        val earlier = TreatmentPlanPayment(id = 2L, plan = plan, amountMinor = 10_000, method = TreatmentPlanPayment.PaymentMethod.CASH)
        `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(42L)).thenReturn(listOf(paidLine))
        `when`(paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(42L)).thenReturn(listOf(earlier)) // remaining 0
        record(onlinePaymentId = 9L)
        assertEquals(9L, savedPayment().onlinePaymentId)
        assertEquals(50_000L, savedPayment().amountMinor)
    }

    @Test
    fun `an invoice generated after a confirm leaves the settled service out`() {
        val plan = TreatmentPlan(id = 5L, clinic = Clinic(id = 1L, name = "C"), patient = PatientProfile(id = 10L, fullName = "P"))
        `when`(plans.findById(5L)).thenReturn(Optional.of(plan))
        val settled = TreatmentPlanLine(
            plan = plan,
            title = "Consultation",
            unitPriceMinor = 100L,
            status = TreatmentPlanLine.LineStatus.COMPLETED,
            origin = TreatmentPlanLine.ORIGIN_APPOINTMENT_SETTLEMENT,
        )
        val charge = TreatmentPlanLine(plan = plan, title = "X-ray", unitPriceMinor = 50L)
        `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(5L)).thenReturn(listOf(settled, charge))

        val record = service.generateFinancialRecord(5L, com.shifa.clinics.domain.FinancialRecord.RecordType.INVOICE, null)

        assertEquals(50L, record.totalMinor)
        assertEquals(50L, record.remainingMinor)
    }
}
