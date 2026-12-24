package com.shifa.clinics.domain

import com.shifa.auth.domain.User
import jakarta.persistence.*
import java.time.OffsetDateTime

/** Receipt file of a desk payment (D18). Insert-only: the newest row per payment is the receipt. */
@Entity
@Table(name = "clinic_payment_receipts")
class ClinicPaymentReceipt(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "payment_id", nullable = false, updatable = false)
    val payment: TreatmentPlanPayment,

    /** Storage key under `clinic-receipts/`, a prefix no route serves. */
    @Column(name = "file_path", nullable = false, columnDefinition = "TEXT", updatable = false)
    val filePath: String,

    @Column(name = "content_type", nullable = false, length = 100, updatable = false)
    val contentType: String,

    @Column(name = "size_bytes", nullable = false, updatable = false)
    val sizeBytes: Long,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "uploaded_by_user_id", updatable = false)
    val uploadedByUser: User? = null,

    @Column(name = "uploaded_at", nullable = false, updatable = false)
    val uploadedAt: OffsetDateTime = OffsetDateTime.now(),
)
