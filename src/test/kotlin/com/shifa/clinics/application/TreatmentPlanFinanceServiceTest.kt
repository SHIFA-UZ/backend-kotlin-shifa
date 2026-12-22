package com.shifa.clinics.application

import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.FinancialRecordRepository
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.clinics.infrastructure.TreatmentPlanRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock

class TreatmentPlanFinanceServiceTest {

    private val plans = mock(TreatmentPlanRepository::class.java)
    private val linesRepo = mock(TreatmentPlanLineRepository::class.java)
    private val paymentsRepo = mock(TreatmentPlanPaymentRepository::class.java)
    private val financialRecords = mock(FinancialRecordRepository::class.java)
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
}
