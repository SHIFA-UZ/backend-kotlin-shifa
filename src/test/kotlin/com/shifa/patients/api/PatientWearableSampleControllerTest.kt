package com.shifa.patients.api

import com.shifa.auth.domain.Role
import com.shifa.auth.domain.User
import com.shifa.patients.api.dto.WearableSampleSyncResponse
import com.shifa.patients.application.PatientWearableSampleService
import com.shifa.shared.security.PatientPrincipal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.FilterType
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@WebMvcTest(
    controllers = [PatientWearableSampleController::class],
    excludeFilters = [
        ComponentScan.Filter(
            type = FilterType.ASSIGNABLE_TYPE,
            classes = [
                com.shifa.shared.security.AiRateLimitFilter::class,
                com.shifa.shared.security.JwtAuthFilter::class,
                com.shifa.shared.security.UserRateLimitFilter::class,
            ],
        ),
    ],
)
@AutoConfigureMockMvc(addFilters = false)
@Import(com.shifa.shared.config.CacheConfig::class, com.shifa.shared.security.AuthenticationPrincipalTestConfig::class)
class PatientWearableSampleControllerTest {

    @Autowired lateinit var mockMvc: MockMvc

    @MockitoBean lateinit var samples: PatientWearableSampleService

    private val principal = PatientPrincipal(
        User(id = 4, passwordHash = "x", role = Role.PATIENT),
        listOf(SimpleGrantedAuthority("ROLE_PATIENT")),
    )

    @BeforeEach
    fun signIn() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    }

    @AfterEach
    fun signOut() = SecurityContextHolder.clearContext()

    @Test
    fun `the signed-in patient posts a sample array`() {
        `when`(samples.store(eqValue(principal), anyList()))
            .thenReturn(WearableSampleSyncResponse(received = 2, inserted = 2, updated = 0))

        mockMvc.perform(
            post("/api/patients/me/wearable-samples")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    [
                      {"type":"HEART_RATE","value":72,"unit":"bpm",
                       "startTime":"2026-11-24T01:00:00Z","endTime":"2026-11-24T01:01:00Z","source":"apple_health"},
                      {"type":"STEPS","value":1200,"unit":"count",
                       "startTime":"2026-11-24T00:00:00Z","endTime":"2026-11-24T01:00:00Z","source":"health_connect"},
                      {"type":"SLEEP","value":7.5,"unit":"h",
                       "startTime":"2026-11-23T20:00:00Z","endTime":"2026-11-24T03:30:00Z","source":"apple_health"}
                    ]
                    """.trimIndent(),
                ),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.received").value(2))
            .andExpect(jsonPath("$.inserted").value(2))
            .andExpect(jsonPath("$.updated").value(0))
    }

    @Test
    fun `an unknown source or type is rejected`() {
        val fitbit = """
            [{"type":"HEART_RATE","value":1,"unit":"bpm","startTime":"2026-11-24T01:00:00Z",
            "endTime":"2026-11-24T01:01:00Z","source":"fitbit"}]
        """.trimIndent().replace("\n", "")
        mockMvc.perform(
            post("/api/patients/me/wearable-samples")
                .contentType(MediaType.APPLICATION_JSON)
                .content(fitbit),
        ).andExpect(status().isBadRequest)

        val pulse = """
            [{"type":"PULSE","value":1,"unit":"bpm","startTime":"2026-11-24T01:00:00Z",
            "endTime":"2026-11-24T01:01:00Z","source":"apple_health"}]
        """.trimIndent().replace("\n", "")
        mockMvc.perform(
            post("/api/patients/me/wearable-samples")
                .contentType(MediaType.APPLICATION_JSON)
                .content(pulse),
        ).andExpect(status().isBadRequest)
    }

    private fun <T> eqValue(value: T): T {
        org.mockito.ArgumentMatchers.eq(value)
        return value
    }

    private fun <T> anyList(): List<T> {
        org.mockito.ArgumentMatchers.anyList<T>()
        return emptyList()
    }
}
