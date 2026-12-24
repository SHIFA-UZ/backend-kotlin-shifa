package com.shifa.payments.api

import com.shifa.payments.api.dto.RecordRefundRequest
import com.shifa.payments.api.dto.RefundRecordedDto
import com.shifa.payments.application.PaymentRefundService
import com.shifa.payments.application.RecordRefundCommand
import com.shifa.payments.domain.RefundRoute
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import com.shifa.shared.api.IdempotencyFilter
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * Record a refund the clinic handed back (BE-R5): clinic OWNER and CLINIC_ADMIN only, checked in the use-case.
 * Not transactional: the use-case is, so a refused insert can be answered here after its rollback.
 */
@RestController
@RequestMapping("/api/clinics/{clinicId}/finance/payment-history/{ref}/refunds")
class ClinicPaymentRefundController(private val refunds: PaymentRefundService) {

    /** `ref` = `PAY-12`, `pay-12`, `#PAY-12` or `12`. Answers 201 with three fields; read the payment detail again for the rest. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Parameter(
        name = "Idempotency-Key",
        `in` = ParameterIn.HEADER,
        required = true,
        schema = Schema(type = "string"),
        description = "Required, 8-128 of [A-Za-z0-9_-] (a UUID), one per refund intent; missing is 400 IDEMPOTENCY_KEY_INVALID. " +
            "A retry with the same key and body gets the stored 201 (header Idempotent-Replayed: true); another body with " +
            "the same key is 409 IDEMPOTENCY_KEY_REUSED, a key still running is 409 IDEMPOTENCY_IN_PROGRESS (read the " +
            "payment detail again). A new key is a new refund.",
    )
    fun recordClinicPaymentRefund(
        @AuthenticationPrincipal principal: Any,
        @PathVariable clinicId: Long,
        @PathVariable ref: String,
        @RequestBody @Valid body: RecordRefundRequest,
        request: HttpServletRequest,
    ): RefundRecordedDto {
        // Read exactly as the filter reads it (the first header), so both see one key even when it is sent twice.
        // Checked by hand: a missing required header would answer 500 (no handler for MissingRequestHeaderException).
        val idempotencyKey = request.getHeader(IdempotencyFilter.HEADER)
        if (idempotencyKey.isNullOrBlank()) {
            invalidKey("Idempotency-Key header is required")
        }
        // A path the filter's pattern misses would skip the key: refuse it instead.
        if (!IdempotencyFilter.covers(request.requestURI)) {
            invalidKey("Idempotency-Key is not accepted on this path form")
        }
        val command = RecordRefundCommand(
            amountMinor = requireNotNull(body.amountMinor),
            reasonCode = body.reasonCode,
            note = body.note,
            route = body.route ?: RefundRoute.CLINIC,
            idempotencyKey = idempotencyKey.trim(),
        )
        val recorded = try {
            refunds.record(principal, clinicId, ref, command)
        } catch (e: DataIntegrityViolationException) {
            // A race past the locks (the cap trigger or the actor-and-key index refused the insert; that transaction
            // is rolled back). Run the use-case once more in a new one: its replay or remainder check now answers.
            val cause = e.mostSpecificCause.message.orEmpty()
            if (RACE_GUARDS.none { it in cause }) throw e
            refunds.record(principal, clinicId, ref, command)
        }
        return RefundRecordedDto(recorded.refundId, recorded.paymentRef, recorded.refundableMinor)
    }

    private fun invalidKey(message: String): Nothing =
        throw CodedStatusException(HttpStatus.BAD_REQUEST, message, ErrorCode.IDEMPOTENCY_KEY_INVALID)

    private companion object {
        val RACE_GUARDS = listOf("payment_refunds_cap", "ux_payment_refunds_actor_key")
    }
}
