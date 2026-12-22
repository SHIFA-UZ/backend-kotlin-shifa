package com.shifa.clinics.application

import com.shifa.auth.application.Users
import com.shifa.auth.domain.User
import com.shifa.clinics.domain.ClinicPaymentReceipt
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.ClinicPaymentReceiptRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

/** A desk payment that may take a receipt, and who asks. Ids and a display name only: no entity leaves the transaction. */
data class ReceiptTarget(val paymentId: Long, val paymentNumber: Long, val actorName: String?)

/**
 * The database half of a desk-payment receipt (BE-W8, D18): finds and checks the payment, writes the receipt row and
 * its audit row. Never touches the file store; [PaymentReceiptUploadService] does that outside any transaction.
 */
@Service
class PaymentReceiptRecordService(
    private val clinicAccess: ClinicAccessService,
    private val financeAccess: ClinicFinanceAccessService,
    private val users: Users,
    private val actorNames: ClinicActorNames,
    private val paymentsRepo: TreatmentPlanPaymentRepository,
    private val receiptsRepo: ClinicPaymentReceiptRepository,
    private val receiptRows: PaymentReceiptRows,
    private val audit: ClinicFinanceAuditService,
) {

    @Transactional(readOnly = true)
    fun resolve(principal: Any, clinicId: Long, ref: String): ReceiptTarget {
        val actor = assertAccess(principal, clinicId)
        val number = AppointmentPaymentRules.parsePaymentRef(ref) ?: paymentNotFound()
        val payment = paymentsRepo.findByPaymentNumber(number)?.takeIf { takesReceipt(it, clinicId) } ?: paymentNotFound()
        return ReceiptTarget(payment.id, number, actorNames.displayName(actor))
    }

    /** Records an already stored file. The role is checked again: it may have been taken away while the file was stored. */
    @Transactional
    fun attach(principal: Any, target: ReceiptTarget, clinicId: Long, storageKey: String, contentType: String, sizeBytes: Long): ReceiptInfo {
        val actor = assertAccess(principal, clinicId)
        val payment = paymentsRepo.findById(target.paymentId).orElse(null)?.takeIf { takesReceipt(it, clinicId) } ?: paymentNotFound()
        val row = receiptsRepo.save(
            ClinicPaymentReceipt(
                payment = payment, filePath = storageKey, contentType = contentType, sizeBytes = sizeBytes, uploadedByUser = actor,
            ),
        )
        audit.record(
            clinicId, actor.id, "RECEIPT_UPLOADED", "TREATMENT_PLAN_PAYMENT", payment.id,
            mapOf("paymentNumber" to target.paymentNumber, "receiptId" to row.id, "sizeBytes" to sizeBytes, "contentType" to contentType),
        )
        // The newest row is the receipt; the name shown is built from the payment number, never from the upload.
        return requireNotNull(receiptRows.latest(payment.id)).info
    }

    /**
     * True when no receipt row of the payment names [storageKey]. After a failed [attach] the file is deleted only then:
     * a commit whose answer was lost may have written the row. A payment has a handful of receipts at most.
     */
    @Transactional(readOnly = true)
    fun fileUnrecorded(paymentId: Long, storageKey: String): Boolean =
        receiptsRepo.findByPayment_IdIn(listOf(paymentId)).none { it.filePath == storageKey }

    /** G1, G2, G3 of the shared gates. */
    private fun assertAccess(principal: Any, clinicId: Long): User {
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)
        financeAccess.assertCanConfirmPayments(principal, clinicId)
        return users.findById(clinicAccess.resolveBookingActorUserId(principal)).orElse(null)
            ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
    }

    /** A desk payment of this clinic; a mirror row is the online payment's money and takes no receipt. */
    private fun takesReceipt(payment: TreatmentPlanPayment, clinicId: Long): Boolean =
        payment.plan.clinic.id == clinicId && payment.onlinePaymentId == null

    private fun paymentNotFound(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND, "Payment not found")
}
