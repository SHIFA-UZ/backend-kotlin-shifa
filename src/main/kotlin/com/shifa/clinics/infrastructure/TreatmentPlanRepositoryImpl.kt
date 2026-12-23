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

    /** As [findByIdForUpdate], but never waits: a row another transaction holds fails at once (`NOWAIT`). */
    fun findByIdForUpdateNoWait(id: Long): Optional<TreatmentPlan>
}

@Repository
class TreatmentPlanRepositoryImpl(private val em: EntityManager) : TreatmentPlanRepositoryCustom {
    override fun findByIdForUpdate(id: Long): Optional<TreatmentPlan> = lock(id, wait = true)

    override fun findByIdForUpdateNoWait(id: Long): Optional<TreatmentPlan> = lock(id, wait = false)

    private fun lock(id: Long, wait: Boolean): Optional<TreatmentPlan> = Optional.ofNullable(
        em.createQuery("SELECT p FROM TreatmentPlan p WHERE p.id = :id", TreatmentPlan::class.java)
            .setParameter("id", id)
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .apply { if (!wait) setHint("jakarta.persistence.lock.timeout", 0) }
            .resultList
            .firstOrNull()
            ?.also { em.refresh(it) },
    )
}
