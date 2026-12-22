package com.shifa.clinics.infrastructure

import com.shifa.clinics.domain.TreatmentPlan
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import org.springframework.stereotype.Repository
import java.util.Optional

interface TreatmentPlanRepositoryCustom {
    /**
     * Row lock, then the row as it is now. A locking query hands back the instance already in the persistence context
     * unchanged, so the state is re-read under the lock; otherwise a status committed by another transaction meanwhile
     * would be written back stale by the next save of the plan (same rule as `Appointments.findByIdForUpdate`).
     */
    fun findByIdForUpdate(id: Long): Optional<TreatmentPlan>
}

@Repository
class TreatmentPlanRepositoryImpl(private val em: EntityManager) : TreatmentPlanRepositoryCustom {
    override fun findByIdForUpdate(id: Long): Optional<TreatmentPlan> = Optional.ofNullable(
        em.createQuery("SELECT p FROM TreatmentPlan p WHERE p.id = :id", TreatmentPlan::class.java)
            .setParameter("id", id)
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .resultList
            .firstOrNull()
            ?.also { em.refresh(it) },
    )
}
