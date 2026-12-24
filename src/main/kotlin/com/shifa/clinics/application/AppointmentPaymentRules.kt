package com.shifa.clinics.application

import com.shifa.appointments.domain.Appointment
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.ClinicMembership
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.domain.TreatmentPlanPayment.PaymentMethod
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.springframework.http.HttpStatus
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/** Pure rules shared by confirm, "not collected", the approvals queue and the appointment payment facts. */
object AppointmentPaymentRules {
    val OPEN_VISIT_STATUSES = setOf(Appointment.Status.CONFIRMED, Appointment.Status.IN_PROGRESS, Appointment.Status.COMPLETED)
    val DESK_METHODS = setOf(PaymentMethod.CASH, PaymentMethod.CARD_EXTERNAL, PaymentMethod.TRANSFER)
    private val FALLBACK_ZONE: ZoneId = ZoneId.of("Asia/Tashkent")
    private val PAYMENT_REF = Regex("(?i)(?:#?PAY-)?(\\d{1,18})")

    fun zoneOf(clinic: Clinic): ZoneId = runCatching { ZoneId.of(clinic.timeZone) }.getOrDefault(FALLBACK_ZONE)

    fun clinicDay(instant: Instant, clinic: Clinic): LocalDate = instant.atZone(zoneOf(clinic)).toLocalDate()

    fun today(clinic: Clinic, clock: Clock): LocalDate = LocalDate.now(clock.withZone(zoneOf(clinic)))

    /**
     * A visit is this clinic's visit when the doctor's practice clinic is this clinic and either (a) the doctor's
     * membership of this clinic began at or before the visit was created, or (b) no membership of another clinic did.
     * [doctorMemberships] = every membership row of the doctor's user, of every clinic, active or not. A visit saved in
     * this transaction (no `createdAt` yet) counts as created [now].
     */
    fun isClinicVisit(appointment: Appointment, clinicId: Long, doctorMemberships: Collection<ClinicMembership>, now: OffsetDateTime): Boolean {
        if (appointment.doctor.practiceClinic?.id != clinicId) return false
        val createdAt = appointment.createdAt ?: now
        val began = doctorMemberships.filter { !it.createdAt.isAfter(createdAt) }
        return began.isEmpty() || began.any { it.clinic.id == clinicId }
    }

    /** Pay-in-clinic, an open visit, and a price: an amount above 0 and a currency. */
    fun awaitsPayment(appointment: Appointment): Boolean =
        appointment.paymentStatus == Appointment.PaymentStatus.PAY_IN_CLINIC &&
            appointment.status in OPEN_VISIT_STATUSES &&
            (appointment.paymentAmountMinor ?: 0) > 0 &&
            !appointment.paymentCurrency.isNullOrBlank()

    /** D14: from the visit's day (clinic time zone) onward, never for a future visit. */
    fun visitDayReached(appointment: Appointment, clinic: Clinic, clock: Clock): Boolean =
        !clinicDay(appointment.startAt, clinic).isAfter(today(clinic, clock))

    fun paymentRef(number: Long?): String? = number?.let { "PAY-$it" }

    /** "PAY-12", "pay-12", "12", "#PAY-12" (spaces around allowed) → 12; anything else → null. */
    fun parsePaymentRef(text: String): Long? = PAYMENT_REF.matchEntire(text.trim())?.groupValues?.get(1)?.toLongOrNull()

    // Gates G5 to G7 and their 409 bodies, shared by confirm and "not collected".

    /** G5 then G6. [settlement] (the visit's settlement row) is read only for a PAID visit. */
    fun assertAwaitsPayment(appointment: Appointment, clinicId: Long, settlement: () -> TreatmentPlanPayment?) {
        if (appointment.paymentStatus == Appointment.PaymentStatus.PAID) alreadyConfirmed(settlement(), clinicId)
        if (!awaitsPayment(appointment)) {
            notConfirmable(
                when {
                    appointment.paymentStatus != Appointment.PaymentStatus.PAY_IN_CLINIC -> "NOT_PAY_IN_CLINIC"
                    appointment.status !in OPEN_VISIT_STATUSES -> "VISIT_NOT_OPEN"
                    else -> "NO_PRICE"
                },
            )
        }
    }

    /** G7. */
    fun assertVisitDayReached(appointment: Appointment, clinic: Clinic, clock: Clock) {
        if (!visitDayReached(appointment, clinic, clock)) tooEarly(appointment, clinic, clock)
    }

    /** G5. [settlement] = the visit's settlement row, if any; a clinic is told the reference only of a settlement it holds. */
    fun alreadyConfirmed(settlement: TreatmentPlanPayment?, clinicId: Long): Nothing {
        val extra = mutableMapOf<String, Any>("paymentChannel" to if (settlement != null) "CLINIC" else "APP")
        settlement?.takeIf { it.plan.clinic.id == clinicId }
            ?.let { paymentRef(it.paymentNumber) }
            ?.let { extra["paymentRef"] = it }
        throw CodedStatusException(HttpStatus.CONFLICT, "Payment is already confirmed", ErrorCode.PAYMENT_ALREADY_CONFIRMED, extra = extra)
    }

    /** G6 (and "marked by another clinic"). */
    fun notConfirmable(reason: String): Nothing = throw CodedStatusException(
        HttpStatus.CONFLICT, "This visit cannot take a clinic payment", ErrorCode.PAYMENT_NOT_CONFIRMABLE,
        extra = mapOf("reason" to reason),
    )

    /** G7 (D14). */
    fun tooEarly(appointment: Appointment, clinic: Clinic, clock: Clock): Nothing = throw CodedStatusException(
        HttpStatus.CONFLICT, "Payment can be confirmed from the day of the visit", ErrorCode.PAYMENT_TOO_EARLY,
        extra = mapOf(
            "visitDay" to clinicDay(appointment.startAt, clinic).toString(),
            "today" to today(clinic, clock).toString(),
            "timeZone" to zoneOf(clinic).id,
        ),
    )
}
