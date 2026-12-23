package com.shifa.clinics.infrastructure

import com.shifa.clinics.domain.ClinicPaymentReceipt
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

@Suppress("FunctionNaming")
interface ClinicPaymentReceiptRepository : JpaRepository<ClinicPaymentReceipt, Long> {
    @EntityGraph(attributePaths = ["payment"])
    fun findFirstByPayment_IdOrderByIdDesc(paymentId: Long): ClinicPaymentReceipt?

    @EntityGraph(attributePaths = ["payment"])
    fun findByPayment_IdIn(paymentIds: Collection<Long>): List<ClinicPaymentReceipt>

    /** The payments among [paymentIds] that have at least one receipt (ids only, one each). */
    @Query("SELECT DISTINCT r.payment.id FROM ClinicPaymentReceipt r WHERE r.payment.id IN :paymentIds")
    fun findPaymentIdsWithReceipt(@Param("paymentIds") paymentIds: Collection<Long>): List<Long>
}
