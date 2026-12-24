package com.shifa.payments.domain

import java.time.Instant

/** Where a payment line comes from: a `payments` row (online consultation) or a clinic settlement ledger row. */
enum class PaymentLineSource { ONLINE, LEDGER }

enum class PaymentChannel { APP, CLINIC }

/** One status set for clinic and patient. `REFUND_PENDING` is reserved for the card route and never produced. */
enum class PaymentLineStatus { PAID, PARTIALLY_REFUNDED, REFUNDED, REFUND_PENDING, FAILED }

/**
 * One row of the payment read model (`PaymentLedgerSql.LINES_CTE`, the only definition). Every line has a
 * `PAY-n` number, failed attempts too. Fields from the appointment are null when the appointment was deleted.
 */
data class PaymentLine(
    val source: PaymentLineSource,
    /** `payments.id` or `treatment_plan_payments.id`. */
    val sourceId: Long,
    val number: Long,
    val channel: PaymentChannel,
    /** `payments.gateway` for an app line, the ledger method (`CASH`, `CARD_EXTERNAL`, `TRANSFER`) for a clinic line. */
    val methodCode: String,
    val status: PaymentLineStatus,
    val amountMinor: Long,
    val refundedMinor: Long,
    /** Refund rows with status `REFUNDED`. */
    val refundCount: Long,
    val currency: String,
    /** Paid time; for a failed attempt the time it was closed. */
    val occurredAt: Instant,
    /** Null for a failed attempt. */
    val paidAt: Instant?,
    val clinicId: Long?,
    val clinicName: String?,
    val clinicTimeZone: String?,
    val appointmentId: Long?,
    val appointmentStartAt: Instant?,
    val serviceTitle: String?,
    val isVideo: Boolean?,
    val refundRequired: Boolean?,
    val patientId: Long?,
    val patientName: String?,
    val doctorId: Long?,
    val doctorName: String?,
    val doctorAvatarPath: String?,
    val confirmedByUserId: Long?,
    val confirmedByName: String?,
    /** The desk's free-text reference (clinic lines). */
    val reference: String?,
    /** The desk note (clinic lines). Never shown to the patient. */
    val note: String?,
    val hasReceipt: Boolean,
) {
    val collectedMinor: Long get() = amountMinor - refundedMinor
    val ref: String get() = "PAY-$number"

    /** A refund is owed: the visit is marked `refund_required` and this line, not a failed attempt, still holds money. */
    val refundDue: Boolean get() = refundRequired == true && collectedMinor > 0 && status != PaymentLineStatus.FAILED
}

data class PaymentRefundLine(
    val id: Long,
    val amountMinor: Long,
    val currency: String,
    val route: String,
    val status: String,
    val reasonCode: String?,
    val note: String?,
    val createdAt: Instant,
    val byUserId: Long,
    val byName: String?,
)

/** Totals of one currency. Nothing is ever added across currencies. */
data class PaymentTotals(val currency: String, val paymentCount: Long, val grossMinor: Long, val refundedMinor: Long) {
    val collectedMinor: Long get() = grossMinor - refundedMinor
}

private val PATIENT_VISIBLE_REASONS = setOf("VISIT_CANCELLED", "SERVICE_NOT_PROVIDED", "OVERCHARGE")

/** The refund reason a patient may see (payment detail and inbox item); null for every other code. */
fun patientVisibleReason(code: String?): String? = code?.takeIf { it in PATIENT_VISIBLE_REASONS }
