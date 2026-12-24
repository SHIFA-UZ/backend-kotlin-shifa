package com.shifa.clinics.api.dto

import com.shifa.shared.api.MAX_AMOUNT_MINOR
import com.shifa.shared.api.MAX_LINE_QUANTITY
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min

data class UpdateFinanceSettingsBody(val defaultDoctorRevenueSharePercent: Int? = null)

data class UpdateMemberRevenueShareBody(val doctorRevenueSharePercent: Int? = null)

data class VisitChargeLineBody(
    val catalogItemId: Long,
    @field:Min(0) @field:Max(MAX_LINE_QUANTITY) val quantity: Int = 1,
    @field:Min(0) @field:Max(MAX_AMOUNT_MINOR) val unitPriceMinor: Long? = null,
)
