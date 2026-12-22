package com.shifa.clinics.application

import com.shifa.appointments.application.Appointments
import com.shifa.appointments.domain.Appointment
import com.shifa.auth.application.Users
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.TreatmentPlanCatalogItemRepository
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.clinics.infrastructure.TreatmentPlanRepository
import com.shifa.doctors.application.DoctorServices
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.Clock

/** What the desk sent to confirm a pay-in-clinic visit (BE-W6). [note], [reference] and [serviceKey] are untrimmed. */
data class ConfirmPaymentCommand(
    val amountMinor: Long,
    val method: TreatmentPlanPayment.PaymentMethod,
    val currency: String?,
    val note: String?,
    val reference: String?,
    val serviceKey: String?,
)

/** The settlement written by a confirm, with the ids the answer needs (read inside the transaction). */
data class ConfirmedPayment(
    val payment: TreatmentPlanPayment,
    val treatmentPlanId: Long,
    val clinicId: Long,
    val appointmentId: Long,
    val confirmedByUserId: Long,
    val confirmedByName: String?,
)

/**
 * Turns a pay-in-clinic visit into a paid one: a settlement line and a settlement payment of the amount received in
 * the patient's VISIT plan, the audit row (through the recorder) and `payment_status = PAID`, in one transaction.
 * Lock order: the visit, then the plan. Sends no notification.
 */
