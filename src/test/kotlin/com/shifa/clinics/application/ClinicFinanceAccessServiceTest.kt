package com.shifa.clinics.application

import com.shifa.auth.domain.Role
import com.shifa.auth.domain.User
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.ClinicMembership
import com.shifa.clinics.infrastructure.ClinicMembershipRepository
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import com.shifa.shared.security.DoctorPrincipal
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.web.server.ResponseStatusException

class ClinicFinanceAccessServiceTest {

    private val memberships = mock(ClinicMembershipRepository::class.java)
    private val clinicAccess = mock(ClinicAccessService::class.java)
    private val patients = mock(com.shifa.patients.application.PatientProfiles::class.java)

    private val service = ClinicFinanceAccessService(memberships, clinicAccess, patients)

    @Test
    fun `practice clinic owner may manage finance settings`() {
        val clinic = Clinic(id = 10L, name = "SEBAMED")
        val user = User(id = 1L, passwordHash = "x", role = Role.DOCTOR, enabled = true)
        val doctor = DoctorProfile(id = 100L, user = user, firstName = "Nigora", lastName = "O", practiceClinic = clinic)
        val membership = ClinicMembership(
            clinic = clinic,
            user = user,
            membershipRole = ClinicMembership.MembershipRole.OWNER,
            doctorProfile = doctor,
            active = true,
        )
        `when`(memberships.findByUserIdAndClinicIdAndActiveTrue(user.id, clinic.id)).thenReturn(membership)

        assertDoesNotThrow {
            service.assertCanManageFinanceSettings(
                DoctorPrincipal(doctor, listOf(SimpleGrantedAuthority("ROLE_DOCTOR"))),
                clinic.id,
            )
        }
    }

    @Test
    fun `practice clinic doctor without owner membership cannot manage finance settings`() {
        val clinic = Clinic(id = 10L, name = "SEBAMED")
        val user = User(id = 2L, passwordHash = "x", role = Role.DOCTOR, enabled = true)
        val doctor = DoctorProfile(id = 101L, user = user, firstName = "Doc", lastName = "Two", practiceClinic = clinic)
        val membership = ClinicMembership(
            clinic = clinic,
            user = user,
            membershipRole = ClinicMembership.MembershipRole.DOCTOR,
            doctorProfile = doctor,
            active = true,
        )
        `when`(memberships.findByUserIdAndClinicIdAndActiveTrue(user.id, clinic.id)).thenReturn(membership)

        assertThrows(ResponseStatusException::class.java) {
            service.assertCanManageFinanceSettings(
                DoctorPrincipal(doctor, listOf(SimpleGrantedAuthority("ROLE_DOCTOR"))),
                clinic.id,
            )
        }
    }

    private val clinic = Clinic(id = 10L, name = "SEBAMED")

    /** A doctor of another practice clinic whose membership of [clinic] has [role]; null = no membership. */
    private fun memberWith(role: ClinicMembership.MembershipRole?): DoctorPrincipal {
        val user = User(id = 50L + (role?.ordinal ?: 9), passwordHash = "x", role = Role.DOCTOR, enabled = true)
        val doctor = DoctorProfile(id = user.id, user = user, firstName = "A", lastName = "B")
        val membership = role?.let { ClinicMembership(clinic = clinic, user = user, membershipRole = it, doctorProfile = doctor) }
        `when`(memberships.findByUserIdAndClinicIdAndActiveTrue(user.id, clinic.id)).thenReturn(membership)
        return DoctorPrincipal(doctor, listOf(SimpleGrantedAuthority("ROLE_DOCTOR")))
    }

    private fun assertForbidden(reason: String, call: () -> Unit) {
        val e = assertThrows(CodedStatusException::class.java) { call() }
        assertEquals(403, e.statusCode.value())
        assertEquals(ErrorCode.FORBIDDEN, e.code)
        assertEquals(reason, e.extra["reason"])
    }

    @Test
    fun `owner and clinic admin are finance admins`() {
        listOf(ClinicMembership.MembershipRole.OWNER, ClinicMembership.MembershipRole.CLINIC_ADMIN).forEach { role ->
            assertDoesNotThrow { service.assertFinanceAdmin(memberWith(role), clinic.id) }
        }
    }

    @Test
    fun `receptionist, doctor, nurse and staff are not finance admins`() {
        listOf(
            ClinicMembership.MembershipRole.RECEPTIONIST, ClinicMembership.MembershipRole.DOCTOR,
            ClinicMembership.MembershipRole.NURSE, ClinicMembership.MembershipRole.STAFF, null,
        ).forEach { role ->
            assertForbidden("FINANCE_ADMIN_REQUIRED") { service.assertFinanceAdmin(memberWith(role), clinic.id) }
        }
    }

    @Test
    fun `owner, clinic admin and receptionist may confirm payments`() {
        listOf(
            ClinicMembership.MembershipRole.OWNER, ClinicMembership.MembershipRole.CLINIC_ADMIN, ClinicMembership.MembershipRole.RECEPTIONIST,
        ).forEach { role ->
            val principal = memberWith(role)
            assertDoesNotThrow { service.assertCanConfirmPayments(principal, clinic.id) }
            assertTrue(service.mayConfirmPayments(principal, clinic.id))
        }
    }

    @Test
    fun `doctor, nurse, staff and a non-member may not confirm payments`() {
        listOf(
            ClinicMembership.MembershipRole.DOCTOR, ClinicMembership.MembershipRole.NURSE, ClinicMembership.MembershipRole.STAFF, null,
        ).forEach { role ->
            val principal = memberWith(role)
            assertForbidden("PAYMENT_CONFIRM_ROLE_REQUIRED") { service.assertCanConfirmPayments(principal, clinic.id) }
            assertFalse(service.mayConfirmPayments(principal, clinic.id))
        }
    }
}
