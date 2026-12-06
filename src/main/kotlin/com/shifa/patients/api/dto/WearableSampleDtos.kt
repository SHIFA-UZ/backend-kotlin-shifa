package com.shifa.patients.api.dto

import com.shifa.patients.domain.WearableSampleType
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.Instant

data class WearableSampleRequest(
    @field:NotNull
    val type: WearableSampleType?,

    @field:NotNull
    @field:DecimalMin(value = "0", message = "value must not be negative")
    val value: BigDecimal?,

    @field:NotBlank
    @field:Size(max = 32)
    val unit: String?,

    @field:NotNull
    val startTime: Instant?,

    @field:NotNull
    val endTime: Instant?,

    @field:NotBlank
    @field:Pattern(regexp = "apple_health|health_connect", message = "source must be apple_health or health_connect")
    val source: String?,
) {
    companion object {
        const val MAX_BATCH = 10_000
    }
}

data class WearableSampleSyncResponse(
    /** Samples in the request, including repeats of the same type, startTime, and source. */
    val received: Int,
    /** New rows. A key this patient already stored is not inserted again. */
    val inserted: Int,
    /** Existing rows whose value, unit, or endTime was written again. */
    val updated: Int,
)
