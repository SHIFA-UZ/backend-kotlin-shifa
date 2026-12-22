package com.shifa.appointments.application

import com.shifa.appointments.domain.Appointment
import com.shifa.clinics.application.AppointmentPaymentRules
import com.shifa.clinics.application.ClinicFinanceAccessService
import com.shifa.clinics.application.ClinicVisits
import com.shifa.clinics.application.NotCollectedMarks
import com.shifa.clinics.application.TreatmentPlanPayments
import com.shifa.payments.application.AppointmentOnlinePayments
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant

/** The payment facts of one visit on the doctor-side answers (BE-W10). Channel values: `APP`, `CLINIC`. */
data class PaymentFacts(
    /** The clinic that holds the visit's payment, else (no payment) the clinic of the shared clinic rule. */
    val clinicId: Long?,
    val paymentChannel: String?,
    val paymentRef: String?,
    val paymentNumber: Long?,
    val paidAt: Instant?,
    val paymentNotCollected: Boolean,
    /** True exactly when the confirm route would accept the visit from this user now. */
    val canConfirmPayment: Boolean,
)

@Service
@Transactional(readOnly = true)
class AppointmentPaymentFacts(
    private val settlements: TreatmentPlanPayments,
    private val notCollected: NotCollectedMarks,
    private val onlinePayments: AppointmentOnlinePayments,
    private val clinicVisits: ClinicVisits,
    private val financeAccess: ClinicFinanceAccessService,
    private val clock: Clock,
) {

    /**
     * Appointment id → facts, for the visits with a price (no entry for the others). For the whole list: one settlement
     * query, one not-collected query, at most one online-payment query, one membership query, and one role lookup per
     * distinct clinic with a confirmable visit. No query when no visit has a price. Call it inside the caller's
     * transaction: the practice clinic (for its time zone) is the doctor's lazy association.
     */
    fun factsFor(appointments: Collection<Appointment>, principal: Any): Map<Long, PaymentFacts> {
        val priced = appointments.filter { (it.paymentAmountMinor ?: 0) > 0 }
        if (priced.isEmpty()) return emptyMap()
        val ids = priced.map { it.id }
        val settlementOf = settlements.findSettlementsByAppointmentIds(ids)
            .mapNotNull { s -> s.linkedAppointment?.id?.let { it to s } }.toMap()
        val marks = notCollected.markedAmong(ids)
        val onlineIds = priced.filter { it.paymentStatus in PAID_OR_REFUNDED && it.id !in settlementOf }.map { it.id }
        val online = onlinePayments.paidByAppointmentIds(onlineIds)
        val ruleClinicOf = clinicVisits.clinicIdsOf(priced)
        val awaiting = priced.filter { it.id !in settlementOf && AppointmentPaymentRules.awaitsPayment(it) }.map { it.id }.toSet()
        val mayConfirmIn = awaiting.mapNotNull { ruleClinicOf[it] }.toSet().filter { financeAccess.mayConfirmPayments(principal, it) }

        return priced.associate { a ->
            val settlement = settlementOf[a.id]
            val paid = online[a.id]
            val ruleClinicId = ruleClinicOf[a.id]
            val number = settlement?.paymentNumber ?: paid?.paymentNumber
            a.id to PaymentFacts(
                // Not the doctor's clinic of today for a paid visit: the clinic that holds the payment, or none.
                clinicId = when {
                    settlement != null -> settlement.plan.clinic.id
                    // A paid visit whose payment has no clinic, or no payment row at all: no clinic holds it.
                    a.paymentStatus in PAID_OR_REFUNDED -> paid?.clinicId
                    else -> ruleClinicId
                },
                paymentChannel = if (settlement != null) "CLINIC" else paid?.let { "APP" },
                paymentRef = AppointmentPaymentRules.paymentRef(number),
                paymentNumber = number,
                paidAt = settlement?.recordedAt?.toInstant() ?: paid?.paidAt,
                paymentNotCollected = settlement == null && ruleClinicId != null && marks[a.id] == ruleClinicId,
                // ruleClinicId is the doctor's practice clinic (ClinicVisits.clinicIdsOf).
                canConfirmPayment = a.id in awaiting && ruleClinicId in mayConfirmIn &&
                    a.doctor.practiceClinic?.let { AppointmentPaymentRules.visitDayReached(a, it, clock) } == true,
            )
        }
    }

    private companion object {
        val PAID_OR_REFUNDED = setOf(Appointment.PaymentStatus.PAID, Appointment.PaymentStatus.REFUNDED)
    }
}