@Service
class AppointmentPaymentConfirmationService(
    private val appointments: Appointments,
    private val clinicVisits: ClinicVisits,
    private val clinicAccess: ClinicAccessService,
    private val financeAccess: ClinicFinanceAccessService,
    private val users: Users,
    private val paymentsRepo: TreatmentPlanPaymentRepository,
    private val linesRepo: TreatmentPlanLineRepository,
    private val plans: TreatmentPlanRepository,
    private val catalogItems: TreatmentPlanCatalogItemRepository,
    private val doctorServices: DoctorServices,
    private val visitCharges: VisitChargeService,
    private val deskPayments: DeskPaymentService,
    private val actorNames: ClinicActorNames,
    private val clock: Clock,
) {

    @Transactional
    fun confirm(principal: Any, clinicId: Long, appointmentId: Long, command: ConfirmPaymentCommand): ConfirmedPayment {
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId) // G1
        financeAccess.assertCanConfirmPayments(principal, clinicId) // G2
        val actor = users.findById(clinicAccess.resolveBookingActorUserId(principal)).orElse(null) // G3
            ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        val appointment = appointments.findByIdForUpdate(appointmentId).orElse(null) // G4: the visit's row lock
            ?.takeIf { clinicVisits.isClinicVisit(it, clinicId) }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found")
        assertConfirmable(appointment, clinicId) // G5 to G7 and the settlement backstop

        // awaitsPayment (G6) guaranteed both.
        val visitCurrency = requireNotNull(appointment.paymentCurrency).trim().uppercase()
        val expected = requireNotNull(appointment.paymentAmountMinor)
        val note = command.note?.trim()?.ifEmpty { null }
        assertBody(command, visitCurrency, expected, note)
        val service = serviceOf(command.serviceKey?.trim(), appointment, clinicId)

        val clinic = clinicOf(appointment)
        val plan = visitCharges.visitPlanFor(
            clinic, appointment.patient, appointment.doctor, visitCurrency, appointmentId = appointment.id, forSettlement = true,
        )
        // Plan lock before the line (order: visit, then plan), so a concurrent first confirm of another currency into
        // the same empty plan is seen: the recorder's plan-currency check then refuses the later one (400). ponytail:
        // that rare caller gets a currency refusal instead of a new plan; a retry lands in a fitting plan.
        plans.findByIdForUpdate(plan.id)
        // The line carries the amount received (D6: the difference is not tracked), so the plan's balance is unchanged.
        linesRepo.save(
            TreatmentPlanLine(
                plan = plan,
                catalogItem = null,
                title = (service.title ?: "Appointment payment").take(LINE_TITLE_MAX),
                quantity = 1,
                unitPriceMinor = command.amountMinor,
                discountMinor = 0,
                currency = visitCurrency,
                sortOrder = (linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(plan.id).maxOfOrNull { it.sortOrder } ?: -1) + 1,
                linkedAppointment = appointment,
                status = TreatmentPlanLine.LineStatus.COMPLETED,
                origin = TreatmentPlanLine.ORIGIN_APPOINTMENT_SETTLEMENT,
            ),
        )
        val payment = deskPayments.record(
            DeskPaymentCommand(
                principal = principal, access = DeskPaymentAccess.CONFIRM_ROUTE,
                planId = plan.id, amountMinor = command.amountMinor, currency = visitCurrency, method = command.method,
                memo = note, linkedAppointment = appointment, allowOverpayment = true,
                auditAction = "CONFIRM_APPOINTMENT_PAYMENT",
                settlement = TreatmentPlanFinanceService.SettlementDetails(
                    reference = command.reference?.trim()?.ifEmpty { null },
                    serviceId = service.id,
                    serviceTitle = service.title,
                    expectedAmountMinor = expected,
                ),
            ),
        )
        appointment.paymentStatus = Appointment.PaymentStatus.PAID
        appointments.save(appointment)
        return ConfirmedPayment(payment, plan.id, clinicId, appointment.id, actor.id, actorNames.displayName(actor))
    }

    private fun assertConfirmable(appointment: Appointment, clinicId: Long) {
        if (appointment.paymentStatus == Appointment.PaymentStatus.PAID) {
            alreadyConfirmed(paymentsRepo.findSettlementByAppointmentId(appointment.id), clinicId)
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
        // Backstop: with the V141 trigger a settled visit never reads PAY_IN_CLINIC again; one indexed read.
        paymentsRepo.findSettlementByAppointmentId(appointment.id)?.let { alreadyConfirmed(it, clinicId) }
        val clinic = clinicOf(appointment)
        if (!AppointmentPaymentRules.visitDayReached(appointment, clinic, clock)) {
            tooEarly(appointment, clinic)
        }
    }

    /** The clinic rule (G4) passed, so the practice clinic is the asked clinic. */
    private fun clinicOf(appointment: Appointment): Clinic = requireNotNull(appointment.doctor.practiceClinic)

    private fun assertBody(command: ConfirmPaymentCommand, visitCurrency: String, expected: Long, note: String?) {
        require(command.method in AppointmentPaymentRules.DESK_METHODS) { "Method must be CASH, CARD_EXTERNAL or TRANSFER" }
        val sent = command.currency?.trim()
        if (sent != null && !sent.equals(visitCurrency, ignoreCase = true)) currencyMismatch(visitCurrency)
        if (command.amountMinor != expected && note == null) noteRequired(expected, visitCurrency)
    }

    private data class ChosenService(val id: Long?, val title: String?)

    /** Rule 6: the booked service (no key), or the plan-services row named by [key]. The appointment itself is not changed. */
    private fun serviceOf(key: String?, appointment: Appointment, clinicId: Long): ChosenService {
        key ?: return ChosenService(appointment.serviceId, appointment.serviceTitle)
        val visitDoctorId = appointment.doctor.id
        CATALOG_KEY.matchEntire(key)?.let { m ->
            val item = m.groupValues[1].toLongOrNull()?.let { catalogItems.findById(it).orElse(null) }
                ?.takeIf { it.clinic.id == clinicId } ?: unknownService()
            return ChosenService(doctorServices.findByDoctor_IdAndSourceCatalogItem_Id(visitDoctorId, item.id)?.id, item.title)
        }
        DOCTOR_SERVICE_KEY.matchEntire(key)?.let { m ->
            val doctorId = m.groupValues[1].toLongOrNull() ?: unknownService()
            val svc = m.groupValues[2].toLongOrNull()?.let { doctorServices.findById(it).orElse(null) }
                ?.takeIf { it.doctor.id == doctorId && it.doctor.practiceClinic?.id == clinicId } ?: unknownService()
            return ChosenService(svc.id.takeIf { doctorId == visitDoctorId }, svc.title)
        }
        unknownService()
    }

    private fun unknownService(): Nothing = throw IllegalArgumentException("Selected service not found")

    private fun alreadyConfirmed(settlement: TreatmentPlanPayment?, clinicId: Long): Nothing {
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

    private fun currencyMismatch(visitCurrency: String): Nothing = throw CodedStatusException(
        HttpStatus.BAD_REQUEST, "Payment currency does not match the visit currency", ErrorCode.PAYMENT_CURRENCY_MISMATCH,
        extra = mapOf("planCurrency" to visitCurrency),
    )

    private fun noteRequired(expected: Long, currency: String): Nothing = throw CodedStatusException(
        HttpStatus.BAD_REQUEST, "A note is required when the amount differs from the booked amount", ErrorCode.PAYMENT_NOTE_REQUIRED,
        extra = mapOf("expectedAmountMinor" to expected, "currency" to currency),
    )

    private companion object {
        const val LINE_TITLE_MAX = 255
        val CATALOG_KEY = Regex("catalog:(\\d+)")
        val DOCTOR_SERVICE_KEY = Regex("doctor:(\\d+):service:(\\d+)")
    }
}
