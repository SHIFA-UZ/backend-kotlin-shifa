package com.shifa.clinics.infrastructure

import com.shifa.clinics.domain.AppointmentPaymentNotCollected
import org.springframework.data.jpa.repository.JpaRepository

@Suppress("FunctionNaming")
interface AppointmentPaymentNotCollectedRepository : JpaRepository<AppointmentPaymentNotCollected, Long> {
    fun findByAppointment_Id(appointmentId: Long): AppointmentPaymentNotCollected?

    fun findByAppointment_IdIn(appointmentIds: Collection<Long>): List<AppointmentPaymentNotCollected>
}
