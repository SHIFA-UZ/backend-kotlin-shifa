package com.shifa.appointments.application

import com.shifa.appointments.domain.Appointment
import com.shifa.appointments.infrastructure.AppointmentRepository
import com.shifa.auth.domain.User
import com.shifa.clinics.application.ClinicCatalogService
import com.shifa.clinics.application.TreatmentPlanCatalogItems
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.TreatmentPlanCatalogItem
import com.shifa.doctors.application.DoctorLocations
import com.shifa.doctors.application.DoctorServicePrices
import com.shifa.doctors.application.DoctorServicePricing
import com.shifa.doctors.application.DoctorServices
import com.shifa.doctors.domain.DoctorLocation
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.doctors.domain.DoctorService
import com.shifa.doctors.domain.DoctorServicePrice
import com.shifa.doctors.domain.ServicePaymentType
import com.shifa.notifications.application.NotificationService
import com.shifa.notifications.domain.Notification
import com.shifa.patients.application.PatientProfiles
import com.shifa.patients.domain.PatientProfile
import java.time.Instant
import java.util.Optional
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class DoctorAppointmentBookingServiceTest {
    private val patients = mock(PatientProfiles::class.java)
    private val appts = mock(AppointmentRepository::class.java)
    private val notifications = mock(NotificationService::class.java)
    private val locations = mock(DoctorLocations::class.java)
    private val doctorServices = mock(DoctorServices::class.java)
    private val prices = mock(DoctorServicePrices::class.java)
    private val catalogItems = mock(TreatmentPlanCatalogItems::class.java)
    private val clinicCatalog = mock(ClinicCatalogService::class.java)
    private val service = DoctorAppointmentBookingService(
        patients, appts, notifications, locations, mock(SlotAvailabilityService::class.java),
        doctorServices, prices, catalogItems, clinicCatalog,
    )

    private val homeClinic = Clinic(id = 7, name = "C")
    private val otherClinic = Clinic(id = 8, name = "D")
    private val doctor = DoctorProfile(id = 5, user = User(id = 1, passwordHash = "x"), firstName = "Ada", lastName = "L", timeZone = "UTC")
        .apply { practiceClinic = homeClinic }
    private val otherDoctor = DoctorProfile(id = 6, user = User(id = 2, passwordHash = "x"), firstName = "B", lastName = "M", timeZone = "UTC")
    private val patient = PatientProfile(id = 3L, fullName = "Franco").apply { fcmToken = "tok" }
    private val placeholder = Appointment(
        doctor = doctor, patient = patient, startAt = Instant.EPOCH, endAt = Instant.EPOCH, location = "x",
    )
    private val placeholderNotification = Notification(title = "", message = "", type = Notification.Type.GENERAL)

    init {
        `when`(patients.findById(3L)).thenReturn(Optional.of(patient))
        `when`(appts.save(any(Appointment::class.java) ?: placeholder)).thenAnswer { it.arguments[0] }
        `when`(notifications.save(any(Notification::class.java) ?: placeholderNotification)).thenAnswer { it.arguments[0] }
    }

    private fun book(serviceId: Long? = null, catalogItemId: Long? = null, isVideo: Boolean = false, locationId: Long? = null) =
        service.book(
            doctor,
            null,
            DoctorBookingCommand(
                patientId = 3L,
                startAt = Instant.parse("2099-01-05T09:00:00Z"),
                slotMinutes = 30,
                locationId = locationId,
                isVideo = isVideo,
                serviceId = serviceId,
                catalogItemId = catalogItemId,
            ),
        )

    private fun doctorService(
        owner: DoctorProfile = doctor,
        active: Boolean = true,
        free: Boolean = false,
        type: ServicePaymentType = ServicePaymentType.PAY_LATER,
    ) = DoctorService(id = 11, doctor = owner, title = "Consultation", isActive = active, isFreeConsultation = free, paymentType = type)
        .also { `when`(doctorServices.findById(11)).thenReturn(Optional.of(it)) }

    private fun priced(svc: DoctorService, vararg rows: Pair<Long, DoctorLocation?>): List<DoctorServicePrice> =
        rows.map { (amount, loc) -> DoctorServicePrice(service = svc, location = loc, amountMinor = amount, currency = "UZS") }
            .also { `when`(prices.findByService_IdOrderByCurrencyAsc(svc.id)).thenReturn(it) }

    private fun catalogItem(
        of: Clinic = homeClinic,
        active: Boolean = true,
        price: Long = 150_000,
        forAll: Boolean = true,
        currency: String = " usd ",
        title: String = "Cleaning",
    ) = TreatmentPlanCatalogItem(
        id = 21, clinic = of, title = title, defaultPriceMinor = price, currency = currency, active = active, appliesToAllDoctors = forAll,
    ).also { `when`(catalogItems.findById(21)).thenReturn(Optional.of(it)) }

    private fun refused(message: String, call: () -> Unit) {
        val e = assertThrows(IllegalArgumentException::class.java) { call() }
        assertTrue(e.message!!.contains(message), e.message)
        verify(appts, never()).save(any(Appointment::class.java) ?: placeholder)
    }

    @Test
    fun `a booking without a service is unchanged`() {
        val saved = book()
        assertEquals(Appointment.PaymentStatus.NOT_REQUIRED, saved.paymentStatus)
        assertNull(saved.serviceId)
        assertNull(saved.serviceTitle)
        assertNull(saved.paymentAmountMinor)
        assertNull(saved.paymentCurrency)
        assertNull(saved.paymentType)
        assertEquals(Appointment.Status.CONFIRMED, saved.status)
    }

    @Test
    fun `a priced service makes the visit pay in clinic with the price snapshot`() {
        priced(doctorService(), 90_000L to null)
        val saved = book(serviceId = 11)
        assertEquals(Appointment.PaymentStatus.PAY_IN_CLINIC, saved.paymentStatus)
        assertEquals(ServicePaymentType.PAY_LATER, saved.paymentType)
        assertEquals(90_000L, saved.paymentAmountMinor)
        assertEquals("UZS", saved.paymentCurrency)
        assertEquals(11L, saved.serviceId)
        assertEquals("Consultation", saved.serviceTitle)
        assertEquals(Appointment.Status.CONFIRMED, saved.status)
    }

    @Test
    fun `the location's price wins over the general price`() {
        val loc = DoctorLocation(id = 40, doctor = doctor, label = "Main")
        `when`(locations.findByDoctorIdOrderByIsPrimaryDescIdAsc(5)).thenReturn(listOf(loc))
        priced(doctorService(), 90_000L to null, 120_000L to loc)
        assertEquals(120_000L, book(serviceId = 11, locationId = 40).paymentAmountMinor)
    }

    @Test
    fun `the desk price equals the patient booking's price for the same service and location`() {
        val loc = DoctorLocation(id = 40, doctor = doctor, label = "Main")
        `when`(locations.findByDoctorIdOrderByIsPrimaryDescIdAsc(5)).thenReturn(listOf(loc))
        val rows = priced(doctorService(), 90_000L to null, 120_000L to loc)
        // The patient booking prices with this call (PatientController.bookAppointment).
        val patientPrice = DoctorServicePricing.pickPaymentPrice(rows, 40)!!
        val saved = book(serviceId = 11, locationId = 40)
        assertEquals(patientPrice.amountMinor, saved.paymentAmountMinor)
        assertEquals(patientPrice.currency, saved.paymentCurrency)
    }

    @Test
    fun `a pay-now service is also pay in clinic at the desk`() {
        priced(doctorService(type = ServicePaymentType.PAY_NOW), 90_000L to null)
        val saved = book(serviceId = 11)
        assertEquals(Appointment.PaymentStatus.PAY_IN_CLINIC, saved.paymentStatus)
        assertEquals(ServicePaymentType.PAY_LATER, saved.paymentType)
    }

    @Test
    fun `a free service keeps the service and needs no payment`() {
        doctorService(free = true)
        val saved = book(serviceId = 11)
        assertEquals(Appointment.PaymentStatus.NOT_REQUIRED, saved.paymentStatus)
        assertEquals("Consultation", saved.serviceTitle)
        assertEquals(11L, saved.serviceId)
        assertNull(saved.paymentAmountMinor)
        assertNull(saved.paymentType)
    }

    @Test
    fun `a price of zero needs no payment`() {
        priced(doctorService(), 0L to null)
        val saved = book(serviceId = 11)
        assertEquals(Appointment.PaymentStatus.NOT_REQUIRED, saved.paymentStatus)
        assertEquals(11L, saved.serviceId)
        assertEquals("Consultation", saved.serviceTitle)
        assertNull(saved.paymentAmountMinor)
        assertNull(saved.paymentCurrency)
        assertNull(saved.paymentType)
    }

    @Test
    fun `a catalogue item gives its own price, currency and title`() {
        catalogItem()
        val saved = book(catalogItemId = 21)
        assertEquals(Appointment.PaymentStatus.PAY_IN_CLINIC, saved.paymentStatus)
        assertEquals(ServicePaymentType.PAY_LATER, saved.paymentType)
        assertEquals(150_000L, saved.paymentAmountMinor)
        assertEquals("USD", saved.paymentCurrency)
        assertEquals("Cleaning", saved.serviceTitle)
    }

    @Test
    fun `a long catalogue title is cut to 160 characters without splitting one`() {
        catalogItem(title = "a".repeat(159) + "\uD83E\uDDB7" + "b")
        assertEquals("a".repeat(159) + "\uD83E\uDDB7", book(catalogItemId = 21).serviceTitle)
    }

    @Test
    fun `a catalogue item links the doctor's mirrored service when there is one`() {
        catalogItem()
        assertNull(book(catalogItemId = 21).serviceId)

        val mirror = DoctorService(id = 31, doctor = doctor, title = "Cleaning")
        `when`(doctorServices.findByDoctor_IdAndSourceCatalogItem_Id(5, 21)).thenReturn(mirror)
        assertEquals(31L, book(catalogItemId = 21).serviceId)

        mirror.isActive = false
        assertNull(book(catalogItemId = 21).serviceId)
    }

    @Test
    fun `a catalogue item of another clinic is refused`() {
        catalogItem(of = otherClinic)
        refused("Selected service not found") { book(catalogItemId = 21) }
    }

    @Test
    fun `an unknown catalogue item is refused`() {
        refused("Selected service not found") { book(catalogItemId = 99) }
    }

    @Test
    fun `an inactive catalogue item is refused`() {
        catalogItem(active = false)
        refused("Selected service is not active") { book(catalogItemId = 21) }
    }

    @Test
    fun `a priced catalogue item without a real currency code is refused`() {
        catalogItem(currency = " u ")
        refused("Selected service has no price configured") { book(catalogItemId = 21) }
    }

    @Test
    fun `a free catalogue item needs no payment`() {
        catalogItem(price = 0)
        val saved = book(catalogItemId = 21)
        assertEquals(Appointment.PaymentStatus.NOT_REQUIRED, saved.paymentStatus)
        assertEquals("Cleaning", saved.serviceTitle)
        assertNull(saved.paymentAmountMinor)
    }

    @Test
    fun `a doctor without a practice clinic cannot book a catalogue item`() {
        catalogItem()
        doctor.practiceClinic = null
        refused("Selected service not found") { book(catalogItemId = 21) }
    }

    @Test
    fun `a catalogue item assigned to other doctors only is refused`() {
        catalogItem(forAll = false)
        `when`(clinicCatalog.explicitAssignmentIds(21)).thenReturn(listOf(6L))
        refused("Selected service not found") { book(catalogItemId = 21) }
    }

    @Test
    fun `a catalogue item assigned to this doctor is accepted`() {
        catalogItem(forAll = false)
        `when`(clinicCatalog.explicitAssignmentIds(21)).thenReturn(listOf(6L, 5L))
        val saved = book(catalogItemId = 21)
        assertEquals(Appointment.PaymentStatus.PAY_IN_CLINIC, saved.paymentStatus)
        assertEquals(150_000L, saved.paymentAmountMinor)
    }

    @Test
    fun `an unknown service is refused`() {
        refused("Selected service not found") { book(serviceId = 99) }
    }

    @Test
    fun `another doctor's service is refused`() {
        priced(doctorService(owner = otherDoctor), 90_000L to null)
        refused("does not belong") { book(serviceId = 11) }
    }

    @Test
    fun `an inactive service is refused`() {
        priced(doctorService(active = false), 90_000L to null)
        refused("Selected service is not active") { book(serviceId = 11) }
    }

    @Test
    fun `a service without a price is refused`() {
        doctorService()
        refused("Selected service has no price configured") { book(serviceId = 11) }
    }

    @Test
    fun `both ids together are refused`() {
        refused("Send serviceId or catalogItemId, not both") { book(serviceId = 11, catalogItemId = 21) }
    }

    @Test
    fun `a priced service on a video visit is refused`() {
        priced(doctorService(), 90_000L to null)
        refused("A paid service cannot be booked as a video visit here") { book(serviceId = 11, isVideo = true) }
    }

    @Test
    fun `a refused booking saves nothing`() {
        catalogItem(of = otherClinic)
        assertThrows(IllegalArgumentException::class.java) { book(catalogItemId = 21) }
        verify(appts, never()).save(any(Appointment::class.java) ?: placeholder)
        verify(notifications, never()).save(any(Notification::class.java) ?: placeholderNotification)
    }

    @Test
    fun `the push is sent after the commit, not inside the transaction`() {
        book()
        verify(notifications).sendPatientNotificationAfterCommit(anyString(), any(Notification::class.java) ?: placeholderNotification, anyMap())
        verify(notifications, never()).sendPatientNotification(anyString(), any(Notification::class.java) ?: placeholderNotification, anyMap())
    }
}
