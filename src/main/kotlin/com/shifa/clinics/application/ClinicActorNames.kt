package com.shifa.clinics.application

import com.shifa.auth.domain.User
import com.shifa.doctors.application.DoctorProfiles
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Who recorded a payment or wrote an audit row, as staff see it. Never an e-mail or a phone number. */
@Service
class ClinicActorNames(private val doctorProfiles: DoctorProfiles) {

    /** Staff first and last name; else the doctor profile's; else null. */
    @Transactional(readOnly = true)
    fun displayName(user: User?): String? {
        if (user == null) return null
        "${user.staffFirstName.orEmpty()} ${user.staffLastName.orEmpty()}".trim().takeIf { it.isNotEmpty() }?.let { return it }
        return doctorProfiles.findByUserId(user.id).orElse(null)
            ?.let { "${it.firstName} ${it.lastName}".trim() }
            ?.takeIf { it.isNotEmpty() }
    }
}
