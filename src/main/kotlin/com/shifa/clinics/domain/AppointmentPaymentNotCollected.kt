package com.shifa.clinics.domain

import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.User
import jakarta.persistence.*
import java.time.OffsetDateTime

/** "Not collected" (D6): the visit leaves the approvals queue; no money, `payment_status` unchanged. Insert-only, one per visit. */
@Entity
@Table(name = "appointment_payment_not_collected")
class AppointmentPaymentNotCollected(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "appointment_id", nullable = false, updatable = false)
    val appointment: Appointment,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "clinic_id", nullable = false, updatable = false)
    val clinic: Clinic,

    @Column(nullable = false, length = 300, updatable = false)
    val reason: String,

    @Column(name = "expected_amount_minor", updatable = false)
    val expectedAmountMinor: Long? = null,

    @Column(length = 3, updatable = false)
    val currency: String? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "created_by_user_id", updatable = false)
    val createdByUser: User? = null,

    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),
)
