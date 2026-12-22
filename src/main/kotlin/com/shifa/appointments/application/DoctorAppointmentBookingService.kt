package com.shifa.appointments.application


import com.shifa.appointments.domain.Appointment
import com.shifa.appointments.infrastructure.AppointmentRepository
import com.shifa.auth.domain.User
import com.shifa.clinics.application.ClinicCatalogService
import com.shifa.clinics.application.TreatmentPlanCatalogItems
import com.shifa.doctors.application.DoctorServicePrices
import com.shifa.doctors.application.DoctorServicePricing
import com.shifa.doctors.application.DoctorServices
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.doctors.domain.ServicePaymentType
import com.shifa.notifications.domain.Notification
import java.time.Instant
import java.time.ZoneId
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

data class DoctorBookingCommand(
    val patientId: Long,
    val startAt: Instant,
    val slotMinutes: Int,
    val locationId: Long? = null,
    val location: String? = null,
    val reason: String? = null,
    val isVideo: Boolean = false,
    /** An earlier appointment of the same patient (BE-20). */
    val followUpOf: Long? = null,
    /** D7: a doctor service of the booked doctor. Not together with [catalogItemId]. */
    val serviceId: Long? = null,
    /** D7: a catalogue item of the booked doctor's practice clinic that this doctor offers. */
    val catalogItemId: Long? = null,
)

/** The booked service as the visit stores it. [amountMinor] and [currency] are null when nothing is to be paid. */
private data class ServiceSnapshot(val serviceId: Long?, val title: String, val amountMinor: Long?, val currency: String?)

