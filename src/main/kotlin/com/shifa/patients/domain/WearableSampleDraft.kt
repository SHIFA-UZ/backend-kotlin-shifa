package com.shifa.patients.domain

import java.math.BigDecimal
import java.time.Instant

/** One sample ready to store. Identity is patient + [type] + [startTime] + [source]. */
data class WearableSampleDraft(
    val type: WearableSampleType,
    val value: BigDecimal,
    val unit: String,
    val startTime: Instant,
    val endTime: Instant,
    val source: WearableSampleSource,
)
