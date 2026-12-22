package com.shifa.clinics.domain

import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.User

import jakarta.persistence.*
import org.hibernate.annotations.Generated
import java.time.OffsetDateTime

@Entity
@Table(name = "treatment_plan_payments")
class TreatmentPlanPayment(    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "plan_id", nullable = false)
    val plan: TreatmentPlan,

    @Column(name = "amount_minor", nullable = false)
    var amountMinor: Long,

    @Column(nullable = false, length = 3)
    var currency: String = "UZS",

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    var method: PaymentMethod,

    @Column(columnDefinition = "TEXT")
    var memo: String? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "financial_record_id")
    var financialRecord: FinancialRecord? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "recorded_by_user_id")
    var recordedByUser: User? = null,

    /** When set, this payment counts toward Finance → By appointment for this visit only (plus pooled share logic). */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "linked_appointment_id")
    var linkedAppointment: Appointment? = null,

    /** When set, this desk ledger row was created from a gateway [com.shifa.payments.domain.Payment]. */
    @Column(name = "online_payment_id")
    var onlinePaymentId: Long? = null,

    @Column(name = "recorded_at", nullable = false)
    val recordedAt: OffsetDateTime = OffsetDateTime.now(),

    /** `PAY-n` number (D5). Set by the database trigger of V139 on insert and read back; null on a copy of an online payment. */
    @Generated
    @Column(name = "payment_number", insertable = false, updatable = false)
    val paymentNumber: Long? = null,

    /** [KIND_APPOINTMENT_SETTLEMENT] for a confirmed pay-in-clinic visit; null for every other row. */
    @Column(length = 32, updatable = false)
    val kind: String? = null,

    /** Free-text reference number the desk typed (D5). */
    @Column(length = 64, updatable = false)
    val reference: String? = null,

    /** Settlement: the service paid for (snapshot at confirm time). */
    @Column(name = "service_id", updatable = false)
    val serviceId: Long? = null,

    @Column(name = "service_title", length = 160, updatable = false)
    val serviceTitle: String? = null,

    /** Settlement: the visit's booked amount when it was confirmed. */
    @Column(name = "expected_amount_minor", updatable = false)
    val expectedAmountMinor: Long? = null,

    /** The instalment item this desk payment collected; unique (V140), so one item is never collected twice. */
    @Column(name = "installment_item_id", updatable = false)
    val installmentItemId: Long? = null,
) {
    companion object {
        const val KIND_APPOINTMENT_SETTLEMENT = "APPOINTMENT_SETTLEMENT"
    }

    enum class PaymentMethod {
        CASH,
        CARD_EXTERNAL,
        TRANSFER,
        WAIVED,
        OTHER,
        /** Patient paid online via Click.uz. */
        CLICK,
        /** Patient paid online via Stripe. */
        STRIPE
    }
}
