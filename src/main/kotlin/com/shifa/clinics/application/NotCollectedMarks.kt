package com.shifa.clinics.application

import com.shifa.clinics.infrastructure.AppointmentPaymentNotCollectedRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** The door to "not collected" marks (D6) for this and other features. */
@Service
class NotCollectedMarks(private val repo: AppointmentPaymentNotCollectedRepository) {
    /** Appointment id → id of the clinic that marked it. */
    @Transactional(readOnly = true)
    fun markedAmong(appointmentIds: Collection<Long>): Map<Long, Long> =
        if (appointmentIds.isEmpty()) emptyMap()
        else repo.findByAppointment_IdIn(appointmentIds).associate { it.appointment.id to it.clinic.id }
}
