package com.shifa.clinics.application

import com.shifa.clinics.domain.ClinicPaymentReceipt
import com.shifa.clinics.infrastructure.ClinicPaymentReceiptRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

data class ReceiptInfo(
    val receiptId: Long,
    val paymentId: Long,
    val fileName: String,
    val contentType: String,
    val sizeBytes: Long,
    val uploadedAt: OffsetDateTime,
)

data class StoredReceipt(val info: ReceiptInfo, val storageKey: String)

/** Reads receipt rows; the newest row per payment is its receipt. [PaymentReceipts] is the door others use. */
@Service
class PaymentReceiptRows(private val repo: ClinicPaymentReceiptRepository) {
    @Transactional(readOnly = true)
    fun latest(paymentId: Long): StoredReceipt? = repo.findFirstByPayment_IdOrderByIdDesc(paymentId)?.let(::stored)

    @Transactional(readOnly = true)
    fun latest(paymentIds: Collection<Long>): Map<Long, StoredReceipt> =
        if (paymentIds.isEmpty()) emptyMap()
        else repo.findByPayment_IdIn(paymentIds).groupBy { it.payment.id }.mapValues { (_, rows) -> stored(rows.maxBy { it.id }) }

    private fun stored(row: ClinicPaymentReceipt): StoredReceipt {
        // The stored name is random and never shown; the user sees the payment's reference.
        val ref = AppointmentPaymentRules.paymentRef(row.payment.paymentNumber) ?: "payment-${row.payment.id}"
        val info = ReceiptInfo(
            receiptId = row.id,
            paymentId = row.payment.id,
            fileName = "receipt-$ref.${row.filePath.substringAfterLast('.')}",
            contentType = row.contentType,
            sizeBytes = row.sizeBytes,
            uploadedAt = row.uploadedAt,
        )
        return StoredReceipt(info, row.filePath)
    }
}
