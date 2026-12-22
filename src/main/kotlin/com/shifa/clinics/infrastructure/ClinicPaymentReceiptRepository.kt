package com.shifa.clinics.infrastructure

import com.shifa.clinics.domain.ClinicPaymentReceipt
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository

@Suppress("FunctionNaming")
interface ClinicPaymentReceiptRepository : JpaRepository<ClinicPaymentReceipt, Long> {
    @EntityGraph(attributePaths = ["payment"])
    fun findFirstByPayment_IdOrderByIdDesc(paymentId: Long): ClinicPaymentReceipt?

    @EntityGraph(attributePaths = ["payment"])
    fun findByPayment_IdIn(paymentIds: Collection<Long>): List<ClinicPaymentReceipt>
}
