package com.shifa.payments.api

import com.shifa.payments.api.dto.ClinicFinanceInsightsDto
import com.shifa.payments.application.ClinicFinanceInsightsQuery
import com.shifa.payments.application.ClinicFinanceInsightsService
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** Finances › Insights (BE-R4): clinic OWNER and CLINIC_ADMIN only, checked in the use-case. */
@RestController
class ClinicFinanceInsightsController(private val insights: ClinicFinanceInsightsService) {

    /** `period` = `30d`, `mtd`, `3m`, `6m`; `channel` = `APP`, `CLINIC`; `currency` defaults to the clinic's. */
    @GetMapping("/api/clinics/{clinicId}/finance/insights")
    fun clinicFinanceInsights(
        @AuthenticationPrincipal principal: Any,
        @PathVariable clinicId: Long,
        @RequestParam(defaultValue = "30d") period: String,
        @RequestParam(required = false) doctorId: Long?,
        @RequestParam(required = false) channel: String?,
        @RequestParam(required = false) currency: String?,
    ): ClinicFinanceInsightsDto =
        ClinicFinanceInsightsDto.from(insights.insights(principal, clinicId, ClinicFinanceInsightsQuery(period, doctorId, channel, currency)))
}
