package com.shifa.doctors.api.dto

import com.shifa.shared.api.MAX_AMOUNT_MINOR
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min

data class PriceDto(
    val id: Long? = null,
    @field:Min(0) @field:Max(MAX_AMOUNT_MINOR) val amountMinor: Long,
    val currency: String,
    /** When null, this price applies to all locations unless a location-specific row exists. */
    val locationId: Long? = null
)

data class UpsertServiceRequest(
    val title: String,
    val description: String? = null,
    val isActive: Boolean = true,
    val isFreeConsultation: Boolean = false,
    val paymentType: String? = null,
    val groupId: Long? = null,
    val prices: List<PriceDto> = emptyList()
)
