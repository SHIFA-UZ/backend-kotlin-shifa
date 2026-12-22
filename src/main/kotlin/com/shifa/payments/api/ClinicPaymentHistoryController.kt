package com.shifa.payments.api

import com.shifa.payments.api.dto.ClinicPaymentDetailDto
import com.shifa.payments.api.dto.ClinicPaymentHistoryPageDto
import com.shifa.payments.application.ClinicPaymentHistoryQuery
import com.shifa.payments.application.ClinicPaymentHistoryService
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * Finances › History (BE-R3): clinic OWNER and CLINIC_ADMIN only, checked in the use-case. The older bare-array
 * `GET …/finance/payments` is a different route and stays as it is.
 */
@RestController
@RequestMapping("/api/clinics/{clinicId}/finance/payment-history")
class ClinicPaymentHistoryController(private val history: ClinicPaymentHistoryService) {

    /** `period` = `all`, `mtd`, `30d`, `3m`, `6m`; `sort` = `paidAt`, `ref`, `patient`, `appointment`, `service`, `amount`, `channel`, `status`. */
    @GetMapping
    fun clinicPaymentHistory(
        @AuthenticationPrincipal principal: Any,
        @PathVariable clinicId: Long,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "12") size: Int,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) channel: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) doctorId: Long?,
        @RequestParam(defaultValue = "all") period: String,
        @RequestParam(defaultValue = "paidAt") sort: String,
        @RequestParam(defaultValue = "desc") dir: String,
    ): ClinicPaymentHistoryPageDto = ClinicPaymentHistoryPageDto.from(
        history.history(principal, clinicId, ClinicPaymentHistoryQuery(page, size, q, channel, status, doctorId, period, sort, dir)),
    )

    /** `ref` = `PAY-12`, `pay-12`, `#PAY-12` or `12`. */
    @GetMapping("/{ref}")
    fun clinicPaymentDetail(
        @AuthenticationPrincipal principal: Any,
        @PathVariable clinicId: Long,
        @PathVariable ref: String,
    ): ClinicPaymentDetailDto = ClinicPaymentDetailDto.from(history.detail(principal, clinicId, ref))
}
