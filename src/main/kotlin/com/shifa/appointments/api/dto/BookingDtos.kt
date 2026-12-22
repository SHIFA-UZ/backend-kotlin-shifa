package com.shifa.appointments.api.dto

/** startAt: ISO 8601 UTC (e.g. 2026-02-12T13:00:00Z). No timezone guessing. */
data class BookReq(
    val startAt: String,
    val slotMinutes: Int,
    val patientId: Long?,
    val location: String?,
    val reason: String?,
    val isVideo: Boolean,
    /** Optional structured location FK. Required when doctor has multiple locations and !isVideo. */
    val locationId: Long? = null,
    /** Calendar doctor receiving the booking (defaults to authenticated doctor). */
    val resourceDoctorId: Long? = null,
    /** Optional: the earlier appointment of the same patient this visit follows up (400 otherwise). */
    val followUpOf: Long? = null,
    /** Optional (D7): a doctor service of the booked doctor. A price above 0 makes the visit pay-in-clinic. Not with [catalogItemId]. */
    val serviceId: Long? = null,
    /** Optional (D7): a clinic catalogue item (`catalog:<id>` of plan-services) that the booked doctor offers. Not with [serviceId]. */
    val catalogItemId: Long? = null,
)

/** startAt/endAt: ISO 8601 UTC. */
data class ApptDto(
    val id: Long?,
    val startAt: String,
    val endAt: String,
    val patientId: Long?,
    val patientName: String,
    val location: String,
    val reason: String?,
    val status: String,
    val locationId: Long? = null,
    val locationLabel: String? = null,
    val followUpOf: Long? = null,
    /** D7 snapshot of the booked service; the server's price, not the form's preview. */
    val serviceId: Long? = null,
    val serviceTitle: String? = null,
    /** `PAY_IN_CLINIC` for a priced service, else `NOT_REQUIRED`. */
    val paymentStatus: String? = null,
    val paymentAmountMinor: Long? = null,
    val paymentCurrency: String? = null,
)
