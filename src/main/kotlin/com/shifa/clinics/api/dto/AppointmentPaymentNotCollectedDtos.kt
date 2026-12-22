package com.shifa.clinics.api.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

/** `POST /api/clinics/{clinicId}/finance/appointments/{appointmentId}/not-collected` (BE-W7, D6). */
data class MarkNotCollectedRequest(
    /** Why the money was not collected. Free text, trimmed. Missing or null is 400 MALFORMED_BODY. */
    @field:NotBlank @field:Size(min = 1, max = 300) val reason: String,
)

data class NotCollectedMarkResponse(
    val appointmentId: Long,
    val clinicId: Long,
    val reason: String,
    /** The visit's booked (snapshot) price. */
    val expectedAmountMinor: Long?,
    val currency: String?,
    /** UTC ISO instant. */
    val markedAt: String,
    val markedByUserId: Long?,
    val markedByName: String?,
    /** Always PAY_IN_CLINIC: a mark changes nothing on the visit. */
    val appointmentPaymentStatus: String,
)
