package com.shifa.payments.application

import com.shifa.payments.domain.PaymentKind
import com.shifa.payments.domain.PaymentStatus
import com.shifa.payments.infrastructure.PaymentRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/** A visit's paid (or since refunded) online consultation payment. [clinicId] = `payments.clinic_id`. */
data class OnlinePaid(val paymentId: Long, val paymentNumber: Long?, val paidAt: Instant?, val clinicId: Long?)

/** The door to a visit's online payment for the doctor-side appointment answers (BE-W10). */
@Service
class AppointmentOnlinePayments(private val payments: PaymentRepository) {

    /** Appointment id → its newest paid or refunded consultation payment (by `paidAt`), in one query. */
    @Transactional(readOnly = true)
    fun paidByAppointmentIds(ids: Collection<Long>): Map<Long, OnlinePaid> {
        if (ids.isEmpty()) return emptyMap()
        // Oldest first, so associate keeps the newest per visit.
        return payments.findByAppointmentIdsAndKindAndStatusesOldestFirst(ids, PaymentKind.CONSULTATION, PAID_STATUSES)
            .mapNotNull { p ->
                val appointmentId = p.appointment?.id ?: return@mapNotNull null
                // payments.clinic_id arrives with V145 (BE-R1); BE-R1 fills this from Payment.clinicId
                appointmentId to OnlinePaid(p.id, p.paymentNumber, p.paidAt, clinicId = null)
            }
            .toMap()
    }

    private companion object {
        val PAID_STATUSES = listOf(PaymentStatus.PAID, PaymentStatus.REFUNDED)
    }
}
