package com.shifa.clinics.infrastructure

import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanPayment
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.OffsetDateTime

interface TreatmentPlanPaymentRepository : JpaRepository<TreatmentPlanPayment, Long> {
    fun findByPlan_IdOrderByRecordedAtAsc(planId: Long): List<TreatmentPlanPayment>

    /** Rows of (plan id, sum of amountMinor) for the plans that have payments. */
    @Query("SELECT p.plan.id, SUM(p.amountMinor) FROM TreatmentPlanPayment p WHERE p.plan.id IN :planIds GROUP BY p.plan.id")
    fun sumAmountMinorGroupedByPlan(@Param("planIds") planIds: Collection<Long>): List<Array<Any>>

    fun findByOnlinePaymentId(onlinePaymentId: Long): TreatmentPlanPayment?

    fun existsByInstallmentItemId(installmentItemId: Long): Boolean

    fun findByPaymentNumber(paymentNumber: Long): TreatmentPlanPayment?

    @Query("SELECT p FROM TreatmentPlanPayment p WHERE p.linkedAppointment.id = :appointmentId AND p.kind = 'APPOINTMENT_SETTLEMENT'")
    fun findSettlementByAppointmentId(appointmentId: Long): TreatmentPlanPayment?

    @Query(
        "SELECT p FROM TreatmentPlanPayment p JOIN FETCH p.plan WHERE p.linkedAppointment.id IN :appointmentIds AND p.kind = 'APPOINTMENT_SETTLEMENT'",
    )
    fun findSettlementsByAppointmentIds(appointmentIds: Collection<Long>): List<TreatmentPlanPayment>

    @Query(
        """
        SELECT p FROM TreatmentPlanPayment p JOIN FETCH p.plan tp JOIN FETCH p.linkedAppointment a
        WHERE tp.clinic.id = :clinicId AND p.kind = 'APPOINTMENT_SETTLEMENT' AND p.recordedAt >= :since
        ORDER BY p.recordedAt DESC
        """,
    )
    fun findSettlementsByClinicSince(clinicId: Long, since: OffsetDateTime): List<TreatmentPlanPayment>

    @Query(
        """
        SELECT tpp FROM TreatmentPlanPayment tpp
        WHERE tpp.plan.id IN :planIds
        ORDER BY tpp.plan.id ASC, tpp.recordedAt ASC
        """,
    )
    fun findByPlanIdsOrderByRecordedAtAsc(planIds: Collection<Long>): List<TreatmentPlanPayment>

    @Query(
        """
        SELECT tpp FROM TreatmentPlanPayment tpp
        JOIN tpp.plan tp
        WHERE tp.clinic.id = :clinicId
          AND tp.status IN :statuses
        ORDER BY tpp.recordedAt DESC
        """
    )
    fun findByClinicAndPlanStatuses(
        clinicId: Long,
        statuses: List<TreatmentPlan.Status>,
        pageable: Pageable,
    ): List<TreatmentPlanPayment>

    @Query(
        """
        SELECT tpp FROM TreatmentPlanPayment tpp
        JOIN tpp.plan tp
        WHERE tp.clinic.id = :clinicId
          AND tp.status IN :statuses
          AND tp.patient.id IN :patientIds
        ORDER BY tpp.recordedAt DESC
        """
    )
    fun findByClinicAndPlanStatusesAndPatientIds(
        clinicId: Long,
        statuses: List<TreatmentPlan.Status>,
        patientIds: Collection<Long>,
        pageable: Pageable,
    ): List<TreatmentPlanPayment>

    /** Payments recorded in [from, to) (BE-11). */
    @Query(
        """
        SELECT tpp FROM TreatmentPlanPayment tpp
        JOIN tpp.plan tp
        WHERE tp.clinic.id = :clinicId
          AND tp.status IN :statuses
          AND tpp.recordedAt >= :from AND tpp.recordedAt < :to
        ORDER BY tpp.recordedAt DESC
        """
    )
    fun findByClinicAndPlanStatusesInRange(
        clinicId: Long,
        statuses: List<TreatmentPlan.Status>,
        from: OffsetDateTime,
        to: OffsetDateTime,
        pageable: Pageable,
    ): List<TreatmentPlanPayment>

    @Query(
        """
        SELECT tpp FROM TreatmentPlanPayment tpp
        JOIN tpp.plan tp
        WHERE tp.clinic.id = :clinicId
          AND tp.status IN :statuses
          AND tp.patient.id IN :patientIds
          AND tpp.recordedAt >= :from AND tpp.recordedAt < :to
        ORDER BY tpp.recordedAt DESC
        """
    )
    fun findByClinicAndPlanStatusesAndPatientIdsInRange(
        clinicId: Long,
        statuses: List<TreatmentPlan.Status>,
        patientIds: Collection<Long>,
        from: OffsetDateTime,
        to: OffsetDateTime,
        pageable: Pageable,
    ): List<TreatmentPlanPayment>
}
