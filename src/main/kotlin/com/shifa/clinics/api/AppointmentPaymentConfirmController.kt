package com.shifa.clinics.api

import com.shifa.clinics.api.dto.ConfirmAppointmentPaymentRequest
import com.shifa.clinics.api.dto.ConfirmAppointmentPaymentResponse
import com.shifa.clinics.application.AppointmentPaymentConfirmationService
import com.shifa.clinics.application.AppointmentPaymentRules
import com.shifa.clinics.application.ConfirmPaymentCommand
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import com.shifa.shared.api.IdempotencyFilter
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Confirm a pay-in-clinic visit as paid at the desk (D1, D3). Not transactional: the use-case is. */
@RestController
@RequestMapping("/api/clinics/{clinicId}/finance/appointments/{appointmentId}")
class AppointmentPaymentConfirmController(private val confirmation: AppointmentPaymentConfirmationService) {

    @PostMapping("/confirm-payment")
    @Parameter(
        name = "Idempotency-Key",
        `in` = ParameterIn.HEADER,
        required = true,
        schema = Schema(type = "string"),
        description = "Required, 8-128 of [A-Za-z0-9_-] (a UUID); missing is 400 IDEMPOTENCY_KEY_INVALID. The first 2xx " +
            "answer for the key is replayed for 24 h (header Idempotent-Replayed: true); another path or body with the same " +
            "key is 409 IDEMPOTENCY_KEY_REUSED, a key still running is 409 IDEMPOTENCY_IN_PROGRESS, a malformed key is 400 " +
            "IDEMPOTENCY_KEY_INVALID.",
    )
    fun confirmAppointmentPayment(
        @AuthenticationPrincipal principal: Any,
        @PathVariable clinicId: Long,
        @PathVariable appointmentId: Long,
        // Checked by hand: a missing required header would answer 500 (no handler for MissingRequestHeaderException).
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @RequestBody @Valid body: ConfirmAppointmentPaymentRequest,
        request: HttpServletRequest,
    ): ConfirmAppointmentPaymentResponse {
        if (idempotencyKey.isNullOrBlank()) {
            throw CodedStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key header is required", ErrorCode.IDEMPOTENCY_KEY_INVALID)
        }
        // A path the filter's pattern misses (e.g. "+8" as an id) would skip the key: refuse it instead.
        if (!IdempotencyFilter.covers(request.requestURI)) {
            throw CodedStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key is not accepted on this path form", ErrorCode.IDEMPOTENCY_KEY_INVALID)
        }
        val result = confirmation.confirm(
            principal, clinicId, appointmentId,
            ConfirmPaymentCommand(
                amountMinor = requireNotNull(body.amountMinor),
                method = requireNotNull(body.method),
                currency = body.currency,
                note = body.note,
                reference = body.reference,
                serviceKey = body.serviceKey,
            ),
        )
        val payment = result.payment
        val number = requireNotNull(payment.paymentNumber) { "Settlement ${payment.id} has no payment number" }
        return ConfirmAppointmentPaymentResponse(
            paymentId = payment.id,
            paymentNumber = number,
            paymentRef = requireNotNull(AppointmentPaymentRules.paymentRef(number)),
            appointmentId = result.appointmentId,
            clinicId = result.clinicId,
            amountMinor = payment.amountMinor,
            currency = payment.currency,
            expectedAmountMinor = requireNotNull(payment.expectedAmountMinor),
            method = payment.method.name,
            reference = payment.reference,
            note = payment.memo,
            serviceId = payment.serviceId,
            serviceTitle = payment.serviceTitle,
            paidAt = payment.recordedAt.toInstant().toString(),
            confirmedByUserId = result.confirmedByUserId,
            confirmedByName = result.confirmedByName,
            paymentChannel = "CLINIC",
            appointmentPaymentStatus = "PAID",
            treatmentPlanId = result.treatmentPlanId,
        )
    }
}