@Service
class DoctorAppointmentBookingService(
    private val patients: com.shifa.patients.application.PatientProfiles,
    private val appointments: AppointmentRepository,
    private val notificationService: com.shifa.notifications.application.NotificationService,
    private val doctorLocations: com.shifa.doctors.application.DoctorLocations,
    private val slotAvailabilityService: SlotAvailabilityService,
    private val doctorServices: DoctorServices,
    private val doctorServicePrices: DoctorServicePrices,
    private val catalogItems: TreatmentPlanCatalogItems,
    private val clinicCatalog: ClinicCatalogService,
) {
    @Transactional
    fun book(doctor: DoctorProfile, actor: User?, command: DoctorBookingCommand): Appointment {
        require(command.slotMinutes in 5..480) { "Invalid appointment duration" }
        val patient = patients.findById(command.patientId)
            .orElseThrow { NoSuchElementException("Patient not found: ${command.patientId}") }
        val endAt = command.startAt.plusSeconds(command.slotMinutes * 60L)
        command.followUpOf?.let { earlierId ->
            val earlier = appointments.findById(earlierId).orElse(null)
            require(earlier?.patient?.id == patient.id) { "followUpOf must be an appointment of the same patient" }
        }

        check(appointments.findOverlapping(doctor.id, command.startAt, endAt).isEmpty()) {
            "Overlapping appointment exists"
        }
        check(appointments.findOverlappingForPatient(command.patientId, command.startAt, endAt).isEmpty()) {
            "Patient already has an appointment scheduled at this date and time"
        }

        val doctorLocs = doctorLocations.findByDoctorIdOrderByIsPrimaryDescIdAsc(doctor.id)
        val locationRef = when {
            command.isVideo -> null
            command.locationId != null -> doctorLocs.firstOrNull { it.id == command.locationId }
                ?: throw IllegalArgumentException("Invalid locationId for this doctor")
            doctorLocs.size == 1 -> doctorLocs.first()
            doctorLocs.isNotEmpty() -> doctorLocs.firstOrNull { it.isPrimary } ?: doctorLocs.first()
            else -> null
        }
        val snapshot = snapshotFor(doctor, command, locationRef?.id)
        slotAvailabilityService.assertBookableConsecutiveRange(
            doctor = doctor,
            startAt = command.startAt,
            endAt = endAt,
            filterLocationId = if (command.isVideo) null else locationRef?.id,
            excludeAppointmentId = null,
        )
        val location = when {
            command.isVideo -> "Video Consultation"
            locationRef != null -> locationRef.clinic?.takeIf { it.isNotBlank() } ?: locationRef.label
            !command.location.isNullOrBlank() -> command.location
            else -> "Clinic"
        }
        val saved = appointments.save(
            Appointment(
                doctor = doctor,
                patient = patient,
                bookedByUser = actor,
                startAt = command.startAt,
                endAt = endAt,
                location = location,
                locationRef = locationRef,
                reason = command.reason,
                isVideoConsultation = command.isVideo,
                status = Appointment.Status.CONFIRMED,
                // D7: a priced service booked at the desk is paid in the clinic, whatever the service's own payment type.
                paymentStatus = if (snapshot?.amountMinor != null) Appointment.PaymentStatus.PAY_IN_CLINIC else Appointment.PaymentStatus.NOT_REQUIRED,
                paymentType = if (snapshot?.amountMinor != null) ServicePaymentType.PAY_LATER else null,
                paymentAmountMinor = snapshot?.amountMinor,
                paymentCurrency = snapshot?.currency,
                serviceId = snapshot?.serviceId,
                serviceTitle = snapshot?.title,
                followUpOfAppointmentId = command.followUpOf,
            ),
        )
        val local = saved.startAt.atZone(ZoneId.of(doctor.timeZone))
        val notification = notificationService.save(
            Notification(
                patient = patient,
                title = "New Appointment Scheduled",
                message = "Doctor has scheduled an appointment for you on " +
                    "${local.dayOfMonth} ${local.month.name.lowercase().replaceFirstChar { it.uppercase() }} ${local.year} " +
                    "at ${"%02d:%02d".format(local.hour, local.minute)}. Location: $location.",
                type = Notification.Type.APPOINTMENT_REMINDER,
                appointmentId = saved.id,
            ),
        )
        patient.fcmToken?.let { notificationService.sendPatientNotificationAfterCommit(it, notification) }
        return saved
    }

    /** The price is always the server's (D7). Every refusal is an [IllegalArgumentException], answered as 400. */
    private fun snapshotFor(doctor: DoctorProfile, command: DoctorBookingCommand, locationId: Long?): ServiceSnapshot? {
        require(command.serviceId == null || command.catalogItemId == null) { "Send serviceId or catalogItemId, not both" }
        val raw = command.serviceId?.let { doctorServiceSnapshot(doctor, it, locationId) }
            ?: command.catalogItemId?.let { catalogSnapshot(doctor, it) }
            ?: return null
        if (raw.amountMinor == null || raw.amountMinor <= 0) return raw.copy(amountMinor = null, currency = null)
        // Catalogue currencies are free text; a priced visit without a real code could never reach Approvals.
        require(raw.currency?.matches(CURRENCY) == true) { "Selected service has no price configured" }
        // The video token needs PAID when a price is set, so a pay-in-clinic video visit could never start.
        require(!command.isVideo) { "A paid service cannot be booked as a video visit here" }
        return raw
    }

    /** Same checks, messages and price function as the patient booking (`PatientController.bookAppointment`). */
    private fun doctorServiceSnapshot(doctor: DoctorProfile, serviceId: Long, locationId: Long?): ServiceSnapshot {
        val service = requireNotNull(doctorServices.findById(serviceId).orElse(null)) { "Selected service not found" }
        require(service.doctor.id == doctor.id) { "Selected service does not belong to doctor" }
        require(service.isActive) { "Selected service is not active" }
        if (service.isFreeConsultation) return ServiceSnapshot(service.id, service.title, null, null)
        val price = requireNotNull(
            DoctorServicePricing.pickPaymentPrice(doctorServicePrices.findByService_IdOrderByCurrencyAsc(service.id), locationId),
        ) { "Selected service has no price configured" }
        return ServiceSnapshot(service.id, service.title, price.amountMinor, price.currency)
    }

    /** Offered by this doctor = the filter of `GET /treatment-plans/plan-services`. Another clinic's item reads as unknown. */
    private fun catalogSnapshot(doctor: DoctorProfile, itemId: Long): ServiceSnapshot {
        val clinicId = doctor.practiceClinic?.id
        val item = requireNotNull(
            catalogItems.findById(itemId).orElse(null)?.takeIf {
                clinicId != null && it.clinic.id == clinicId &&
                    (it.appliesToAllDoctors || doctor.id in clinicCatalog.explicitAssignmentIds(it.id))
            },
        ) { "Selected service not found" }
        require(item.active) { "Selected service is not active" }
        val mirror = doctorServices.findByDoctor_IdAndSourceCatalogItem_Id(doctor.id, item.id)?.takeIf { it.isActive }
        val title = item.title.let { if (it.codePointCount(0, it.length) > TITLE_MAX) it.substring(0, it.offsetByCodePoints(0, TITLE_MAX)) else it }
        return ServiceSnapshot(mirror?.id, title, item.defaultPriceMinor, item.currency.trim().uppercase())
    }

    private companion object {
        /** `appointments.service_title` is VARCHAR(160) (characters); a catalogue title has no limit, a doctor service's is the same 160. */
        const val TITLE_MAX = 160
        val CURRENCY = Regex("[A-Z]{3}")
    }
}
