package com.shifa.clinics.application

import com.shifa.appointments.domain.Appointment
import com.shifa.clinics.domain.FinancialRecord
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.auth.domain.User
import com.shifa.clinics.infrastructure.FinancialRecordRepository
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.clinics.infrastructure.TreatmentPlanRepository
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDate
import java.time.OffsetDateTime

@Service
class TreatmentPlanFinanceService(
    private val plans: TreatmentPlanRepository,
    private val linesRepo: TreatmentPlanLineRepository,
    private val paymentsRepo: TreatmentPlanPaymentRepository,
    private val financialRecords: FinancialRecordRepository,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** What a settlement (a confirmed pay-in-clinic visit) adds to its desk-ledger row. */
    data class SettlementDetails(
        val reference: String?,
        val serviceId: Long?,
        val serviceTitle: String?,
        val expectedAmountMinor: Long?,
    )

    private companion object {
        const val SERVICE_TITLE_MAX = 160
    }

    data class PlanLiveTotals(
        val estimatedMinor: Long,
        val paidMinor: Long,
        val remainingMinor: Long,
        val currency: String,
    )

    private fun lineTotal(line: com.shifa.clinics.domain.TreatmentPlanLine): Long =
        (line.unitPriceMinor * line.quantity - line.discountMinor).coerceAtLeast(0)

    /**
     * Live totals from lines + payments (same formula as treatment-plan summaries). With [currency] only the lines and
     * payments in that currency count (the desk recorder's cap); without it every row counts, as the old readers expect.
     */
    @Transactional(readOnly = true)
    fun planLiveTotals(planId: Long, currency: String? = null): PlanLiveTotals {
        fun <T> List<T>.inCurrency(of: (T) -> String) =
            if (currency == null) this else filter { of(it).trim().equals(currency, ignoreCase = true) }
        val lines = linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(planId).inCurrency { it.currency }
        val estimated = lines.sumOf { lineTotal(it) }
        val paid = paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(planId).inCurrency { it.currency }.sumOf { it.amountMinor }
        return PlanLiveTotals(
            estimatedMinor = estimated,
            paidMinor = paid,
            remainingMinor = (estimated - paid).coerceAtLeast(0),
            currency = currency ?: lines.firstOrNull()?.currency ?: "UZS",
        )
    }

    /**
     * The one currency a plan holds: its first priced line's (zero-price slot placeholders are written as UZS whatever the
     * clinic uses, so they do not count), else its first payment's, else null (the first money sets it).
     */
    @Transactional(readOnly = true)
    fun planCurrency(planId: Long): String? =
        linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(planId).firstOrNull { lineTotal(it) > 0 }?.currency
            ?: paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(planId).firstOrNull()?.currency

    @Transactional
    fun recalculatePlanTotals(planId: Long): TreatmentPlan {
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        val lines = linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(planId)
        val estimated = lines.sumOf { lineTotal(it) }
        val paid = paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(planId).sumOf { it.amountMinor }

        plan.estimatedTotalMinor = estimated
        plan.actualTotalMinor = estimated
        plan.paidAmountMinor = paid
        plan.remainingAmountMinor = (estimated - paid).coerceAtLeast(0)
        plan.updatedAt = OffsetDateTime.now()

        return plans.save(plan)
    }

    /**
     * True when the online payment [onlinePaymentId] already has its ledger row. Takes the plan's row lock first (held
     * to the caller's commit), so two deliveries of one gateway success cannot both answer false.
     */
    @Transactional
    fun onlinePaymentRecorded(planId: Long, onlinePaymentId: Long): Boolean {
        plans.findByIdForUpdate(planId)
        return paymentsRepo.findByOnlinePaymentId(onlinePaymentId) != null
    }

    @Transactional
    fun recordPaymentAndSync(
        planId: Long,
        amountMinor: Long,
        currency: String,
        method: TreatmentPlanPayment.PaymentMethod,
        memo: String?,
        recordedByUser: User?,
        financialRecord: FinancialRecord? = null,
        linkedAppointment: Appointment? = null,
        onlinePaymentId: Long? = null,
        settlement: SettlementDetails? = null,
        installmentItemId: Long? = null,
    ): TreatmentPlanPayment {
        // A settlement without its visit would escape the one-per-appointment index.
        require(settlement == null || linkedAppointment != null) { "A settlement needs its appointment" }
        // Plan lock first: desk and gateway writes to one plan run one after the other, and two deliveries of one
        // gateway success cannot both pass the mirror check below. No cap and no currency rule here: a gateway payment
        // is never refused (the money is already taken).
        val plan = plans.findByIdForUpdate(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        if (onlinePaymentId != null) {
            paymentsRepo.findByOnlinePaymentId(onlinePaymentId)?.let { return it }
        }
        // The payment number is the database's (V139 trigger); the entity reads it back on insert.
        val payment = paymentsRepo.save(
            TreatmentPlanPayment(
                plan = plan,
                amountMinor = amountMinor,
                currency = currency,
                method = method,
                memo = memo,
                financialRecord = financialRecord,
                recordedByUser = recordedByUser,
                linkedAppointment = linkedAppointment,
                onlinePaymentId = onlinePaymentId,
                kind = settlement?.let { TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT },
                reference = settlement?.reference,
                serviceId = settlement?.serviceId,
                serviceTitle = settlement?.serviceTitle?.take(SERVICE_TITLE_MAX), // catalogue titles may be longer
                expectedAmountMinor = settlement?.expectedAmountMinor,
                installmentItemId = installmentItemId,
            )
        )
        recalculatePlanTotals(planId)

        financialRecord?.let { fr ->
            fr.paidMinor += amountMinor
            fr.remainingMinor = (fr.totalMinor - fr.paidMinor).coerceAtLeast(0)
            fr.status = when {
                fr.remainingMinor <= 0 -> FinancialRecord.Status.PAID
                fr.paidMinor > 0 -> FinancialRecord.Status.PARTIALLY_PAID
                else -> fr.status
            }
            fr.updatedAt = OffsetDateTime.now()
            financialRecords.save(fr)
        }

        // Best-effort: mirror each plan payment into a RECEIPT doc so Finance →
        // Records is never empty purely because nobody created manual records.
        if (financialRecord == null && amountMinor > 0) {
            try {
                val notes = mutableListOf("Treatment plan payment · ${method.name}")
                memo?.trim()?.takeIf { it.isNotEmpty() }?.let { notes += it }
                val receipt = FinancialRecord(
                    clinic = plan.clinic,
                    patient = plan.patient,
                    treatmentPlan = plan,
                    recordType = FinancialRecord.RecordType.RECEIPT,
                    status = FinancialRecord.Status.PAID,
                    subtotalMinor = amountMinor,
                    discountMinor = 0,
                    taxMinor = 0,
                    totalMinor = amountMinor,
                    paidMinor = amountMinor,
                    remainingMinor = 0,
                    currency = currency,
                    issuedAt = OffsetDateTime.now(),
                    notes = notes.joinToString(" · "),
                    createdByUser = recordedByUser,
                )
                val savedReceipt = financialRecords.save(receipt)
                payment.financialRecord = savedReceipt
                paymentsRepo.save(payment)
            } catch (e: Exception) {
                log.warn(
                    "Auto RECEIPT financial record skipped for TreatmentPlanPayment id={}: {} {}",
                    payment.id,
                    e.javaClass.simpleName,
                    e.message,
                )
            }
        }

        return payment
    }

    @Transactional
    fun generateFinancialRecord(
        planId: Long,
        recordType: FinancialRecord.RecordType,
        createdByUser: User?
    ): FinancialRecord {
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        val lines = linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(planId)
        // A settled visit service is paid already: never invoice it again.
        val billable = lines.filter { !it.isSettlement() }
        val subtotal = billable.sumOf { (it.unitPriceMinor * it.quantity).coerceAtLeast(0) }
        val discount = billable.sumOf { it.discountMinor.coerceAtLeast(0) }
        val total = (subtotal - discount).coerceAtLeast(0)
        val currency = lines.firstOrNull()?.currency ?: "UZS"

        val record = FinancialRecord(
            clinic = plan.clinic,
            patient = plan.patient,
            treatmentPlan = plan,
            recordType = recordType,
            status = FinancialRecord.Status.DRAFT,
            subtotalMinor = subtotal,
            discountMinor = discount,
            totalMinor = total,
            remainingMinor = total,
            currency = currency,
            createdByUser = createdByUser
        )
        return financialRecords.save(record)
    }

    /**
     * Creates a single ISSUED invoice for a newly created installment schedule
     * unless one already exists with the marker `Installment plan #…` (idempotent).
     */
    @Transactional
    fun ensureInstallmentInvoice(
        treatmentPlan: TreatmentPlan,
        installmentPlanId: Long,
        totalScheduledMinor: Long,
        currency: String,
        firstDueDate: LocalDate?,
        createdByUser: User?,
    ) {
        val marker = "Installment plan #$installmentPlanId"
        val existing = financialRecords.findByTreatmentPlan_IdOrderByCreatedAtDesc(treatmentPlan.id)
            .find { fr ->
                fr.recordType == FinancialRecord.RecordType.INVOICE &&
                    fr.notes?.contains(marker, ignoreCase = false) == true
            }
        if (existing != null) return
        if (totalScheduledMinor <= 0L) return
        val invoice = FinancialRecord(
            clinic = treatmentPlan.clinic,
            patient = treatmentPlan.patient,
            treatmentPlan = treatmentPlan,
            recordType = FinancialRecord.RecordType.INVOICE,
            status = FinancialRecord.Status.ISSUED,
            subtotalMinor = totalScheduledMinor,
            discountMinor = 0,
            taxMinor = 0,
            totalMinor = totalScheduledMinor,
            paidMinor = 0,
            remainingMinor = totalScheduledMinor,
            currency = currency,
            dueDate = firstDueDate,
            issuedAt = OffsetDateTime.now(),
            notes = marker,
            createdByUser = createdByUser,
        )
        financialRecords.save(invoice)
    }
}
