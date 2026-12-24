package com.shifa.clinics.application

import com.shifa.appointments.domain.Appointment
import com.shifa.auth.application.Users
import com.shifa.auth.domain.User
import com.shifa.clinics.domain.FinancialRecord
import com.shifa.clinics.domain.InstallmentItem
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.FinancialRecordRepository
import com.shifa.clinics.infrastructure.InstallmentItemRepository
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.clinics.infrastructure.TreatmentPlanRepository
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

/** Which access rule the calling route has always had. The rules themselves do not change (contract rule 3). */
enum class DeskPaymentAccess {
    /** `assertPrincipalMayAccessClinic` + `assertCanManagePatientFinance` (finance payments route, compose). */
    FINANCE_ROUTE,

    /** `assertPrincipalMayAccessClinic` + `assertPatientVisible` (`POST /treatment-plans/{planId}/payments`). */
    PLAN_ROUTE,

    /** `assertPrincipalMayAccessClinic` + `assertCanConfirmPayments` (confirm a pay-in-clinic visit). */
    CONFIRM_ROUTE,
}

data class DeskPaymentCommand(
    val principal: Any,
    val access: DeskPaymentAccess,
    val planId: Long,
    val amountMinor: Long,
    val currency: String,
    val method: TreatmentPlanPayment.PaymentMethod,
    val memo: String?,
    val financialRecordId: Long? = null,
    val linkedAppointment: Appointment? = null,
    /** null (installed builds): an overpayment is accepted and audited; false: refused with 409; true: accepted. */
    val allowOverpayment: Boolean? = null,
    val auditAction: String = "RECORD_PAYMENT",
    /** Set when the payment settles a pay-in-clinic visit ([linkedAppointment]). */
    val settlement: TreatmentPlanFinanceService.SettlementDetails? = null,
)

/**
 * The one recorder for desk payments made by a person. Under the plan's row lock it checks access, currency and the
 * outstanding balance, writes the ledger row and the audit row in one transaction. It sends no notification.
 */
