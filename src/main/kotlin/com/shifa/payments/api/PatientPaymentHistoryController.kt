package com.shifa.payments.api

import com.shifa.clinics.application.PaymentReceipts
import com.shifa.payments.api.dto.PatientPaymentDetailDto
import com.shifa.payments.api.dto.PatientPaymentPageDto
import com.shifa.payments.application.PatientPaymentFilter
import com.shifa.payments.application.PatientPaymentHistoryService
import com.shifa.shared.PublicUrls
import org.springframework.core.io.Resource
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * The patient's Billing History (D19, finance BE-R6): payments of the patient's own appointments, online and
 * clinic-confirmed. `{ref}` is `PAY-12`, `pay-12` or `12`. Another patient's payment is 404, like a missing one.
 * Not transactional: the receipt file is opened here, after the service's transaction has ended.
 */
@RestController
@RequestMapping("/api/patients/me/payments")
class PatientPaymentHistoryController(
    private val history: PatientPaymentHistoryService,
    private val receipts: PaymentReceipts,
    private val publicUrls: PublicUrls,
) {
    /** `filter`: `ALL`, `PAYMENTS` (no refund), `REFUNDS` (at least one refund). `size` 1–50. */
    @GetMapping
    fun myPayments(
        @AuthenticationPrincipal principal: Any?,
        @RequestParam(defaultValue = "ALL") filter: PatientPaymentFilter,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): PatientPaymentPageDto = PatientPaymentPageDto.of(history.list(principal, filter, page, size), publicUrls::absolute)

    @GetMapping("/{ref}")
    fun myPayment(@AuthenticationPrincipal principal: Any?, @PathVariable ref: String): PatientPaymentDetailDto =
        PatientPaymentDetailDto.of(history.detail(principal, ref), publicUrls::absolute)

    /** The clinic's uploaded receipt of a clinic payment; 404 when there is none (an app payment never has one). */
    @GetMapping("/{ref}/receipt")
    fun myPaymentReceipt(@AuthenticationPrincipal principal: Any?, @PathVariable ref: String): ResponseEntity<Resource> {
        val paymentId = history.receiptPaymentId(principal, ref)
        val (info, resource) = receipts.open(paymentId) ?: PatientPaymentHistoryService.receiptNotFound()
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType(info.contentType))
            .cacheControl(CacheControl.noStore().cachePrivate())
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(info.fileName).build().toString())
            .body(resource)
    }
}
