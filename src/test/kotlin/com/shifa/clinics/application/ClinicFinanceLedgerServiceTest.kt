package com.shifa.clinics.application

import com.shifa.appointments.domain.Appointment
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.doctors.application.DoctorRevenueShareService
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.patients.domain.PatientProfile
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify


class ClinicFinanceLedgerServiceTest {

    private val linesRepo = mock(TreatmentPlanLineRepository::class.java)
    private val paymentsRepo = mock(TreatmentPlanPaymentRepository::class.java)
    private val service = ClinicFinanceLedgerService(linesRepo, paymentsRepo)

    private fun stubPlanTotals(vararg planLines: Pair<Long, TreatmentPlanLine>) {
        for ((planId, line) in planLines) {
            `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(planId)).thenReturn(listOf(line))
        }
    }

    private fun stubBatchPayments(paymentsByPlan: Map<Long, List<TreatmentPlanPayment>>) {
        val allPayments = paymentsByPlan.values.flatten()
        `when`(paymentsRepo.findByPlanIdsOrderByRecordedAtAsc(anyCollection())).thenReturn(allPayments)
    }

    private fun mockPayment(
        planId: Long,
        amountMinor: Long,
        linkedAppt: Appointment? = null,
        settlement: Boolean = false,
    ): TreatmentPlanPayment {
        val plan = mock(TreatmentPlan::class.java)
        `when`(plan.id).thenReturn(planId)
        val payment = mock(TreatmentPlanPayment::class.java)
        `when`(payment.plan).thenReturn(plan)
        `when`(payment.amountMinor).thenReturn(amountMinor)
        `when`(payment.linkedAppointment).thenReturn(linkedAppt)
        if (settlement) `when`(payment.kind).thenReturn(TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT)
        return payment
    }

    private fun mockLine(
        apptId: Long,
        planId: Long,
        doctorId: Long,
        amountMinor: Long,
        startAt: Instant,
    ): TreatmentPlanLine {
        val doctor = mock(DoctorProfile::class.java)
        `when`(doctor.id).thenReturn(doctorId)
        val patient = mock(PatientProfile::class.java)
        `when`(patient.id).thenReturn(1L)
        val appt = mock(Appointment::class.java)
        `when`(appt.id).thenReturn(apptId)
        `when`(appt.doctor).thenReturn(doctor)
        `when`(appt.patient).thenReturn(patient)
        `when`(appt.startAt).thenReturn(startAt)
        val plan = mock(TreatmentPlan::class.java)
        `when`(plan.id).thenReturn(planId)
        val line = mock(TreatmentPlanLine::class.java)
        `when`(line.linkedAppointment).thenReturn(appt)
        `when`(line.plan).thenReturn(plan)
        `when`(line.assignedDoctor).thenReturn(null)
        `when`(line.unitPriceMinor).thenReturn(amountMinor)
        `when`(line.quantity).thenReturn(1)
        `when`(line.discountMinor).thenReturn(0L)
        return line
    }

    @Test
    fun `planSimplePaymentStatus maps totals to UI labels`() {
        assertEquals("NONE", service.planSimplePaymentStatus(0L, 0L))
        assertEquals("UNPAID", service.planSimplePaymentStatus(10_000L, 0L))
        assertEquals("PARTIAL", service.planSimplePaymentStatus(10_000L, 3_000L))
        assertEquals("PAID", service.planSimplePaymentStatus(10_000L, 10_000L))
    }

    @Test
    fun `visitPaymentStatus allocates plan payments proportionally`() {
        assertEquals("NONE", service.visitPaymentStatus(0L, 5_000L, 10_000L))
        assertEquals("UNPAID", service.visitPaymentStatus(4_000L, 0L, 10_000L))
        assertEquals("PARTIAL", service.visitPaymentStatus(4_000L, 5_000L, 10_000L))
        assertEquals("PAID", service.visitPaymentStatus(4_000L, 10_000L, 10_000L))
    }

    @Test
    fun `appointment explicit attributed payment applies only to that visit`() {
        val allocations = listOf(4_000L to 101L)
        assertEquals(
            4_000L,
            service.appointmentAttributedPaidMinorFromAllocations(101L, 4_000L, 8_000L, allocations),
        )
        assertEquals(
            0L,
            service.appointmentAttributedPaidMinorFromAllocations(100L, 4_000L, 8_000L, allocations),
        )
    }

    @Test
    fun `appointment pooled unallocated payment splits proportionally`() {
        val allocations = listOf<Pair<Long, Long?>>(8_000L to null)
        assertEquals(
            4_000L,
            service.appointmentAttributedPaidMinorFromAllocations(100L, 4_000L, 8_000L, allocations),
        )
        assertEquals(
            4_000L,
            service.appointmentAttributedPaidMinorFromAllocations(200L, 4_000L, 8_000L, allocations),
        )
    }

    @Test
    fun `appointmentCollectedMinor caps at visit total when plan denominator is too small`() {
        val payment = mock(TreatmentPlanPayment::class.java)
        `when`(payment.amountMinor).thenReturn(8_000L)
        `when`(payment.linkedAppointment).thenReturn(null)
        // Wrong cached plan total of 1 would allocate 8k * 4k / 1 — cap keeps visit at 4k.
        assertEquals(
            4_000L,
            service.appointmentCollectedMinor(100L, 4_000L, 1L, listOf(payment)),
        )
    }

    @Test
    fun `appointmentCollectedMinor uses live plan total for proportional split`() {
        val payment = mock(TreatmentPlanPayment::class.java)
        `when`(payment.amountMinor).thenReturn(8_000L)
        `when`(payment.linkedAppointment).thenReturn(null)
        assertEquals(
            4_000L,
            service.appointmentCollectedMinor(100L, 4_000L, 8_000L, listOf(payment)),
        )
    }

    @Test
    fun `doctor earnings all-time includes every billable visit in ledger scope`() {
        val may = Instant.parse("2026-05-30T10:00:00Z")
        val june = Instant.parse("2026-06-01T10:00:00Z")
        val lineMay = mockLine(101L, 1L, 16L, 202_400L, may)
        val lineJune = mockLine(102L, 2L, 16L, 763_000L, june)
        `when`(
            linesRepo.findAllLinesForClinicLedger(1L),
        ).thenReturn(listOf(lineMay, lineJune))
        stubPlanTotals(1L to lineMay, 2L to lineJune)
        stubBatchPayments(mapOf(1L to emptyList(), 2L to emptyList()))

        val earnings = service.doctorEarnings(1L, null, null, null)
        assertEquals(1, earnings.size)
        assertEquals(16L, earnings[0].doctorProfileId)
        assertEquals(2, earnings[0].visitCount)
        assertEquals(965_400L, earnings[0].grossMinor)
        verify(paymentsRepo, times(1)).findByPlanIdsOrderByRecordedAtAsc(anyCollection())
        verify(paymentsRepo, never()).findByPlan_IdOrderByRecordedAtAsc(1L)
    }

    @Test
    fun `doctor earnings month filter limits by appointment startAt`() {
        val may = Instant.parse("2026-05-30T10:00:00Z")
        val june = Instant.parse("2026-06-01T10:00:00Z")
        val monthStart = Instant.parse("2026-06-01T00:00:00Z")
        val monthEnd = Instant.parse("2026-07-01T00:00:00Z")
        val lineMay = mockLine(101L, 1L, 16L, 202_400L, may)
        val lineJune = mockLine(102L, 2L, 16L, 763_000L, june)
        `when`(linesRepo.findLinesForClinicLedgerInRange(1L, monthStart, monthEnd))
            .thenReturn(listOf(lineJune))
        stubPlanTotals(2L to lineJune)
        stubBatchPayments(mapOf(2L to emptyList()))

        val earnings = service.doctorEarnings(1L, monthStart, monthEnd, null)
        assertEquals(1, earnings[0].visitCount)
        assertEquals(763_000L, earnings[0].grossMinor)

        val visits = service.visitFinanceTotals(1L, monthStart, monthEnd, null)
        assertEquals(1, visits.size)
        assertEquals(102L, visits[0].appointmentId)
        assertEquals(763_000L, visits.sumOf { it.grossMinor })
    }

    @Test
    fun `doctor earnings reconcile with visit finance totals`() {
        val may = Instant.parse("2026-05-30T10:00:00Z")
        val june = Instant.parse("2026-06-01T10:00:00Z")
        val lineMay = mockLine(101L, 1L, 16L, 202_400L, may)
        val lineJune = mockLine(102L, 2L, 16L, 763_000L, june)
        val juneAppt = lineJune.linkedAppointment!!
        val paid = mockPayment(2L, 763_000L, juneAppt)
        `when`(
            linesRepo.findAllLinesForClinicLedger(1L),
        ).thenReturn(listOf(lineMay, lineJune))
        stubPlanTotals(1L to lineMay, 2L to lineJune)
        stubBatchPayments(mapOf(1L to emptyList(), 2L to listOf(paid)))

        assertTrue(service.doctorEarningsReconcileWithVisitTotals(1L, null, null, null))
        val visits = service.visitFinanceTotals(1L, null, null, null)
        assertEquals(965_400L, visits.sumOf { it.grossMinor })
        assertEquals(763_000L, visits.sumOf { it.collectedMinor })
        val earnings = service.doctorEarnings(1L, null, null, null)
        assertEquals(965_400L, earnings.sumOf { it.grossMinor })
        assertEquals(763_000L, earnings.sumOf { it.collectedMinor })
    }

    @Test
    fun `month scoped dashboard metrics aggregate visit totals`() {
        val june = Instant.parse("2026-06-01T10:00:00Z")
        val monthStart = Instant.parse("2026-06-01T00:00:00Z")
        val monthEnd = Instant.parse("2026-07-01T00:00:00Z")
        val lineJune = mockLine(102L, 2L, 16L, 763_000L, june)
        val juneAppt = lineJune.linkedAppointment!!
        val paid = mockPayment(2L, 500_000L, juneAppt)
        `when`(linesRepo.findLinesForClinicLedgerInRange(1L, monthStart, monthEnd))
            .thenReturn(listOf(lineJune))
        stubPlanTotals(2L to lineJune)
        stubBatchPayments(mapOf(2L to listOf(paid)))

        val metrics = service.monthScopedDashboardMetrics(1L, monthStart, monthEnd, null)
        assertEquals(500_000L, metrics.totalRevenueMinor)
        assertEquals(763_000L, metrics.totalExpectedMinor)
        assertEquals(263_000L, metrics.outstandingMinor)
    }

    @Test
    fun `visit ledger finance matches visit finance totals for same lines`() {
        val june = Instant.parse("2026-06-01T10:00:00Z")
        val monthStart = Instant.parse("2026-06-01T00:00:00Z")
        val monthEnd = Instant.parse("2026-07-01T00:00:00Z")
        val lineJune = mockLine(102L, 2L, 16L, 763_000L, june)
        val juneAppt = lineJune.linkedAppointment!!
        val paid = mockPayment(2L, 763_000L, juneAppt)
        stubPlanTotals(2L to lineJune)
        `when`(linesRepo.findLinesForClinicLedgerInRange(1L, monthStart, monthEnd))
            .thenReturn(listOf(lineJune))
        stubBatchPayments(mapOf(2L to listOf(paid)))

        val ledgerFinance = service.visitLedgerFinance(102L, listOf(lineJune), mapOf(2L to listOf(paid)))
        val visitTotal = service.visitFinanceTotals(1L, monthStart, monthEnd, null).single()

        assertEquals(visitTotal.grossMinor, ledgerFinance.visitTotalMinor)
        assertEquals(visitTotal.collectedMinor, ledgerFinance.visitCollectedMinor)
        assertEquals("PAID", ledgerFinance.paymentStatus)
    }

    @Test
    fun `applySplits leaves rows without configured percent unchanged`() {
        val earnings = listOf(
            ClinicFinanceLedgerService.DoctorEarningAgg(
                doctorProfileId = 16L,
                visitCount = 1,
                grossMinor = 763_000L,
                collectedMinor = 500_000L,
                outstandingMinor = 263_000L,
            ),
        )
        val revenueShareService = DoctorRevenueShareService(
            mock(com.shifa.clinics.application.Clinics::class.java),
            mock(com.shifa.clinics.application.ClinicMemberships::class.java),
            mock(com.shifa.doctors.infrastructure.DoctorProfileRepository::class.java),
        )
        val out = revenueShareService.applySplits(earnings, emptyMap())
        assertNull(out[0].revenueSharePercent)
        assertNull(out[0].doctorShareGrossMinor)
    }

    @Test
    fun `applySplits reconciles gross and collected shares with totals`() {
        val earnings = listOf(
            ClinicFinanceLedgerService.DoctorEarningAgg(
                doctorProfileId = 16L,
                visitCount = 1,
                grossMinor = 1_000L,
                collectedMinor = 750L,
                outstandingMinor = 250L,
            ),
        )
        val revenueShareService = DoctorRevenueShareService(
            mock(com.shifa.clinics.application.Clinics::class.java),
            mock(com.shifa.clinics.application.ClinicMemberships::class.java),
            mock(com.shifa.doctors.infrastructure.DoctorProfileRepository::class.java),
        )
        val split = revenueShareService.applySplits(earnings, mapOf(16L to 40)).single()
        assertEquals(400L, split.doctorShareGrossMinor)
        assertEquals(600L, split.clinicShareGrossMinor)
        assertEquals(300L, split.doctorShareCollectedMinor)
        assertEquals(450L, split.clinicShareCollectedMinor)
    }

    // --- Settlements (a confirmed pay-in-clinic visit: one settlement line and one settlement payment) ---

    private fun visit(id: Long, doctorId: Long = 16L): Appointment {
        val doctor = mock(DoctorProfile::class.java)
        `when`(doctor.id).thenReturn(doctorId)
        val patient = mock(PatientProfile::class.java)
        `when`(patient.id).thenReturn(1L)
        val appt = mock(Appointment::class.java)
        `when`(appt.id).thenReturn(id)
        `when`(appt.doctor).thenReturn(doctor)
        `when`(appt.patient).thenReturn(patient)
        return appt
    }

    private fun plan(id: Long): TreatmentPlan = mock(TreatmentPlan::class.java).also { `when`(it.id).thenReturn(id) }

    private fun line(
        appt: Appointment,
        plan: TreatmentPlan,
        amountMinor: Long,
        settlement: Boolean = false,
        currency: String = "UZS",
        assignedDoctorId: Long? = null,
    ): TreatmentPlanLine {
        val line = mock(TreatmentPlanLine::class.java)
        `when`(line.linkedAppointment).thenReturn(appt)
        `when`(line.plan).thenReturn(plan)
        `when`(line.unitPriceMinor).thenReturn(amountMinor)
        `when`(line.quantity).thenReturn(1)
        `when`(line.discountMinor).thenReturn(0L)
        `when`(line.currency).thenReturn(currency)
        if (settlement) `when`(line.origin).thenReturn(TreatmentPlanLine.ORIGIN_APPOINTMENT_SETTLEMENT)
        assignedDoctorId?.let { id ->
            val doctor = mock(DoctorProfile::class.java)
            `when`(doctor.id).thenReturn(id)
            `when`(line.assignedDoctor).thenReturn(doctor)
        }
        return line
    }

    /** Stubs the plan's lines and payments for both the single-plan and the bulk loaders. */
    private fun stubPlan(plan: TreatmentPlan, lines: List<TreatmentPlanLine>, payments: List<TreatmentPlanPayment>) {
        `when`(linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(plan.id)).thenReturn(lines)
        `when`(paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(plan.id)).thenReturn(payments)
    }

    /** The bulk loader answers only the payments of the plans it was asked for. */
    private fun stubBulkPayments(payments: List<TreatmentPlanPayment>) {
        `when`(paymentsRepo.findByPlanIdsOrderByRecordedAtAsc(anyCollection())).thenAnswer { inv ->
            val planIds = inv.getArgument<Collection<Long>>(0)
            payments.filter { it.plan.id in planIds }
        }
    }

    private fun stubLedger(lines: List<TreatmentPlanLine>, payments: List<TreatmentPlanPayment>) {
        `when`(linesRepo.findAllLinesForClinicLedger(1L)).thenReturn(lines)
        stubBulkPayments(payments)
    }

    @Test
    fun `a settlement adds its amount to the visit's total and collected`() {
        val p = plan(1L)
        val s = visit(201L)
        val settled = line(s, p, 100L, settlement = true)
        stubPlan(p, listOf(settled), listOf(mockPayment(p.id, 100L, s, settlement = true)))

        val finance = service.visitLedgerFinance(201L, listOf(settled))

        assertEquals(100L, finance.visitTotalMinor)
        assertEquals(100L, finance.visitCollectedMinor)
        assertEquals("PAID", finance.paymentStatus)
    }

    @Test
    fun `a settlement does not change another visit's share of unlinked payments`() {
        val p = plan(1L)
        val v1 = visit(101L)
        val s = visit(201L)
        val charge = line(v1, p, 100L)
        val unlinked = mockPayment(p.id, 100L)
        stubPlan(p, listOf(charge), listOf(unlinked))
        assertEquals(100L, service.visitLedgerFinance(101L, listOf(charge)).visitCollectedMinor)

        val settled = line(s, p, 100L, settlement = true)
        stubPlan(p, listOf(charge, settled), listOf(unlinked, mockPayment(p.id, 100L, s, settlement = true)))

        assertEquals(100L, service.visitLedgerFinance(101L, listOf(charge)).visitCollectedMinor)
        assertEquals(100L, service.visitLedgerFinance(201L, listOf(settled)).visitCollectedMinor)
    }

    @Test
    fun `a settlement and an unpaid charge on the same visit`() {
        val p = plan(1L)
        val s = visit(201L)
        val lines = listOf(line(s, p, 100L, settlement = true), line(s, p, 50L))
        stubPlan(p, lines, listOf(mockPayment(p.id, 100L, s, settlement = true)))

        val finance = service.visitLedgerFinance(201L, lines)

        assertEquals(150L, finance.visitTotalMinor)
        assertEquals(100L, finance.visitCollectedMinor)
        assertEquals("PARTIAL", finance.paymentStatus)
    }

    @Test
    fun `a settlement and a charge paid by a linked payment`() {
        val p = plan(1L)
        val s = visit(201L)
        val lines = listOf(line(s, p, 100L, settlement = true), line(s, p, 50L))
        stubPlan(p, lines, listOf(mockPayment(p.id, 100L, s, settlement = true), mockPayment(p.id, 50L, s)))

        val finance = service.visitLedgerFinance(201L, lines)

        assertEquals(150L, finance.visitTotalMinor)
        assertEquals(150L, finance.visitCollectedMinor)
        assertEquals("PAID", finance.paymentStatus)
    }

    @Test
    fun `unlinked payments are split over ordinary lines only`() {
        val p = plan(1L)
        val s = visit(201L)
        val v2 = visit(102L)
        val settled = line(s, p, 100L, settlement = true)
        val charge = line(v2, p, 100L)
        val payments = listOf(mockPayment(p.id, 100L, s, settlement = true), mockPayment(p.id, 100L))
        stubPlan(p, listOf(settled, charge), payments)
        stubLedger(listOf(settled, charge), payments)

        assertEquals(100L, service.visitLedgerFinance(102L, listOf(charge)).visitCollectedMinor)
        val visits = service.visitFinanceTotals(1L, null, null, null).associateBy { it.appointmentId }
        assertEquals(100L, visits.getValue(102L).collectedMinor)
        assertEquals(100L, visits.getValue(201L).collectedMinor)
    }

    @Test
    fun `a settlement in another plan than the visit's charges is still counted`() {
        val a = plan(1L)
        val b = plan(2L)
        val s = visit(201L)
        val charge = line(s, a, 50L)
        val settled = line(s, b, 100L, settlement = true)
        val settlementPayment = mockPayment(b.id, 100L, s, settlement = true)
        stubPlan(a, listOf(charge), emptyList())
        stubPlan(b, listOf(settled), listOf(settlementPayment))
        stubLedger(listOf(charge, settled), listOf(settlementPayment))

        val finance = service.visitLedgerFinance(201L, listOf(charge, settled))
        assertEquals(150L, finance.visitTotalMinor)
        assertEquals(100L, finance.visitCollectedMinor)
        val total = service.visitFinanceTotals(1L, null, null, null).single()
        assertEquals(150L, total.grossMinor)
        assertEquals(100L, total.collectedMinor)
    }

    @Test
    fun `a visit's figures leave out lines in another currency`() {
        val uzs = plan(1L)
        val usd = plan(2L)
        val s = visit(201L)
        val charge = line(s, uzs, 100L)
        val settledUsd = line(s, usd, 10L, settlement = true, currency = "USD")
        stubPlan(uzs, listOf(charge), emptyList())
        stubPlan(usd, listOf(settledUsd), listOf(mockPayment(usd.id, 10L, s, settlement = true)))

        val mixed = service.visitLedgerFinance(201L, listOf(charge, settledUsd))
        assertEquals(100L, mixed.visitTotalMinor)
        assertEquals(0L, mixed.visitCollectedMinor)

        val settledUzs = line(s, uzs, 10L, settlement = true)
        stubPlan(uzs, listOf(charge, settledUzs), listOf(mockPayment(uzs.id, 10L, s, settlement = true)))
        val same = service.visitLedgerFinance(201L, listOf(charge, settledUzs))
        assertEquals(110L, same.visitTotalMinor)
        assertEquals(10L, same.visitCollectedMinor)
    }

    @Test
    fun `month metrics count the settlement once`() {
        val from = Instant.parse("2026-06-01T00:00:00Z")
        val to = Instant.parse("2026-07-01T00:00:00Z")
        val p = plan(1L)
        val v1 = visit(101L)
        val s = visit(201L)
        val charge = line(v1, p, 100L)
        val settled = line(s, p, 100L, settlement = true)
        val payments = listOf(mockPayment(p.id, 100L), mockPayment(p.id, 100L, s, settlement = true))
        stubPlan(p, listOf(charge, settled), payments)
        `when`(linesRepo.findLinesForClinicLedgerInRange(1L, from, to)).thenReturn(listOf(charge, settled))
        stubBulkPayments(payments)

        val metrics = service.monthScopedDashboardMetrics(1L, from, to, null)

        assertEquals(200L, metrics.totalRevenueMinor)
        assertEquals(200L, metrics.totalExpectedMinor)
        assertEquals(0L, metrics.outstandingMinor)
    }

    @Test
    fun `earnings give the whole settlement to its own line`() {
        val p = plan(1L)
        val s = visit(201L, doctorId = 16L)
        val settled = line(s, p, 100L, settlement = true)
        val payments = listOf(mockPayment(p.id, 100L, s, settlement = true))
        val sameDoctor = listOf(settled, line(s, p, 50L))
        stubPlan(p, sameDoctor, payments)
        stubLedger(sameDoctor, payments)
        assertEquals(100L, service.doctorEarnings(1L, null, null, null).single().collectedMinor)

        val twoDoctors = listOf(settled, line(s, p, 50L, assignedDoctorId = 17L))
        stubPlan(p, twoDoctors, payments)
        stubLedger(twoDoctors, payments)
        val byDoctor = service.doctorEarnings(1L, null, null, null).associateBy { it.doctorProfileId }
        assertEquals(100L, byDoctor.getValue(16L).collectedMinor)
        assertEquals(0L, byDoctor.getValue(17L).collectedMinor)
        assertEquals(50L, byDoctor.getValue(17L).grossMinor)
    }

    @Test
    fun `earnings give a large settlement in full without overflow`() {
        val p = plan(1L)
        val s = visit(201L)
        val big = 3_100_000_000L
        val lines = listOf(line(s, p, big, settlement = true))
        val payments = listOf(mockPayment(p.id, big, s, settlement = true))
        stubPlan(p, lines, payments)
        stubLedger(lines, payments)

        assertEquals(big, service.doctorEarnings(1L, null, null, null).single().collectedMinor)
    }

    @Test
    fun `earnings still reconcile with visit totals`() {
        val p = plan(1L)
        val s = visit(201L)
        val lines = listOf(line(s, p, 100L, settlement = true), line(s, p, 50L, assignedDoctorId = 17L))
        val payments = listOf(mockPayment(p.id, 100L, s, settlement = true))
        stubPlan(p, lines, payments)
        stubLedger(lines, payments)

        assertTrue(service.doctorEarningsReconcileWithVisitTotals(1L, null, null, null))
    }
}
