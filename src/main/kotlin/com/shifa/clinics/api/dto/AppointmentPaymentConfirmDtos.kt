package com.shifa.clinics.api.dto

import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.shared.api.MAX_AMOUNT_MINOR
import com.shifa.shared.api.WholeMinorUnits
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import tools.jackson.databind.annotation.JsonDeserialize

/** `POST /api/clinics/{clinicId}/finance/appointments/{appointmentId}/confirm-payment` (BE-W6). */
data class ConfirmAppointmentPaymentRequest(
    /** The money really received, minor units. */
    @field:NotNull @field:Min(1) @field:Max(MAX_AMOUNT_MINOR) @JsonDeserialize(using = WholeMinorUnits::class) val amountMinor: Long?,
    /** CASH, CARD_EXTERNAL or TRANSFER. */
    @field:NotNull val method: TreatmentPlanPayment.PaymentMethod?,
    /** When sent, must be the visit's currency (case ignored). */
    val currency: String? = null,
    /** Required when the amount differs from the visit's booked amount. */
    @field:Size(max = 500) val note: String? = null,
    @field:Size(max = 64) val reference: String? = null,
    /** The `key` of a `GET /api/treatment-plans/plan-services` row; null keeps the booked service. */
    @field:Size(max = 80) val serviceKey: String? = null,
)

data class ConfirmAppointmentPaymentResponse(
    val paymentId: Long,
    val paymentNumber: Long,
    val paymentRef: String,
    val appointmentId: Long,
    val clinicId: Long,
    val amountMinor: Long,
    val currency: String,
    /** The visit's booked (snapshot) price. */
    val expectedAmountMinor: Long,
    val method: String,
    val reference: String?,
    val note: String?,
    val serviceId: Long?,
    val serviceTitle: String?,
    /** UTC ISO instant. */
    val paidAt: String,
    val confirmedByUserId: Long,
    val confirmedByName: String?,
    /** Always CLINIC. */
    val paymentChannel: String,
    /** Always PAID. */
    val appointmentPaymentStatus: String,
    val treatmentPlanId: Long,
)
