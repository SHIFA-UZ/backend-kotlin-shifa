package com.shifa.patients.infrastructure

import com.shifa.patients.domain.WearableSampleDraft
import com.shifa.patients.domain.WearableSampleSource
import com.shifa.patients.domain.WearableSampleType
import java.math.BigDecimal
import java.sql.DriverManager
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.annotation.Transactional

/**
 * The unique key is patient + type + start + source. Same properties as [com.shifa.ApplicationContextTest] so the
 * two classes share one migrated database context.
 */
@SpringBootTest(
    properties = [
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "logging.file.name=build/shifa-backend-test.log",
        "app.dev-seed=true",
        "app.dev-seed-admin-emails=seed.admin@shifa.dev, Seed.Admin2@shifa.dev",
    ],
)
@AutoConfigureMockMvc
@Transactional
class PatientWearableSampleStoreTest {

    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var store: PatientWearableSampleStore

    @Test
    fun `posting the same sample again updates the row`() {
        val patientId = requireNotNull(
            jdbc.queryForObject(
                "INSERT INTO patient_profiles (full_name) VALUES ('Wearable sync') RETURNING id",
                Long::class.java,
            ),
        )
        val start = Instant.parse("2026-11-24T01:00:00Z")
        val first = draft(start, WearableSampleSource.APPLE_HEALTH, "70")
        val inserted = store.upsertAll(patientId, listOf(first))
        assertEquals(WearableSampleUpsertCounts(1, 0), inserted)

        val again = first.copy(value = BigDecimal("72.5000"), unit = "bpm", endTime = start.plusSeconds(90))
        val updated = store.upsertAll(patientId, listOf(again, again.copy(source = WearableSampleSource.HEALTH_CONNECT)))
        assertEquals(WearableSampleUpsertCounts(1, 1), updated)

        assertEquals(
            2L,
            jdbc.queryForObject(
                "SELECT count(*) FROM patient_wearable_samples WHERE patient_id = ?",
                Long::class.java,
                patientId,
            ),
        )
        assertEquals(
            0,
            BigDecimal("72.5000").compareTo(
                jdbc.queryForObject(
                    """
                    SELECT value FROM patient_wearable_samples
                    WHERE patient_id = ? AND source = 'apple_health'
                    """.trimIndent(),
                    BigDecimal::class.java,
                    patientId,
                ),
            ),
        )
    }

    private fun draft(start: Instant, source: WearableSampleSource, value: String) = WearableSampleDraft(
        type = WearableSampleType.HEART_RATE,
        value = BigDecimal(value),
        unit = "count",
        startTime = start,
        endTime = start.plusSeconds(60),
        source = source,
    )

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() {
            val port = System.getenv("DB_PORT") ?: "5433"
            val user = System.getenv("DB_USERNAME") ?: "shifa"
            val password = System.getenv("DB_PASSWORD") ?: "shifa"
            DriverManager.setLoginTimeout(3)
            val reason = try {
                DriverManager.getConnection("jdbc:postgresql://localhost:$port/shifa", user, password).use {
                    it.createStatement().execute("SELECT 1")
                }
                null
            } catch (e: Exception) {
                "PostgreSQL not reachable on localhost:$port as $user: ${e.javaClass.simpleName}"
            }
            if (reason != null && System.getenv("CI") != null) fail("$reason (the CI workflow must provide the database)")
            assumeTrue(reason == null, reason)
        }
    }
}
