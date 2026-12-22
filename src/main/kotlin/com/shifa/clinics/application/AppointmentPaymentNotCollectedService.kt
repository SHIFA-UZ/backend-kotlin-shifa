package com.shifa.clinics.application

import com.shifa.appointments.application.Appointments
import com.shifa.appointments.domain.Appointment
import com.shifa.auth.application.Users
import com.shifa.clinics.domain.AppointmentPaymentNotCollected
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.infrastructure.AppointmentPaymentNotCollectedRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.Clock
import java.time.OffsetDateTime

/** A visit's "not collected" mark, read inside the transaction (the user behind it is lazy). */
data class NotCollectedMark(
    val appointmentId: Long,
    val clinicId: Long,
    val reason: String,
    val expectedAmountMinor: Long?,
    val currency: String?,
    val markedAt: OffsetDateTime,
    val markedByUserId: Long?,
    val markedByName: String?,
)

/**
 * "Not collected" (D6): the desk says a pay-in-clinic visit's money was not taken. One insert-only row and one audit
 * row; the visit keeps `PAY_IN_CLINIC`, no ledger row, no notification. A later confirm supersedes the mark.
 */
@Service
class AppointmentPaymentNotCollectedService(
    private val appointments: Appointments,
    private val clinicVisits: ClinicVisits,
    private val clinicAccess: ClinicAccessService,
    private val financeAccess: ClinicFinanceAccessService,
    private val users: Users,
    private val marks: AppointmentPaymentNotCollectedRepository,
    private val paymentsRepo: TreatmentPlanPaymentRepository,
    private val audit: ClinicFinanceAuditService,
    private val actorNames: ClinicActorNames,
    private val clock: Clock,
) {

    @Transactional
    fun mark(principal: Any, clinicId: Long, appointmentId: Long, reason: String): NotCollectedMark {
        // Kotlin's trim also drops Unicode spaces (U+00A0) that @NotBlank lets through: never store an empty reason.
        val text = reason.trim()
        if (text.isEmpty()) blankReason()
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId) // G1
        financeAccess.assertCanConfirmPayments(principal, clinicId) // G2
        val actor = users.findById(clinicAccess.resolveBookingActorUserId(principal)).orElse(null) // G3
            ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        val appointment = appointments.findByIdForUpdate(appointmentId).orElse(null) // G4: the visit's row lock
            ?.takeIf { clinicVisits.isClinicVisit(it, clinicId) }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found")
        assertMarkable(appointment, clinicId) // G5 to G7

        marks.findByAppointment_Id(appointment.id)?.let { existing ->
            // A repeat by the same clinic answers the first mark; another clinic's mark is never shown (shared clinic rule).
            if (existing.clinic.id != clinicId) notConfirmable("MARKED_BY_ANOTHER_CLINIC")
            return existing.toMark()
        }
        val currency = appointment.paymentCurrency?.trim()?.uppercase()
        val row = marks.save(
            AppointmentPaymentNotCollected(
                appointment = appointment,
                clinic = requireNotNull(appointment.doctor.practiceClinic), // G4 passed: the practice clinic is this clinic
                reason = text,
                expectedAmountMinor = appointment.paymentAmountMinor,
                currency = currency,
                createdByUser = actor,
                createdAt = OffsetDateTime.now(clock),
            ),
        )
        // The reason stays out of the audit details: it may name the patient.
        audit.record(
            clinicId, actor.id, "MARK_NOT_COLLECTED", "APPOINTMENT", appointment.id,
            mapOf("expectedAmountMinor" to appointment.paymentAmountMinor, "currency" to currency),
        )
        return row.toMark()
    }

    private fun AppointmentPaymentNotCollected.toMark() = NotCollectedMark(
        appointmentId = appointment.id,
        clinicId = clinic.id,
        reason = reason,
        expectedAmountMinor = expectedAmountMinor,
        currency = currency,
        markedAt = createdAt,
        markedByUserId = createdByUser?.id,
        markedByName = actorNames.displayName(createdByUser),
    )

    private fun assertMarkable(appointment: Appointment, clinicId: Long) {
        if (appointment.paymentStatus == Appointment.PaymentStatus.PAID) {
            alreadyConfirmed(appointment.id, clinicId)
        }
        if (!AppointmentPaymentRules.awaitsPayment(appointment)) {
            notConfirmable(
                when {
                    appointment.paymentStatus != Appointment.PaymentStatus.PAY_IN_CLINIC -> "NOT_PAY_IN_CLINIC"
                    appointment.status !in AppointmentPaymentRules.OPEN_VISIT_STATUSES -> "VISIT_NOT_OPEN"
                    else -> "NO_PRICE"
                },
            )
        }
        val clinic = requireNotNull(appointment.doctor.practiceClinic)
        if (!AppointmentPaymentRules.visitDayReached(appointment, clinic, clock)) {
            tooEarly(appointment, clinic)
        }
    }

    /** The body the bean-validation handler gives a blank field. */
    private fun blankReason(): Nothing = throw CodedStatusException(
        HttpStatus.BAD_REQUEST, "Validation failed", ErrorCode.VALIDATION, extra = mapOf("errors" to mapOf("reason" to "must not be blank")),
    )

    // Same bodies as the confirm route (BE-W6). ponytail: copied, not shared, because confirm is built beside this
    // package; move the three helpers into one place once both are merged.
    private fun alreadyConfirmed(appointmentId: Long, clinicId: Long): Nothing {
        val settlement = paymentsRepo.findSettlementByAppointmentId(appointmentId)
        val extra = mutableMapOf<String, Any>("paymentChannel" to if (settlement != null) "CLINIC" else "APP")
        // A clinic is told the reference only of a settlement it holds (shared clinic rule).
        settlement?.takeIf { it.plan.clinic.id == clinicId }
            ?.let { AppointmentPaymentRules.paymentRef(it.paymentNumber) }
            ?.let { extra["paymentRef"] = it }
        throw CodedStatusException(HttpStatus.CONFLICT, "Payment is already confirmed", ErrorCode.PAYMENT_ALREADY_CONFIRMED, extra = extra)
    }

    private fun notConfirmable(reason: String): Nothing = throw CodedStatusException(
        HttpStatus.CONFLICT, "This visit cannot take a clinic payment", ErrorCode.PAYMENT_NOT_CONFIRMABLE,
        extra = mapOf("reason" to reason),
    )

    private fun tooEarly(appointment: Appointment, clinic: Clinic): Nothing = throw CodedStatusException(
        HttpStatus.CONFLICT, "Payment can be confirmed from the day of the visit", ErrorCode.PAYMENT_TOO_EARLY,
        extra = mapOf(
            "visitDay" to AppointmentPaymentRules.clinicDay(appointment.startAt, clinic).toString(),
            "today" to AppointmentPaymentRules.today(clinic, clock).toString(),
            "timeZone" to AppointmentPaymentRules.zoneOf(clinic).id,
        ),
    )
}
