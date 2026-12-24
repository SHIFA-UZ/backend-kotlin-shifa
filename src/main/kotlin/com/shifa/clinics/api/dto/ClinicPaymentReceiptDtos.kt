package com.shifa.clinics.api.dto

import com.shifa.clinics.application.UploadedReceipt

/** The stored receipt as staff see it. No storage key, path or link: the file streams through the GET route. */
data class ClinicPaymentReceiptFileDto(
    /** Built from the payment reference (`receipt-PAY-12.pdf`), never the uploaded name. */
    val fileName: String,
    val contentType: String,
    val sizeBytes: Long,
)

/** `POST /api/clinics/{clinicId}/finance/payment-history/{ref}/receipt` (BE-W8). */
data class ClinicPaymentReceiptUploadResponse(
    val paymentRef: String,
    val receipt: ClinicPaymentReceiptFileDto,
    /** UTC ISO instant. */
    val uploadedAt: String,
    val uploadedByName: String?,
) {
    companion object {
        fun of(uploaded: UploadedReceipt) = ClinicPaymentReceiptUploadResponse(
            paymentRef = uploaded.paymentRef,
            receipt = ClinicPaymentReceiptFileDto(uploaded.receipt.fileName, uploaded.receipt.contentType, uploaded.receipt.sizeBytes),
            uploadedAt = uploaded.receipt.uploadedAt.toInstant().toString(),
            uploadedByName = uploaded.uploadedByName,
        )
    }
}
