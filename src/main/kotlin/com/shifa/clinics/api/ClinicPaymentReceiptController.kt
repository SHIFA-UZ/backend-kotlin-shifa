package com.shifa.clinics.api

import com.shifa.clinics.api.dto.ClinicPaymentReceiptUploadResponse
import com.shifa.clinics.application.PaymentReceiptUploadService
import org.springframework.core.io.Resource
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile

/**
 * Receipt file of a desk payment (D18): OWNER, CLINIC_ADMIN, RECEPTIONIST of the clinic (checked in the use-case).
 * `{ref}` is `PAY-12`, `pay-12`, `12` or `#PAY-12`. Not transactional: the file store must run outside a transaction.
 */
@RestController
@RequestMapping("/api/clinics/{clinicId}/finance/payment-history/{ref}/receipt")
class ClinicPaymentReceiptController(private val receipts: PaymentReceiptUploadService) {

    /** One part `file`: PDF, JPG or PNG, 10 MB at most. A second upload adds a file; the newest is the receipt. */
    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun uploadClinicPaymentReceipt(
        @AuthenticationPrincipal principal: Any,
        @PathVariable clinicId: Long,
        @PathVariable ref: String,
        @RequestParam("file") file: MultipartFile,
    ): ClinicPaymentReceiptUploadResponse = ClinicPaymentReceiptUploadResponse.of(receipts.upload(principal, clinicId, ref, file))

    /** The newest receipt's bytes; 404 when there is none. */
    @GetMapping
    fun downloadClinicPaymentReceipt(
        @AuthenticationPrincipal principal: Any,
        @PathVariable clinicId: Long,
        @PathVariable ref: String,
    ): ResponseEntity<Resource> {
        val (info, resource) = receipts.download(principal, clinicId, ref)
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType(info.contentType))
            .cacheControl(CacheControl.noStore().cachePrivate())
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(info.fileName).build().toString())
            .body(resource)
    }
}
