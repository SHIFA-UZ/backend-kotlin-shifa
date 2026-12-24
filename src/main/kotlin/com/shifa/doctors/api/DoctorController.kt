package com.shifa.doctors.api

import tools.jackson.databind.ObjectMapper
import com.shifa.admin.application.AdminClinicService
import com.shifa.appointments.application.ScheduleValidityService
import com.shifa.doctors.api.dto.BillingDto
import com.shifa.doctors.api.dto.ContactDto
import com.shifa.doctors.api.dto.LanguageRequest
import com.shifa.doctors.api.dto.ProfileDto
import com.shifa.doctors.api.dto.SettingsDto
import com.shifa.doctors.api.dto.toLocationDto
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.doctors.domain.DoctorSettings
import com.shifa.doctors.domain.DoctorStartTab
import com.shifa.notifications.domain.Notification
import com.shifa.payments.application.DoctorBillingService
import com.shifa.payments.domain.DoctorBilling
import com.shifa.shared.api.MAX_AMOUNT_MINOR
import com.shifa.shared.api.requireWithin
import com.shifa.shared.security.DoctorPrincipal
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException


@RestController
@RequestMapping("/api/doctors/me")
class DoctorController(
    private val stripeConnectStatus: com.shifa.payments.application.StripeConnectStatusService,
    private val users: com.shifa.auth.application.Users,
    private val doctors: com.shifa.doctors.application.DoctorProfiles,
    private val billingRepo: DoctorBillingService,
    private val settingsRepo: com.shifa.doctors.application.DoctorSettingsDoor,
    private val scheduleValidityService: ScheduleValidityService,
    private val notificationService: com.shifa.notifications.application.NotificationService,
    private val subscriptionTierService: com.shifa.payments.application.SubscriptionTierService,
    private val adminClinicService: AdminClinicService,
    private val fileUrlSigner: com.shifa.shared.security.FileUrlSigner,
    private val uploadGuard: com.shifa.shared.UploadGuard,
    private val storage: com.shifa.shared.storage.FileStorage,
    private val publicUrls: com.shifa.shared.PublicUrls,
    private val locations: com.shifa.doctors.application.DoctorLocations,
) {

    // -------------------- helpers --------------------

    private fun currentDoctor(principal: DoctorPrincipal): DoctorProfile =
        principal.profile

    /** Build absolute URL from avatarUrl using app.publicBaseUrl */
    private fun normalizeAvatar(avatarUrl: String?): String? = publicUrls.absolute(avatarUrl)

    /** Effective schedule validity for API: profile columns or min/max from periods (after migration). */
    private fun effectiveScheduleFrom(d: DoctorProfile): String? =
        d.scheduleValidFrom?.toString() ?: scheduleValidityService.getPeriods(d).minOfOrNull { it.validFrom }?.toString()

    private fun effectiveScheduleUntil(d: DoctorProfile): String? =
        d.scheduleValidUntil?.toString() ?: scheduleValidityService.getPeriods(d).maxOfOrNull { it.validUntil }?.toString()

    /** Slugify name for file naming */
    private fun slugify(name: String?): String {
        val base = (name ?: "doctor").lowercase(Locale.getDefault()).trim()
        val norm = Normalizer.normalize(base, Normalizer.Form.NFD)
            .replace("\\p{InCombiningDiacriticalMarks}+".toRegex(), "")
        return norm.replace("[^a-z0-9]+".toRegex(), "-")
            .replace("[-]{2,}".toRegex(), "-")
            .trim('-')
    }

    /** Persist UI language as `en` / `uz` / `ru` (Cyrillic Uzbek still maps to `uz`). */
    private fun normalizeUiLanguage(raw: String?): String {
        val t = raw?.trim()?.lowercase().orEmpty()
        return when {
            t.startsWith("uz") -> "uz"
            t.startsWith("ru") -> "ru"
            else -> "en"
        }
    }

    // -------------------- DTOs --------------------

    data class FcmTokenRequest(val fcmToken: String?)

    data class UploadResp(val photoUrl: String)

    // -------------------- Test push: doctor self-check --------------------

    /**
     * Convenience endpoint to verify that FCM from backend → doctor app works
     * for the currently authenticated doctor.
     *
     * Usage:
     *   - Call POST /api/doctors/me/test-notification (e.g. from Postman)
     *   - If the doctor app receives a push titled "Test Doctor Notification",
     *     FCM wiring is correct end-to-end.
     */
    @PostMapping("/test-notification")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun sendTestNotification(
        @AuthenticationPrincipal principal: DoctorPrincipal
    ) {
        val d = currentDoctor(principal)

        val notif = Notification(
            doctor = d,
            title = "Test Doctor Notification",
            message = "If you see this on your device, doctor FCM is working correctly.",
            type = Notification.Type.GENERAL
        )
        val saved = notificationService.save(notif)
        notificationService.sendDoctorNotification(d.fcmToken, saved)
    }

    // -------------------- GET all sections --------------------
    
    @GetMapping
    @Transactional(readOnly = true)
    fun getAll(
        @AuthenticationPrincipal principal: DoctorPrincipal
    ): Map<String, Any?> {

        val d = currentDoctor(principal)
        val b = billingRepo.findByDoctorId(d.id).orElse(null)
        val s = settingsRepo.findByDoctorId(d.id).orElse(null)

        return mapOf(
            "profile" to ProfileDto(
                id = d.id,
                firstName = d.firstName,
                lastName = d.lastName,
                dob = d.dob?.toString(),
                gender = d.gender,
                address = d.address,
                clinic = d.clinic,
                profession = d.profession,
                avatarUrl = d.avatarUrl,
                photoUrl = normalizeAvatar(d.avatarUrl),
                scheduleValidFrom = effectiveScheduleFrom(d),
                scheduleValidUntil = effectiveScheduleUntil(d),
                biography = d.biography,
                services = d.services,
                certificates = d.certificates,
                telegram = d.telegram,
                instagram = d.instagram,
                latitude = d.latitude,
                longitude = d.longitude,
                locationCountry = d.locationCountry,
                locationRegion = d.locationRegion,
                locationDistrict = d.locationDistrict,
                locationCity = d.locationCity,
                locationPostalCode = d.locationPostalCode,
                locationStreetAddress = d.locationStreetAddress,
                timeZone = d.timeZone,
                consultationPriceMinor = d.consultationPriceMinor,
                consultationCurrency = d.consultationCurrency,
                smsRemindersAllowed = d.smsRemindersAllowed,
            ),
            "contact" to ContactDto(
                phone = d.user.phone ?: "",
                email = d.user.email
            ),
            "billing" to BillingDto(
                billingName = b?.billingName,
                billingEmail = b?.billingEmail,
                iban = b?.iban,
                taxId = b?.taxId,
                stripeConnectAccountId = b?.stripeConnectAccountId,
                clickMerchantId = b?.clickMerchantId,
                paymeMerchantId = b?.paymeMerchantId,
                stripeConnectStatus = stripeConnectStatus.status(b?.stripeConnectAccountId)?.name,
            ),
            "settings" to SettingsDto(
                country = s?.country,
                language = s?.language,
                twoFA = s?.twoFactor ?: false,
                encryptedDocs = s?.encryptedDocs ?: true,
                defaultStartTab = DoctorStartTab.normalize(s?.defaultStartTab),
            ),
            "subscription" to mapOf(
                "tier" to subscriptionTierService.tierOf(d.user).name,
                "features" to subscriptionTierService.availableFeatures(d.user).map { it.name }
            )
        )
    }

    // -------------------- Data export --------------------

    /**
     * The doctor's own data as a JSON download: every section of `GET /api/doctors/me` plus the practice locations.
     * Patients' records belong to the patients and the clinics, so they are not part of it. Once a day.
     */
    @GetMapping("/export")
    @Transactional
    fun exportData(@AuthenticationPrincipal principal: DoctorPrincipal): ResponseEntity<Map<String, Any?>> {
        val d = currentDoctor(principal)
        val now = Instant.now()
        d.dataExportedAt?.takeIf { it.isAfter(now.minus(Duration.ofDays(1))) }?.let {
            throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Your data can be exported once a day.")
        }
        val export = linkedMapOf<String, Any?>("exportedAt" to now.toString())
        export.putAll(getAll(principal))
        export["locations"] = locations.findByDoctorIdOrderByIsPrimaryDescIdAsc(d.id).map { it.toLocationDto() }
        d.dataExportedAt = now
        doctors.save(d)
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"shifa-doctor-data.json\"")
            .body(export)
    }

    // -------------------- FCM Token (push notifications) --------------------

    @PutMapping("/fcm-token")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun updateFcmToken(
        @AuthenticationPrincipal principal: DoctorPrincipal,
        @RequestBody req: FcmTokenRequest
    ) {
        val d = currentDoctor(principal)
        d.fcmToken = req.fcmToken?.takeIf { it.isNotBlank() }
        doctors.save(d)
    }

    @PutMapping("/language")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    fun updateUiLanguage(
        @AuthenticationPrincipal principal: DoctorPrincipal,
        @RequestBody req: LanguageRequest
    ) {
        val d = currentDoctor(principal)
        val lang = normalizeUiLanguage(req.language)
        val s = settingsRepo.findByDoctorId(d.id).orElse(DoctorSettings(doctor = d))
        s.language = lang
        s.updatedAt = OffsetDateTime.now()
        settingsRepo.save(s)
    }

    // -------------------- PATCH sections --------------------

    @PatchMapping("/profile")
    @Transactional
    fun patchProfile(
        @AuthenticationPrincipal principal: DoctorPrincipal,
        @RequestBody body: ProfileDto
    ): ProfileDto {

        val d = currentDoctor(principal)

        body.firstName?.let { d.firstName = it }
        body.lastName?.let { d.lastName = it }
        body.dob?.let { d.dob = java.time.LocalDate.parse(it) }
        body.gender?.let { d.gender = it }
        body.address?.let { d.address = it }
        if (body.clinicId == null) {
            body.clinic?.let { d.clinic = it }
        }
        body.profession?.let { d.profession = it }
        body.avatarUrl?.let { d.avatarUrl = fileUrlSigner.canonical(it) } // never store a signed URL
        body.scheduleValidFrom?.let { d.scheduleValidFrom = java.time.LocalDate.parse(it) }
        body.scheduleValidUntil?.let { d.scheduleValidUntil = java.time.LocalDate.parse(it) }
        body.biography?.let { d.biography = it }
        body.services?.let { d.services = it }
        body.certificates?.let { d.certificates = it }
        body.telegram?.let { d.telegram = it }
        body.instagram?.let { d.instagram = it }
        body.latitude?.let { d.latitude = it }
        body.longitude?.let { d.longitude = it }
        body.locationCountry?.let { d.locationCountry = it }
        body.locationRegion?.let { d.locationRegion = it }
        body.locationDistrict?.let { d.locationDistrict = it }
        body.locationCity?.let { d.locationCity = it }
        body.locationPostalCode?.let { d.locationPostalCode = it }
        body.locationStreetAddress?.let { d.locationStreetAddress = it }
        body.timeZone?.let { d.timeZone = it }
        body.consultationPriceMinor?.let { d.consultationPriceMinor = requireWithin(it, MAX_AMOUNT_MINOR, "consultationPriceMinor") }
        body.consultationCurrency?.let { d.consultationCurrency = it.uppercase() }

        doctors.save(d)
        body.clinicId?.let { adminClinicService.assignDoctor(it, d.id!!) }
        val updated = doctors.findById(d.id!!).orElse(d)

        return ProfileDto(
            id = updated.id,
            firstName = updated.firstName,
            lastName = updated.lastName,
            dob = updated.dob?.toString(),
            gender = updated.gender,
            address = updated.address,
            clinic = updated.clinic,
            profession = updated.profession,
            avatarUrl = updated.avatarUrl,
            photoUrl = normalizeAvatar(updated.avatarUrl),
            scheduleValidFrom = effectiveScheduleFrom(updated),
            scheduleValidUntil = effectiveScheduleUntil(updated),
            biography = updated.biography,
            services = updated.services,
            certificates = updated.certificates,
            telegram = updated.telegram,
            instagram = updated.instagram,
            latitude = updated.latitude,
            longitude = updated.longitude,
            locationCountry = updated.locationCountry,
            locationRegion = updated.locationRegion,
            locationDistrict = updated.locationDistrict,
            locationCity = updated.locationCity,
            locationPostalCode = updated.locationPostalCode,
            locationStreetAddress = updated.locationStreetAddress,
            timeZone = updated.timeZone,
            consultationPriceMinor = updated.consultationPriceMinor,
            consultationCurrency = updated.consultationCurrency,
            smsRemindersAllowed = updated.smsRemindersAllowed,
        )
    }

    @PatchMapping("/contact")
    fun patchContact(
        @AuthenticationPrincipal principal: DoctorPrincipal,
        @RequestBody body: ContactDto
    ): ContactDto {
        val d = currentDoctor(principal)
        val u = d.user
        u.phone = body.phone.trim()
        u.email = body.email?.trim()?.takeIf { it.isNotEmpty() }
        try {
            users.save(u)
        } catch (e: DataIntegrityViolationException) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Phone or email is already in use by another account"
            )
        }
        return ContactDto(phone = u.phone ?: "", email = u.email)
    }

    @PatchMapping("/billing")
    fun patchBilling(
        @AuthenticationPrincipal principal: DoctorPrincipal,
        @RequestBody body: BillingDto
    ): BillingDto {

        val d = currentDoctor(principal)
        val b = billingRepo.findByDoctorId(d.id).orElse(DoctorBilling(doctor = d))

        b.billingName = body.billingName
        b.billingEmail = body.billingEmail
        b.iban = body.iban
        b.taxId = body.taxId
        b.stripeConnectAccountId = body.stripeConnectAccountId
        b.clickMerchantId = body.clickMerchantId
        b.paymeMerchantId = body.paymeMerchantId
        b.updatedAt = OffsetDateTime.now()

        billingRepo.save(b)
        return body
    }

    @PatchMapping("/settings")
    fun patchSettings(
        @AuthenticationPrincipal principal: DoctorPrincipal,
        @RequestBody body: SettingsDto
    ): SettingsDto {

        val d = currentDoctor(principal)
        val s = settingsRepo.findByDoctorId(d.id).orElse(DoctorSettings(doctor = d))

        s.country = body.country
        s.language = body.language
        s.twoFactor = body.twoFA
        s.encryptedDocs = body.encryptedDocs
        s.defaultStartTab = DoctorStartTab.normalize(body.defaultStartTab)
        s.updatedAt = OffsetDateTime.now()

        settingsRepo.save(s)
        return body
    }

    // -------------------- POST /photo --------------------

    @PostMapping("/photo")
    fun uploadPhoto(
        @AuthenticationPrincipal principal: DoctorPrincipal,
        @RequestParam("file") file: MultipartFile
    ): UploadResp {

        val d = currentDoctor(principal)
        uploadGuard.check(com.shifa.shared.UploadPolicy.Kind.IMAGE, file)

        val fullName = "${d.firstName} ${d.lastName}".trim()
        val slug = slugify(fullName)

        val original = file.originalFilename ?: "photo.jpg"
        val ext = original.substringAfterLast('.', "jpg").lowercase(Locale.getDefault())

        val key = "doctors/$slug-${d.id}.$ext"
        file.inputStream.use { storage.put(key, it, file.size, file.contentType) }

        d.avatarUrl = key
        doctors.save(d)

        return UploadResp(photoUrl = normalizeAvatar(d.avatarUrl)!!)
    }

    /**
     * Removes the profile photo (BE-30): `avatarUrl` becomes null everywhere and the stored file is deleted. 204, also
     * when there was no photo.
     */
    @DeleteMapping("/photo")
    fun deletePhoto(@AuthenticationPrincipal principal: DoctorPrincipal): ResponseEntity<Void> {
        val d = currentDoctor(principal)
        val key = d.avatarUrl?.takeIf { it.startsWith("doctors/") }
        d.avatarUrl = null
        doctors.save(d)
        key?.let { runCatching { storage.delete(it) } } // the row is the truth; a leftover file is harmless
        return ResponseEntity.noContent().build()
    }

    // -------------------- POST /certificate --------------------

    @PostMapping("/certificate")
    fun uploadCertificate(
        @AuthenticationPrincipal principal: DoctorPrincipal,
        @RequestParam("file") file: MultipartFile
    ): UploadResp {

        val d = currentDoctor(principal)
        uploadGuard.check(com.shifa.shared.UploadPolicy.Kind.DOCUMENT, file)

        val fullName = "${d.firstName} ${d.lastName}".trim()
        val slug = slugify(fullName)

        val original = file.originalFilename ?: "certificate.pdf"
        val ext = original.substringAfterLast('.', "pdf").lowercase(Locale.getDefault())

        val timestamp = System.currentTimeMillis()
        val certUrl = "certificates/$slug-${d.id}-$timestamp.$ext"
        file.inputStream.use { storage.put(certUrl, it, file.size, file.contentType) }
        val normalizedUrl = normalizeAvatar(certUrl)!!

        // Add to existing certificates JSON array
        val objectMapper = ObjectMapper()
        val existingCerts = try {
            if (d.certificates != null && d.certificates!!.isNotBlank()) {
                objectMapper.readValue(
                    d.certificates,
                    Array<String>::class.java
                ).toList()
            } else {
                emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }

        val updatedCerts = (existingCerts + normalizedUrl).distinct()
        d.certificates = objectMapper.writeValueAsString(updatedCerts)
        doctors.save(d)

        return UploadResp(photoUrl = normalizedUrl)
    }
}
