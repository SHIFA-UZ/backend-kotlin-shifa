package com.shifa.payments

import com.shifa.ApplicationContextTest
import com.shifa.shared.api.IdempotencyFilter
import com.shifa.shared.security.JwtService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * BE-R2: the route rules for the read side's routes (BE-R3 to BE-R6), proven before their controllers exist. A wrong
 * role gets 403 from the matcher; a right role passes it (today the missing route answers 404, later the use-case
 * answers), so these tests stay true when the controllers arrive. Rolled back; MockMvc runs on the test's thread.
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
class PaymentReadRoutesSecurityIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwt: JwtService

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()
    }

    private fun rolledBack(block: () -> Unit) = TransactionTemplate(tx).executeWithoutResult { status ->
        status.setRollbackOnly()
        block()
    }

    private val fx by lazy { PaymentLedgerFixtures(jdbc) }

    /** A signed token with a session row in the test's transaction. */
    private fun bearer(email: String, role: String): String {
        val userId = fx.userId(email)
        val issued = jwt.generate(userId, email, role)
        jdbc.update("INSERT INTO user_sessions (user_id, token_jti, expires_at) VALUES (?, ?, now() + interval '1 hour')", userId, issued.jti)
        return "Bearer ${issued.token}"
    }

    /** Each route as a factory: a request builder keeps its headers, so every call gets a fresh one. */
    private fun clinicRoutes(): Map<String, () -> MockHttpServletRequestBuilder> {
        val base = "/api/clinics/${fx.seedClinicId()}/finance"
        return mapOf(
            "history" to { get("$base/payment-history") },
            "detail" to { get("$base/payment-history/PAY-1") },
            "insights" to { get("$base/insights") },
            "refund" to {
                post("$base/payment-history/PAY-1/refunds").contentType(MediaType.APPLICATION_JSON).content("""{"amountMinor":1}""")
            },
        )
    }

    private fun patientRoutes(): Map<String, () -> MockHttpServletRequestBuilder> = mapOf(
        "list" to { get("/api/patients/me/payments") },
        "detail" to { get("/api/patients/me/payments/PAY-1") },
        "receipt" to { get("/api/patients/me/payments/PAY-1/receipt") },
    )

    private fun status(request: () -> MockHttpServletRequestBuilder, auth: String): Int =
        mockMvc.perform(request().header("Authorization", auth)).andReturn().response.status

    /** Past the route rule: neither refused (401, 403) nor broken (5xx). */
    private fun passes(status: Int) = status !in setOf(401, 403) && status < 500

    @Test
    fun `clinic accounts pass the rule of the clinic finance read routes and patients are refused`() = rolledBack {
        val allowed = listOf(bearer("seed.doctor1@shifa.dev", "DOCTOR"), bearer("seed.clinicadmin@shifa.dev", "CLINIC_STAFF"))
        val patient = bearer("seed.patient1@shifa.dev", "PATIENT")
        for ((name, route) in clinicRoutes()) {
            allowed.forEach { auth -> assertTrue(passes(status(route, auth)), name) }
            assertEquals(403, status(route, patient), name)
        }
    }

    @Test
    fun `patients pass the rule of their payment routes and clinic accounts are refused`() = rolledBack {
        val patient = bearer("seed.patient1@shifa.dev", "PATIENT")
        val refused = listOf(bearer("seed.doctor1@shifa.dev", "DOCTOR"), bearer("seed.staff@shifa.dev", "CLINIC_STAFF"))
        for ((name, route) in patientRoutes()) {
            assertTrue(passes(status(route, patient)), name)
            refused.forEach { auth -> assertEquals(403, status(route, auth), name) }
        }
    }

    @Test
    fun `the refund route is covered by the idempotency filter and the read routes are not`() {
        assertTrue(IdempotencyFilter.covers("/api/clinics/1/finance/payment-history/PAY-9/refunds"))
        assertFalse(IdempotencyFilter.covers("/api/clinics/1/finance/payment-history/PAY-9"))
        assertFalse(IdempotencyFilter.covers("/api/clinics/1/finance/payment-history/PAY-9/receipt"))
        assertFalse(IdempotencyFilter.covers("/api/clinics/1/finance/payment-history/PAY-9/refunds/1"))
    }
}
