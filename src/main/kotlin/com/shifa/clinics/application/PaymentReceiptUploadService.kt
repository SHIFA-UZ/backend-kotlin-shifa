package com.shifa.clinics.application

import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import com.shifa.shared.UploadPolicy
import org.springframework.core.io.Resource
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException

/** A stored receipt as the upload answer shows it: never a storage key or a link. */
data class UploadedReceipt(val paymentRef: String, val receipt: ReceiptInfo, val uploadedByName: String?)

/**
 * Receipt file of a desk payment (BE-W8, D18). No transaction here on purpose: the file store is a network call, so it
 * runs between two short transactions of [PaymentReceiptRecordService]. The uploaded file is untrusted: its type is
 * decided by extension and first bytes, never by the client's content type, and its name is never stored or logged.
 */
@Service
class PaymentReceiptUploadService(
    private val records: PaymentReceiptRecordService,
    private val receipts: PaymentReceipts,
) {

    fun upload(principal: Any, clinicId: Long, ref: String, file: MultipartFile): UploadedReceipt {
        // Access first: a caller without the role learns nothing about the file rules.
        val target = records.resolve(principal, clinicId, ref)
        if (file.isEmpty) invalid("EMPTY")
        if (file.size > MAX_BYTES) invalid("TOO_LARGE")
        val bytes = file.bytes
        val extension = UploadPolicy.extension(file.originalFilename)
        val contentType = CONTENT_TYPES[extension]?.takeIf { MAGIC.getValue(extension).isPrefixOf(bytes) } ?: invalid("TYPE")

        val key = receipts.storeFile(clinicId, bytes, extension, contentType)
        // A refusal while recording (e.g. the role was taken away meanwhile) leaves no file without a row. When even the
        // check fails the file stays: a lost commit answer may have written its row.
        val info = runCatching { records.attach(principal, target, clinicId, key, contentType, bytes.size.toLong()) }
            .onFailure { if (runCatching { records.fileUnrecorded(target.paymentId, key) }.getOrDefault(false)) receipts.discardFile(key) }
            .getOrThrow()
        // ponytail: a crash between storeFile and attach leaves an unused file in the store; add a sweep of
        // clinic-receipts/ keys without a row if that ever matters.
        return UploadedReceipt(requireNotNull(AppointmentPaymentRules.paymentRef(target.paymentNumber)), info, target.actorName)
    }

    /** The newest receipt of the payment. Not inside a transaction: [PaymentReceipts.open] reads the bucket. */
    fun download(principal: Any, clinicId: Long, ref: String): Pair<ReceiptInfo, Resource> {
        val target = records.resolve(principal, clinicId, ref)
        return receipts.open(target.paymentId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Receipt not found")
    }

    private fun ByteArray.isPrefixOf(bytes: ByteArray): Boolean = bytes.size >= size && indices.all { bytes[it] == this[it] }

    private fun invalid(reason: String): Nothing = throw CodedStatusException(
        HttpStatus.BAD_REQUEST, "Receipt must be a PDF, JPG or PNG file of 10 MB at most", ErrorCode.RECEIPT_FILE_INVALID,
        extra = mapOf("reason" to reason),
    )

    companion object {
        const val MAX_BYTES = 10L * 1024 * 1024

        private val CONTENT_TYPES = mapOf("pdf" to "application/pdf", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png")

        private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        private val MAGIC = mapOf(
            "pdf" to "%PDF".toByteArray(),
            "jpg" to JPEG,
            "jpeg" to JPEG,
            "png" to byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47),
        )
    }
}
