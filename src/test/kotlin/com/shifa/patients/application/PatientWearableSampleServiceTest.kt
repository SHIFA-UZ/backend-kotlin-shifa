package com.shifa.patients.application

import com.shifa.auth.domain.Role
import com.shifa.auth.domain.User
import com.shifa.patients.api.dto.WearableSampleRequest
import com.shifa.patients.domain.PatientProfile
import com.shifa.patients.domain.WearableSampleDraft
import com.shifa.patients.domain.WearableSampleSource
import com.shifa.patients.domain.WearableSampleType
import com.shifa.patients.infrastructure.PatientWearableSampleStore
import com.shifa.patients.infrastructure.WearableSampleUpsertCounts
import com.shifa.shared.security.PatientPrincipal
import java.math.BigDecimal
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.security.core.authority.SimpleGrantedAuthority

class PatientWearableSampleServiceTest {
    private val resolver = mock(CurrentPatientResolver::class.java)
    private val store = mock(PatientWearableSampleStore::class.java)
    private val service = PatientWearableSampleService(resolver, store)
    private val user = User(id = 4, passwordHash = "x", role = Role.PATIENT)
    private val principal = PatientPrincipal(user, listOf(SimpleGrantedAuthority("ROLE_PATIENT")))
    private val start = Instant.parse("2026-11-24T01:00:00Z")

    @Test
    fun `a repeated key in one sync is stored once, and the later sample wins`() {
        `when`(resolver.resolve(principal)).thenReturn(PatientProfile(id = 9L, fullName = "A"))
        `when`(store.upsertAll(eqValue(9L), anyList())).thenReturn(WearableSampleUpsertCounts(1, 0))

        val response = service.store(
            principal,
            listOf(
                request(value = "70", source = "apple_health"),
                request(value = "72.5", source = "apple_health", unit = " bpm "),
            ),
        )

        assertEquals(2, response.received)
        assertEquals(1, response.inserted)
        @Suppress("UNCHECKED_CAST")
        val drafts = ArgumentCaptor.forClass(List::class.java) as ArgumentCaptor<List<WearableSampleDraft>>
        verify(store).upsertAll(eqValue(9L), capture(drafts))
        val stored = drafts.value
        assertEquals(1, stored.size)
        assertEquals(WearableSampleType.HEART_RATE, stored[0].type)
        assertEquals(WearableSampleSource.APPLE_HEALTH, stored[0].source)
        assertEquals(0, BigDecimal("72.5000").compareTo(stored[0].value))
        assertEquals("bpm", stored[0].unit)
        assertEquals(start, stored[0].startTime)
    }

    @Test
    fun `an existing row counts as an update`() {
        `when`(resolver.resolve(principal)).thenReturn(PatientProfile(id = 9L, fullName = "A"))
        `when`(store.upsertAll(eqValue(9L), anyList())).thenReturn(WearableSampleUpsertCounts(0, 1))

        val response = service.store(principal, listOf(request(value = "80", source = "health_connect")))

        assertEquals(1, response.received)
        assertEquals(0, response.inserted)
        assertEquals(1, response.updated)
    }

    @Test
    fun `endTime before startTime is rejected`() {
        `when`(resolver.resolve(principal)).thenReturn(PatientProfile(id = 9L, fullName = "A"))
        val bad = request(value = "1", source = "apple_health").copy(endTime = start.minusSeconds(1))
        val error = assertThrows(IllegalArgumentException::class.java) { service.store(principal, listOf(bad)) }
        assertEquals("endTime must not be before startTime", error.message)
    }

    /** Registers a Mockito matcher and still returns a non-null value Kotlin will pass through. */
    private fun <T> eqValue(value: T): T {
        org.mockito.ArgumentMatchers.eq(value)
        return value
    }

    private fun <T> anyList(): List<T> {
        org.mockito.ArgumentMatchers.anyList<T>()
        return emptyList()
    }

    private fun <T> capture(captor: ArgumentCaptor<T>): T {
        captor.capture()
        @Suppress("UNCHECKED_CAST")
        return null as T
    }

    private fun request(value: String, source: String, unit: String = "count") = WearableSampleRequest(
        type = WearableSampleType.HEART_RATE,
        value = BigDecimal(value),
        unit = unit,
        startTime = start,
        endTime = start.plusSeconds(60),
        source = source,
    )
}
