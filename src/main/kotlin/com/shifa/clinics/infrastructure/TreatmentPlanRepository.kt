package com.shifa.clinics.infrastructure

import com.shifa.clinics.domain.TreatmentPlan
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.OffsetDateTime
import java.util.Optional

interface TreatmentPlanRepository : JpaRepository<TreatmentPlan, Long> {
    /** Row lock: desk payments on one plan run one after the other (DeskPaymentService). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM TreatmentPlan p WHERE p.id = :id")
    fun findByIdForUpdate(@Param("id") id: Long): Optional<TreatmentPlan>
    fun findByClinic_IdAndPatient_IdOrderByCreatedAtDesc(clinicId: Long, patientId: Long): List<TreatmentPlan>

    fun findByClinic_IdOrderByUpdatedAtDescIdDesc(clinicId: Long): List<TreatmentPlan>

    fun findByClinic_IdAndStatus(clinicId: Long, status: TreatmentPlan.Status): List<TreatmentPlan>

    fun findByStatusIn(statuses: List<TreatmentPlan.Status>): List<TreatmentPlan>

    /** Active plans with balance due and outside minimum (1-day) payment-reminder cooldown. */
    @Query(
        """
        SELECT tp FROM TreatmentPlan tp
        JOIN FETCH tp.patient
        WHERE tp.status IN :statuses
          AND tp.remainingAmountMinor > 0
          AND (tp.lastPaymentReminderSentAt IS NULL
               OR tp.lastPaymentReminderSentAt < :earliestEligible)
        """
    )
    fun findActivePlansEligibleForPaymentReminder(
        @Param("statuses") statuses: List<TreatmentPlan.Status>,
        @Param("earliestEligible") earliestEligible: OffsetDateTime,
    ): List<TreatmentPlan>

    fun findByClinic_IdAndRemainingAmountMinorGreaterThan(clinicId: Long, amount: Long): List<TreatmentPlan>

    @org.springframework.data.jpa.repository.Query(
        """
        SELECT p FROM TreatmentPlan p
        WHERE p.clinic.id = :clinicId AND p.patient.id = :patientId
          AND p.planKind = :planKind
          AND p.status <> 'CANCELLED'
        ORDER BY p.createdAt DESC
        """
    )
    fun findActiveVisitPlansForPatient(
        clinicId: Long,
        patientId: Long,
        planKind: TreatmentPlan.PlanKind,
    ): List<TreatmentPlan>

    @Query(
        """SELECT COUNT(tp) FROM TreatmentPlan tp WHERE tp.attendingDoctor IS NOT NULL
           AND tp.attendingDoctor.id = :doctorId AND tp.createdAt >= :start AND tp.createdAt < :endExclusive"""
    )
    fun countByAttendingDoctorInDateRange(
        @Param("doctorId") doctorId: Long,
        @Param("start") start: OffsetDateTime,
        @Param("endExclusive") endExclusive: OffsetDateTime,
    ): Long

    @Query("""
        SELECT COUNT(tp) FROM TreatmentPlan tp WHERE tp.attendingDoctor IS NOT NULL AND tp.attendingDoctor.id = :doctorId
    """)
    fun countByAttendingDoctorAllTime(@Param("doctorId") doctorId: Long): Long

    @Query("SELECT MAX(p.updatedAt) FROM TreatmentPlan p WHERE p.attendingDoctor IS NOT NULL AND p.attendingDoctor.id = :doctorId")
    fun findMaxUpdatedAtByAttendingDoctorId(@Param("doctorId") doctorId: Long): OffsetDateTime?

    @Query("""
        SELECT tp FROM TreatmentPlan tp WHERE tp.attendingDoctor IS NOT NULL AND tp.attendingDoctor.id = :doctorId
        AND tp.createdAt >= :start AND tp.createdAt < :endExclusive""")
    fun listByAttendingDoctorCreatedBetween(
        @Param("doctorId") doctorId: Long,
        @Param("start") start: OffsetDateTime,
        @Param("endExclusive") endExclusive: OffsetDateTime,
    ): List<TreatmentPlan>
}
