package com.shifa.payments.api.dto

import com.shifa.payments.domain.RefundReason
import com.shifa.payments.domain.RefundRoute
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize

/** `POST /api/clinics/{clinicId}/finance/payment-history/{ref}/refunds` (BE-R5). No currency: the payment's own is used. */
data class RecordRefundRequest(
    /** Minor units of the payment's currency; at most what is left to refund. */
    @field:NotNull @field:Min(1) @JsonDeserialize(using = WholeMinorUnits::class) val amountMinor: Long?,
    val reasonCode: RefundReason? = null,
    /** Internal, never shown to the patient. */
    @field:Size(max = 500) val note: String? = null,
    /** Default `CLINIC`, the only route accepted in this version; `CARD` is 409 `REFUND_ROUTE_NOT_AVAILABLE`. */
    val route: RefundRoute? = null,
)

/** The whole 201 answer (it is stored for replays, so it holds no patient data). Read the payment detail for the rest. */
data class RefundRecordedDto(
    val refundId: Long,
    val paymentRef: String,
    /** What is left to refund on this payment after this refund. */
    val refundableMinor: Long,
)

/** Jackson turns `1.9` into `1` for a `Long` by default; a money amount must arrive as a whole number (400 otherwise). */
class WholeMinorUnits : ValueDeserializer<Long>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Long =
        if (p.currentToken() == JsonToken.VALUE_NUMBER_INT) p.longValue else ctxt.reportInputMismatch(this, "amountMinor must be a whole number")
}