@Service
class DeskPaymentService(
    private val plans: TreatmentPlanRepository,
    private val linesRepo: TreatmentPlanLineRepository,
    private val paymentsRepo: TreatmentPlanPaymentRepository,
    private val financialRecords: FinancialRecordRepository,
    private val installmentItems: InstallmentItemRepository,
    private val financeService: TreatmentPlanFinanceService,
    private val installmentService: InstallmentService,
    private val auditService: ClinicFinanceAuditService,
    private val clinicAccess: ClinicAccessService,
    private val financeAccess: ClinicFinanceAccessService,
    private val users: Users,
) {

    @Transactional
    fun record(command: DeskPaymentCommand): TreatmentPlanPayment {
        require(command.amountMinor >= 1) { "Amount must be above 0" }
        val currency = currencyCode(command.currency)
        val plan = lockPlan(command.planId)
        val clinicId = plan.clinic.id
        val patientId = patientIdOf(plan)
        clinicAccess.assertPrincipalMayAccessClinic(command.principal, clinicId)
        when (command.access) {
            DeskPaymentAccess.FINANCE_ROUTE -> financeAccess.assertCanManagePatientFinance(command.principal, clinicId, patientId)
            DeskPaymentAccess.PLAN_ROUTE -> clinicAccess.assertPatientVisible(command.principal, patientId)
            DeskPaymentAccess.CONFIRM_ROUTE -> financeAccess.assertCanConfirmPayments(command.principal, clinicId)
        }
        val actor = actorOf(command.principal)
        val record = command.financialRecordId?.let { lockRecord(it, plan, patientId, currency) }
        assertPlanCurrency(plan.id, currency)

        // Single-currency: legacy rows in another currency never offset this one (no sum across currencies).
        val outstanding = financeService.planLiveTotals(plan.id, currency).remainingMinor
        // A plan without lines has no balance to exceed: prepayments stay possible.
        val over = command.amountMinor > outstanding && linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(plan.id).isNotEmpty()
        if (over && command.allowOverpayment == false) exceedsOutstanding(outstanding, currency)

        val payment = financeService.recordPaymentAndSync(
            planId = plan.id,
            amountMinor = command.amountMinor,
            currency = currency,
            method = command.method,
            memo = command.memo?.trim(),
            recordedByUser = actor,
            financialRecord = record,
            linkedAppointment = command.linkedAppointment,
            settlement = command.settlement,
        )
        val settlement = command.settlement?.let {
            mapOf(
                "appointmentId" to command.linkedAppointment?.id,
                "expectedAmountMinor" to it.expectedAmountMinor,
                "referenceGiven" to !it.reference.isNullOrBlank(),
            )
        }.orEmpty()
        auditService.record(
            clinicId, actor.id, command.auditAction, "TREATMENT_PLAN_PAYMENT", payment.id,
            settlement + mapOf(
                "paymentNumber" to payment.paymentNumber,
                "amountMinor" to command.amountMinor,
                "currency" to currency,
                "method" to command.method.name,
                "treatmentPlanId" to plan.id,
                "linkedAppointmentId" to command.linkedAppointment?.id,
                "financialRecordId" to payment.financialRecord?.id, // the one paid against, or the RECEIPT written for it
                "outstandingBeforeMinor" to outstanding,
                "overpayment" to over,
            ),
        )
        return payment
    }

    /**
     * Collects one instalment at the desk. Lock order: plan, then item (the gateway path's order). The item is loaded
     * for the first time under its lock, so two requests cannot both see it unpaid.
     */
    @Transactional
    fun recordInstallment(
        principal: Any,
        clinicId: Long,
        itemId: Long,
        method: TreatmentPlanPayment.PaymentMethod,
        memo: String?,
    ): InstallmentItem {
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)
        val planId = installmentItems.findTreatmentPlanIdByItemId(itemId) ?: notFound("Installment item not found")
        val plan = lockPlan(planId)
        if (plan.clinic.id != clinicId) notFound(null)
        financeAccess.assertCanManagePatientFinance(principal, clinicId, patientIdOf(plan))
        val actor = actorOf(principal)
        val item = installmentItems.findByIdForUpdate(itemId).orElse(null) ?: notFound("Installment item not found")
        // The item row has no version column and old writers save it whole, so a paid item can read PENDING again;
        // its payment row cannot be undone that way (unique index ux_tpp_installment_item, V140).
        if (paymentsRepo.existsByInstallmentItemId(itemId)) badRequest("Already paid")
        when (item.status) {
            InstallmentItem.Status.PAID -> badRequest("Already paid")
            InstallmentItem.Status.CANCELLED -> badRequest("Cannot pay a cancelled installment")
            else -> Unit
        }
        if (item.amountMinor < 0) badRequest("Installment amount must not be negative") // a 0 item stays collectable, as before
        val currency = currencyCode(item.currency) // a schedule may have been saved with any text
        assertPlanCurrency(plan.id, currency)

        val payment = try {
            financeService.recordPaymentAndSync(plan.id, item.amountMinor, currency, method, memo?.trim(), actor, installmentItemId = itemId)
        } catch (e: DataIntegrityViolationException) {
            if (e.mostSpecificCause.message?.contains(INSTALLMENT_INDEX) == true) badRequest("Already paid")
            throw e
        }
        val updated = installmentService.markInstallmentPaid(itemId, payment)
        auditService.record(
            clinicId, actor.id, "INSTALLMENT_PAID", "INSTALLMENT_ITEM", itemId,
            mapOf(
                "amountMinor" to item.amountMinor,
                "currency" to currency,
                "method" to method.name,
                "treatmentPlanId" to plan.id,
                "paymentId" to payment.id,
            ),
        )
        return updated
    }

    private fun lockPlan(planId: Long): TreatmentPlan =
        plans.findByIdForUpdate(planId).orElse(null) ?: notFound("Plan not found")

    private fun patientIdOf(plan: TreatmentPlan): Long = requireNotNull(plan.patient.id) { "Plan ${plan.id} has no saved patient" }

    private fun actorOf(principal: Any): User =
        users.findById(clinicAccess.resolveBookingActorUserId(principal)).orElse(null)
            ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)

    /** Loaded here first, under its row lock and after the plan's: it must fit clinic, patient, plan and currency. */
    private fun lockRecord(recordId: Long, plan: TreatmentPlan, patientId: Long, currency: String): FinancialRecord {
        val record = financialRecords.findByIdForUpdate(recordId).orElse(null)
            ?.takeIf { it.clinic.id == plan.clinic.id && it.patient.id == patientId }
            // A record with no plan stays accepted: installed builds may send one (Open points O21).
            ?.takeIf { it.treatmentPlan == null || it.treatmentPlan?.id == plan.id }
            ?: notFound("Financial record not found")
        if (record.status == FinancialRecord.Status.VOIDED) badRequest("Financial record is voided")
        if (normalized(record.currency) != currency) currencyMismatch(record.currency)
        return record
    }

    private fun assertPlanCurrency(planId: Long, currency: String) {
        val planCurrency = financeService.planCurrency(planId) ?: return
        if (normalized(planCurrency) != currency) currencyMismatch(planCurrency)
    }

    private fun normalized(currency: String) = currency.trim().uppercase()

    private fun currencyCode(currency: String): String =
        normalized(currency).also { if (!CURRENCY_CODE.matches(it)) badRequest("Currency must be a three-letter code") }

    private companion object {
        val CURRENCY_CODE = Regex("[A-Z]{3}")
        const val INSTALLMENT_INDEX = "ux_tpp_installment_item"
    }

    private fun notFound(reason: String?): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND, reason)

    private fun badRequest(reason: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, reason)

    private fun currencyMismatch(planCurrency: String): Nothing = throw CodedStatusException(
        HttpStatus.BAD_REQUEST,
        "Payment currency does not match the plan currency",
        ErrorCode.PAYMENT_CURRENCY_MISMATCH,
        extra = mapOf("planCurrency" to planCurrency),
    )

    private fun exceedsOutstanding(outstanding: Long, currency: String): Nothing = throw CodedStatusException(
        HttpStatus.CONFLICT,
        "Amount is higher than the outstanding balance",
        ErrorCode.PAYMENT_EXCEEDS_OUTSTANDING,
        extra = mapOf("outstandingMinor" to outstanding, "currency" to currency),
    )
}
