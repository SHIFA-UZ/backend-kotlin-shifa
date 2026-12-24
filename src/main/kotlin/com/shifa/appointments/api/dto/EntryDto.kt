package com.shifa.appointments.api.dto


data class EntryDto(
    val type: String, // FREE_SLOT | APPOINTMENT | BLOCKED
    val startAt: String, // ISO 8601 UTC
    val endAt: String,
    val appointmentId: Long? = null,
    val blockId: Long? = null,
    val blockReason: String? = null,
    val patientId: Long? = null,
    val patientName: String? = null,
    val patientPhotoUrl: String? = null,
    val location: String? = null,
    val reason: String? = null,
    val status: String? = null, // Appointment status: CONFIRMED, COMPLETED, CANCELLED, REQUESTED
    val paymentStatus: String? = null, // For video payment visibility in doctor calendar
    val signatureRequested: Boolean = false,
    val patientSignedAt: String? = null, // ISO when patient signed
    /** Which practice location this slot/appointment belongs to (null for video/legacy). */
    val locationId: Long? = null,
    val locationLabel: String? = null,
    val briefingStatus: String? = null,
    val attachmentCount: Int = 0,
    /** APPOINTMENT entries: whether it is a video visit; null for the other types. */
    val isVideo: Boolean? = null,
    /** APPOINTMENT entries: paid, then cancelled; staff owe the patient a refund by hand. */
    val refundRequired: Boolean = false,
    // APPOINTMENT entries, payment facts (BE-W10). Snapshot of the booking:
    val paymentType: String? = null,
    val serviceId: Long? = null,
    val serviceTitle: String? = null,
    val paymentAmountMinor: Long? = null,
    val paymentCurrency: String? = null,
    /** The clinic whose Finances holds the visit's payment; with no payment, the clinic that may confirm it; else null. */
    val clinicId: Long? = null,
    /** `CLINIC` (confirmed at the desk) or `APP` (paid online); null while unpaid. */
    val paymentChannel: String? = null,
    /** `PAY-n` of that payment. */
    val paymentRef: String? = null,
    val paymentNumber: Long? = null,
    /** When the payment was made, UTC ISO 8601. */
    val paidAt: String? = null,
    /** Marked "not collected" by the visit's clinic and not paid since. */
    val paymentNotCollected: Boolean = false,
    /** The server's answer to "may this user confirm the payment now" (role, visit state, visit day). */
    val canConfirmPayment: Boolean = false,
)
