package com.shifa.patients.domain

import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.math.BigDecimal
import java.time.Instant

@Entity
@Table(
    name = "patient_wearable_samples",
    uniqueConstraints = [
        UniqueConstraint(
            name = "patient_wearable_samples_identity",
            columnNames = ["patient_id", "type", "start_time", "source"],
        ),
    ],
)
class PatientWearableSample(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "patient_id", nullable = false)
    val patient: PatientProfile,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    val type: WearableSampleType,

    @Column(nullable = false, precision = 14, scale = 4)
    var value: BigDecimal,

    @Column(nullable = false, length = 32)
    var unit: String,

    @Column(name = "start_time", nullable = false)
    val startTime: Instant,

    @Column(name = "end_time", nullable = false)
    var endTime: Instant,

    @Convert(converter = WearableSampleSourceConverter::class)
    @Column(nullable = false, length = 32)
    val source: WearableSampleSource,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = Instant.now(),
)
