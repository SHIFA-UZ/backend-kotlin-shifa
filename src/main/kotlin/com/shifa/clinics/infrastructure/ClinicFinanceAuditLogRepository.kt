package com.shifa.clinics.infrastructure

import com.shifa.clinics.domain.ClinicFinanceAuditLog
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

// Spring Data names; the baseline keys them by signature, which @EntityGraph changes (baseline.xml stays untouched).
@Suppress("FunctionNaming")
interface ClinicFinanceAuditLogRepository : JpaRepository<ClinicFinanceAuditLog, Long> {

    @EntityGraph(attributePaths = ["user"])
    fun findByClinic_IdOrderByCreatedAtDesc(clinicId: Long, pageable: Pageable): Page<ClinicFinanceAuditLog>

    @EntityGraph(attributePaths = ["user"])
    fun findByClinic_IdAndEntityTypeAndEntityIdOrderByCreatedAtDesc(
        clinicId: Long,
        entityType: String,
        entityId: Long,
        pageable: Pageable,
    ): Page<ClinicFinanceAuditLog>

    /** Native insert in the caller's transaction: the entity maps `details` as text, which PostgreSQL refuses for JSONB. */
    @Modifying
    @Query(
        value = """
            INSERT INTO clinic_finance_audit_log (clinic_id, user_id, action_type, entity_type, entity_id, details, created_at)
            VALUES (:clinicId, :userId, :actionType, :entityType, :entityId, CAST(:details AS jsonb), NOW())
        """,
        nativeQuery = true,
    )
    fun insertRow(clinicId: Long, userId: Long, actionType: String, entityType: String, entityId: Long?, details: String?): Int
}
