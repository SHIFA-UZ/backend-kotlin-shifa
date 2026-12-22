package com.shifa.clinics.application

import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.User
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.ClinicMembership
import com.shifa.clinics.infrastructure.ClinicMembershipRepository
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.patients.domain.PatientProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** The shared clinic rule (RULINGS-round2, refined): practice clinic and (a) own membership first or (b) no other one first. */
class ClinicVisitsTest {

    private val clinicA = Clinic(id = 1L, name = "A")
    private val clinicB = Clinic(id = 2L, name = "B")
    private val rows = mutableListOf<ClinicMembership>()
    private val repo = mock(ClinicMembershipRepository::class.java) { inv ->
        if (inv.method.name == "findByUserIdIn") {
            val ids = inv.arguments[0] as Collection<*>
            rows.filter { it.user.id in ids }
        } else {
            RETURNS_DEFAULTS.answer(inv)
        }
    }
    private var clock: Clock = clockAt("2026-06-01")
    private val visits get() = ClinicVisits(repo, clock)

    private fun clockAt(day: String) = Clock.fixed(Instant.parse("${day}T12:00:00Z"), ZoneOffset.UTC)
    private fun at(day: String) = OffsetDateTime.parse("${day}T12:00:00Z")

    private fun doctor(userId: Long, practice: Clinic?) =
        DoctorProfile(id = userId, user = User(id = userId, passwordHash = "x"), firstName = "D", lastName = "D", practiceClinic = practice)

    private fun member(doctor: DoctorProfile, clinic: Clinic, since: String, active: Boolean = true) {
        rows += ClinicMembership(
            clinic = clinic, user = doctor.user, membershipRole = ClinicMembership.MembershipRole.DOCTOR,
            doctorProfile = doctor, active = active, createdAt = at(since),
        )
    }

    private fun visit(doctor: DoctorProfile, createdOn: String?, id: Long = 100L): Appointment {
        val a = Appointment(
            id = id, doctor = doctor, patient = PatientProfile(id = 9L, fullName = "P"),
            startAt = Instant.parse("2026-02-01T09:00:00Z"), endAt = Instant.parse("2026-02-01T09:30:00Z"), location = "Clinic",
        )
        // createdAt is read-only in production code (the database writes it).
        Appointment::class.java.getDeclaredField("createdAt").apply { isAccessible = true }.set(a, createdOn?.let(::at))
        return a
    }

    @Test
    fun `a visit created after the doctor joined is the clinic's`() {
        val d = doctor(10L, clinicB)
        member(d, clinicB, "2026-01-01")
        assertTrue(visits.clinicIdOf(visit(d, "2026-02-01")) == clinicB.id)
    }

    @Test
    fun `a first-clinic doctor's earlier visit passes`() {
        val d = doctor(10L, clinicB)
        member(d, clinicB, "2026-03-01")
        val v = visit(d, "2026-02-01")
        assertTrue(visits.clinicIdOf(v) == clinicB.id)
        assertEquals(clinicB.id, visits.clinicIdOf(v))
    }

    @Test
    fun `a doctor with no membership row passes`() {
        val d = doctor(10L, clinicB)
        assertTrue(visits.clinicIdOf(visit(d, "2026-02-01")) == clinicB.id)
    }

    @Test
    fun `a moved doctor's earlier visit fails for the new clinic`() {
        val d = doctor(10L, clinicB)
        member(d, clinicA, "2026-01-01", active = false)
        member(d, clinicB, "2026-03-01")
        val v = visit(d, "2026-02-01")
        assertFalse(visits.clinicIdOf(v) == clinicB.id)
        assertFalse(visits.clinicIdOf(v) == clinicA.id)
        assertNull(visits.clinicIdOf(v))
    }

    @Test
    fun `a moved doctor's later visit passes for the new clinic`() {
        val d = doctor(10L, clinicB)
        member(d, clinicA, "2026-01-01", active = false)
        member(d, clinicB, "2026-03-01")
        assertTrue(visits.clinicIdOf(visit(d, "2026-04-01")) == clinicB.id)
    }

    @Test
    fun `a visit of a doctor who practises elsewhere fails`() {
        val d = doctor(10L, clinicA)
        member(d, clinicB, "2026-01-01")
        assertFalse(visits.clinicIdOf(visit(d, "2026-02-01")) == clinicB.id)
        assertFalse(visits.clinicIdOf(visit(doctor(11L, null), "2026-02-01")) == clinicB.id)
    }

    @Test
    fun `a visit saved in this transaction counts as created now`() {
        val d = doctor(10L, clinicB)
        member(d, clinicA, "2026-01-01", active = false)
        member(d, clinicB, "2026-03-01")
        clock = clockAt("2026-04-01")
        assertTrue(visits.clinicIdOf(visit(d, null)) == clinicB.id)
        clock = clockAt("2026-02-01")
        assertFalse(visits.clinicIdOf(visit(d, null)) == clinicB.id)
    }

    @Test
    fun `the bulk forms ask for memberships once`() {
        val doctors = listOf(doctor(10L, clinicB), doctor(11L, clinicB), doctor(12L, clinicA))
        doctors.forEach { member(it, clinicB, "2026-01-01") }
        val list = (1..20).map { visit(doctors[it % 3], "2026-02-01", id = it.toLong()) }
        val service = visits

        val ofB = service.clinicIdsOf(list).filterValues { it == clinicB.id }.keys
        val lookups = mockingDetails(repo).invocations.filter { it.method.name == "findByUserIdIn" }
        assertEquals(1, lookups.size)
        assertEquals(setOf(10L, 11L, 12L), (lookups.single().arguments[0] as Collection<*>).toSet())
        assertEquals(list.filter { it.doctor.practiceClinic == clinicB }.map { it.id }.toSet(), ofB)

        val ids = service.clinicIdsOf(list)
        assertEquals(2, mockingDetails(repo).invocations.count { it.method.name == "findByUserIdIn" })
        assertEquals(clinicB.id, ids[1L]) // doctor 11, practice B
        assertEquals(clinicB.id, ids[3L]) // doctor 10, practice B
        assertNull(ids[2L]) // doctor 12 practises at A but joined only B before the visit

        assertTrue(service.clinicIdsOf(emptyList()).filterValues { it == clinicB.id }.keys.isEmpty())
        service.clinicIdsOf(emptyList())
        assertEquals(2, mockingDetails(repo).invocations.count { it.method.name == "findByUserIdIn" })
    }
}
