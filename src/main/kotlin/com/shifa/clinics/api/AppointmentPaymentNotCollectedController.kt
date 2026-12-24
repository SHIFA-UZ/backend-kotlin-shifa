package com.shifa.clinics.api

import com.shifa.clinics.api.dto.MarkNotCollectedRequest
import com.shifa.clinics.api.dto.NotCollectedMarkResponse
import com.shifa.clinics.application.AppointmentPaymentNotCollectedService
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Mark a pay-in-clinic visit as "not collected" (D6). Not transactional: the use-case is. */
@RestController
@RequestMapping("/api/clinics/{clinicId}/finance/appointments/{appointmentId}")
class AppointmentPaymentNotCollectedController(private val notCollected: AppointmentPaymentNotCollectedService) {

    @PostMapping("/not-collected")
    @Parameter(
        name = "Idempotency-Key",
        `in` = ParameterIn.HEADER,
        required = false,
        schema = Schema(type = "string"),
        description = "Optional, 8-128 of [A-Za-z0-9_-]. When sent, the first 2xx answer for the key is replayed for 24 h. " +
            "A repeat without a key is harmless: it answers the first mark.",
    )
    fun markNotCollected(
        @AuthenticationPrincipal principal: Any,
        @PathVariable clinicId: Long,
        @PathVariable appointmentId: Long,
        @RequestBody @Valid body: MarkNotCollectedRequest,
    ): NotCollectedMarkResponse {
        val mark = notCollected.mark(principal, clinicId, appointmentId, body.reason)
        return NotCollectedMarkResponse(
            appointmentId = mark.appointmentId,
            clinicId = mark.clinicId,
            reason = mark.reason,
            expectedAmountMinor = mark.expectedAmountMinor,
            currency = mark.currency,
            markedAt = mark.markedAt.toInstant().toString(),
            markedByUserId = mark.markedByUserId,
            markedByName = mark.markedByName,
            appointmentPaymentStatus = "PAY_IN_CLINIC",
        )
    }
}
