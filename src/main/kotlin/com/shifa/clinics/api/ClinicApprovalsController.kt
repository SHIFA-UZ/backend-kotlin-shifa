package com.shifa.clinics.api

import com.shifa.clinics.api.dto.ApprovalsCountResponse
import com.shifa.clinics.api.dto.ApprovalsResponse
import com.shifa.clinics.application.ApprovalFilter
import com.shifa.clinics.application.ApprovalsQuery
import com.shifa.clinics.application.ApprovalsQueryService
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** The Approvals tab of Finances (finance BE-W9): clinic OWNER and CLINIC_ADMIN only; a receptionist gets 403. */
@RestController
@RequestMapping("/api/clinics/{clinicId}/finance/approvals")
class ClinicApprovalsController(private val approvals: ApprovalsQueryService) {
    @GetMapping
    fun approvals(
        @AuthenticationPrincipal principal: Any,
        @PathVariable clinicId: Long,
        @RequestParam(defaultValue = "ALL") filter: ApprovalFilter,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) doctorId: Long?,
        @RequestParam(required = false) service: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "50") size: Int,
    ): ApprovalsResponse =
        ApprovalsResponse.from(approvals.approvals(principal, clinicId, ApprovalsQuery(filter, q, doctorId, service, page, size)))

    @GetMapping("/count")
    fun approvalsCount(@AuthenticationPrincipal principal: Any, @PathVariable clinicId: Long): ApprovalsCountResponse =
        ApprovalsCountResponse.from(approvals.count(principal, clinicId))
}
