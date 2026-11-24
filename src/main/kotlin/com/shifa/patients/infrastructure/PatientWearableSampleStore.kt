package com.shifa.patients.infrastructure

import com.shifa.patients.domain.WearableSampleDraft
import java.sql.Timestamp
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

data class WearableSampleUpsertCounts(val inserted: Int, val updated: Int)

/**
 * Inserts samples, or updates the existing row when the patient already stored that type, start, and source.
 * A repeated manual sync therefore does not add a second row.
 */
@Repository
class PatientWearableSampleStore(private val jdbc: JdbcTemplate) {

    fun upsertAll(patientId: Long, samples: List<WearableSampleDraft>): WearableSampleUpsertCounts {
        var inserted = 0
        var updated = 0
        for (sample in samples) {
            val created = jdbc.queryForObject(
                UPSERT,
                Boolean::class.javaObjectType,
                patientId,
                sample.type.name,
                sample.value,
                sample.unit,
                Timestamp.from(sample.startTime),
                Timestamp.from(sample.endTime),
                sample.source.wire,
            ) ?: error("wearable sample upsert returned no row")
            if (created) inserted++ else updated++
        }
        return WearableSampleUpsertCounts(inserted, updated)
    }

    private companion object {
        // xmax = 0 is the inserted row. A conflict update keeps the existing id and has a non-zero xmax.
        val UPSERT = """
            INSERT INTO patient_wearable_samples
                (patient_id, type, value, unit, start_time, end_time, source, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, now(), now())
            ON CONFLICT (patient_id, type, start_time, source)
            DO UPDATE SET
                value = EXCLUDED.value,
                unit = EXCLUDED.unit,
                end_time = EXCLUDED.end_time,
                updated_at = now()
            RETURNING (xmax = 0)
        """.trimIndent()
    }
}
