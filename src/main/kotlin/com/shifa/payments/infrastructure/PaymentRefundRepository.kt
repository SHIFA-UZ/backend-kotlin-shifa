package com.shifa.payments.infrastructure

import com.shifa.payments.domain.PaymentRefund
import org.springframework.data.jpa.repository.JpaRepository

interface PaymentRefundRepository : JpaRepository<PaymentRefund, Long> {
    /** Backed by the unique index `ux_payment_refunds_actor_key`. */
    fun findByRefundedByUserIdAndIdempotencyKey(refundedByUserId: Long, idempotencyKey: String): PaymentRefund?
}
