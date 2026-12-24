package com.shifa.payments.domain

import jakarta.persistence.*
import java.time.OffsetDateTime

/** `CLINIC`: money handed back at the desk. `CARD` (back through the provider) is reserved and refused in this version. */
enum class RefundRoute { CLINIC, CARD }

/** Only `REFUNDED` is written in this version; the others are reserved for the card route. */
enum class RefundStatus { REQUESTED, IN_TRANSIT, REFUNDED, FAILED }

enum class RefundReason { VISIT_CANCELLED, SERVICE_NOT_PROVIDED, OVERCHARGE, PATIENT_COMPLAINT, OTHER }

/**
 * One refund of a payment line (`payment_refunds`, V146). Insert-only: a correction is a new row. Exactly one parent:
 * an online consultation payment or a clinic settlement row. The cap trigger refuses a sum above the amount paid.
 */
@Entity
@Table(name = "payment_refunds")
class PaymentRefund(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @Column(name = "online_payment_id", updatable = false)
    val onlinePaymentId: Long? = null,

    @Column(name = "ledger_payment_id", updatable = false)
    val ledgerPaymentId: Long? = null,

    @Column(name = "clinic_id", updatable = false)
    val clinicId: Long?,

    @Column(name = "amount_minor", nullable = false, updatable = false)
    val amountMinor: Long,

    @Column(nullable = false, length = 3, updatable = false)
    val currency: String,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16, updatable = false)
    val route: RefundRoute,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16, updatable = false)
    val status: RefundStatus,

    @Enumerated(EnumType.STRING)
    @Column(name = "reason_code", length = 32, updatable = false)
    val reasonCode: RefundReason? = null,

    /** Internal; never shown to the patient, never logged. */
    @Column(columnDefinition = "TEXT", updatable = false)
    val note: String? = null,

    @Column(name = "refunded_by_user_id", nullable = false, updatable = false)
    val refundedByUserId: Long,

    @Column(name = "idempotency_key", nullable = false, length = 128, updatable = false)
    val idempotencyKey: String,

    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),
)
