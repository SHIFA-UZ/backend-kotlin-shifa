package com.shifa.clinics.application

import com.shifa.appointments.domain.Appointment
import com.shifa.clinics.domain.ClinicMembership
import com.shifa.clinics.infrastructure.ClinicMembershipRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.OffsetDateTime

/** Which clinic a visit belongs to for payment purposes: [AppointmentPaymentRules.isClinicVisit] fed with the doctor's memberships. */
@Service
class ClinicVisits(
    private val memberships: ClinicMembershipRepository,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun isClinicVisit(appointment: Appointment, clinicId: Long): Boolean =
        AppointmentPaymentRules.isClinicVisit(appointment, clinicId, membershipsOf(listOf(appointment)).values.flatten(), now())

    /** Ids of the visits that are [clinicId]'s; one membership query for the list. */
    @Transactional(readOnly = true)
    fun clinicVisitsAmong(appointments: Collection<Appointment>, clinicId: Long): Set<Long> {
        val byUser = membershipsOf(appointments)
        val now = now()
        return appointments.filter { AppointmentPaymentRules.isClinicVisit(it, clinicId, byUser[userIdOf(it)].orEmpty(), now) }
            .map { it.id }.toSet()
    }

    /** The practice clinic's id when the rule holds for it, else null. */
    @Transactional(readOnly = true)
    fun clinicIdOf(appointment: Appointment): Long? = clinicIdsOf(listOf(appointment))[appointment.id]

    /** Appointment id → clinic id, for the visits that belong to their doctor's practice clinic; one membership query. */
    @Transactional(readOnly = true)
    fun clinicIdsOf(appointments: Collection<Appointment>): Map<Long, Long> {
        val byUser = membershipsOf(appointments)
        val now = now()
        return appointments.mapNotNull { a ->
            val clinicId = a.doctor.practiceClinic?.id ?: return@mapNotNull null
            if (AppointmentPaymentRules.isClinicVisit(a, clinicId, byUser[userIdOf(a)].orEmpty(), now)) a.id to clinicId else null
        }.toMap()
    }

    private fun membershipsOf(appointments: Collection<Appointment>): Map<Long, List<ClinicMembership>> {
        val userIds = appointments.map { userIdOf(it) }.toSet()
        if (userIds.isEmpty()) return emptyMap()
        return memberships.findByUserIdIn(userIds).groupBy { it.user.id }
    }

    private fun userIdOf(appointment: Appointment): Long = appointment.doctor.user.id

    private fun now(): OffsetDateTime = OffsetDateTime.now(clock)
}
