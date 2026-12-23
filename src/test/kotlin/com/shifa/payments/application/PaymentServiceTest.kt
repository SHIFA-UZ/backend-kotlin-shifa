package com.shifa.payments.application

import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.User
import com.shifa.clinics.application.InstallmentService
import com.shifa.clinics.application.TreatmentPlanFinanceService
import com.shifa.clinics.domain.InstallmentItem
import com.shifa.clinics.domain.InstallmentPlan
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.patients.domain.PatientProfile
import com.shifa.payments.domain.Payment
import com.shifa.payments.domain.PaymentGatewayCode
import com.shifa.payments.domain.PaymentKind
import com.shifa.payments.domain.PaymentStatus
import com.shifa.payments.infrastructure.ClickGateway
import com.shifa.payments.infrastructure.DoctorBillingRepository
import com.shifa.payments.infrastructure.GatewayCheckoutResult
import com.shifa.payments.infrastructure.GatewayCheckoutStatus
import com.shifa.payments.infrastructure.ManualPaymentGateway
import com.shifa.payments.infrastructure.PaymentRepository
import com.shifa.payments.infrastructure.StripeGateway
import com.shifa.shared.config.ClickProperties
import com.shifa.shared.config.PaymentProperties
import com.shifa.shared.config.StripeProperties
import java.time.Instant
import java.time.LocalDate
import java.util.Optional
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.springframework.web.server.ResponseStatusException

class PaymentServiceTest {
    private val payments = mock(PaymentRepository::class.java)
    private val appointments = mock(com.shifa.appointments.application.Appointments::class.java)
    private val patientProfiles = mock(com.shifa.patients.application.PatientProfiles::class.java)
    private val financeService = mock(TreatmentPlanFinanceService::class.java)
    private val installmentItems = mock(com.shifa.clinics.application.InstallmentItems::class.java)
    private val installmentService = mock(InstallmentService::class.java)
    private val stripeGateway = mock(StripeGateway::class.java)
    private val clickGateway = mock(ClickGateway::class.java)
    private val manualGateway = mock(ManualPaymentGateway::class.java)
    private val settlement = mock(AppointmentPaymentSettlement::class.java)
    private val clinicVisits = mock(com.shifa.clinics.application.ClinicVisits::class.java)
    private val publicUrls = mock(com.shifa.shared.PublicUrls::class.java)
    private val service = PaymentService(
        paymentRepository = payments,
        appointmentRepository = appointments,
        doctorBillingRepository = mock(DoctorBillingRepository::class.java),
        patientProfiles = patientProfiles,
        treatmentPlans = mock(com.shifa.clinics.application.TreatmentPlans::class.java),
        installmentItems = installmentItems,
        financeService = financeService,
        installmentService = installmentService,
        notificationService = mock(com.shifa.notifications.application.NotificationService::class.java),
        stripeGateway = stripeGateway,
        clickGateway = clickGateway,
        manualPaymentGateway = manualGateway,
        clickProperties = mock(ClickProperties::class.java),
        paymentProperties = PaymentProperties(),
        stripeProperties = StripeProperties().apply { secretKey = "sk_test" },
        doctorServices = mock(com.shifa.doctors.application.DoctorServices::class.java),
        doctorServicePrices = mock(com.shifa.doctors.application.DoctorServicePrices::class.java),
        settlement = settlement,
        publicUrls = publicUrls,
        clinicVisits = clinicVisits,
    )

    private val doctor = DoctorProfile(id = 5, user = User(id = 1, passwordHash = "x"), firstName = "Ada", lastName = "Lovelace")
    private val patient = PatientProfile(id = 3L, fullName = "Franco")
    private val plan = TreatmentPlan(id = 42L, clinic = Clinic(id = 1L, name = "Clinic"), patient = patient, title = "Plan")

    private fun visit(
        status: Appointment.Status = Appointment.Status.PENDING_PAYMENT,
        paymentStatus: Appointment.PaymentStatus = Appointment.PaymentStatus.PENDING,
        owner: PatientProfile = patient,
    ) = Appointment(
        id = 7L,
        doctor = doctor,
        patient = owner,
        startAt = Instant.parse("2026-07-31T12:00:00Z"),
        endAt = Instant.parse("2026-07-31T12:30:00Z"),
        location = "Clinic",
        status = status,
        paymentStatus = paymentStatus,
    )

    private fun payment(
        kind: PaymentKind = PaymentKind.CONSULTATION,
        status: PaymentStatus = PaymentStatus.PENDING,
        gateway: PaymentGatewayCode = PaymentGatewayCode.CLICK,
    ) = Payment(
        id = 11L,
        externalRef = "ref",
        gateway = gateway,
        kind = kind,
        status = status,
        amountMinor = 300_000,
        currency = "UZS",
        appointment = if (kind == PaymentKind.CONSULTATION) visit() else null,
        treatmentPlan = if (kind == PaymentKind.TREATMENT_PLAN) plan else null,
    )

    private fun checkout(apt: Appointment): PaymentService.ConsultationCheckoutResult {
        `when`(patientProfiles.findByUserId(1L)).thenReturn(Optional.of(patient))
        `when`(appointments.findByIdForUpdate(7L)).thenReturn(Optional.of(apt))
        `when`(appointments.findByIdWithDoctorAndPatient(7L)).thenReturn(Optional.of(apt))
        return service.createConsultationCheckout(userId = 1L, appointmentId = 7L, preferredGateway = null)
    }

    private fun assertRefused(status: Int, reason: String, call: () -> Unit) {
        val e = assertThrows(ResponseStatusException::class.java) { call() }
        assertEquals(status, e.statusCode.value())
        assertEquals(reason, e.reason)
    }

    private fun assertNoGatewayCall() = verifyNoInteractions(stripeGateway, clickGateway, manualGateway)

    @Test
    fun `checkout is refused for a visit of another patient`() {
        val stranger = PatientProfile(id = 4L, fullName = "Other")
        assertRefused(403, "Appointment does not belong to current patient") { checkout(visit(owner = stranger)) }
        assertNoGatewayCall()
    }

    @Test
    fun `checkout is refused for a cancelled, expired or failed visit`() {
        listOf(Appointment.Status.CANCELLED, Appointment.Status.EXPIRED, Appointment.Status.PAYMENT_FAILED).forEach { status ->
            assertRefused(400, "This appointment is no longer payable") { checkout(visit(status = status)) }
        }
        assertNoGatewayCall()
    }

    @Test
    fun `checkout is refused for a pay-in-clinic visit`() {
        listOf(Appointment.PaymentStatus.PAY_IN_CLINIC, Appointment.PaymentStatus.NOT_REQUIRED).forEach { paymentStatus ->
            assertRefused(400, "This appointment does not require online payment") {
                checkout(visit(status = Appointment.Status.CONFIRMED, paymentStatus = paymentStatus))
            }
        }
        assertNoGatewayCall()
    }

    @Test
    fun `checkout for a paid visit returns the paid payment and opens nothing`() {
        val paid = payment(status = PaymentStatus.PAID)
        `when`(payments.findFirstByAppointment_IdAndStatusOrderByCreatedAtDesc(7L, PaymentStatus.PAID)).thenReturn(paid)

        val result = checkout(visit(status = Appointment.Status.CONFIRMED, paymentStatus = Appointment.PaymentStatus.PAID))

        assertEquals(PaymentStatus.PAID.name, result.status)
        assertEquals(11L, result.paymentId)
        assertNoGatewayCall()
        verify(payments, never()).save(any(Payment::class.java) ?: paid)
    }

    @Test
    fun `marking a payment paid settles the visit once`() {
        val pending = payment()
        `when`(payments.findByExternalRef("ref")).thenReturn(pending)
        var savedStatus: PaymentStatus? = null
        var savedPaidAt: Instant? = null
        `when`(payments.save(any(Payment::class.java) ?: pending)).thenAnswer {
            val saved = it.arguments[0] as Payment
            savedStatus = saved.status
            savedPaidAt = saved.paidAt
            saved
        }

        service.markPaymentPaidByExternalRef("ref")

        verify(settlement, times(1)).onGatewayPaid(7L)
        verify(payments, times(1)).save(pending)
        assertEquals(PaymentStatus.PAID, savedStatus)
        assertNotNull(savedPaidAt)
    }

    @Test
    fun `marking a paid consultation payment paid again does nothing`() {
        val paid = payment(status = PaymentStatus.PAID)
        `when`(payments.findByExternalRef("ref")).thenReturn(paid)

        service.markPaymentPaidByExternalRef("ref")

        verify(settlement, never()).onGatewayPaid(anyLong())
        verify(payments, never()).save(any(Payment::class.java) ?: paid)
    }

    @Test
    fun `a paid plan payment is mirrored into the desk ledger with its id`() {
        mapOf(
            PaymentGatewayCode.STRIPE to TreatmentPlanPayment.PaymentMethod.STRIPE,
            PaymentGatewayCode.CLICK to TreatmentPlanPayment.PaymentMethod.CLICK,
        ).forEach { (gateway, method) ->
            clearInvocations(financeService)
            val pending = payment(kind = PaymentKind.TREATMENT_PLAN, gateway = gateway)
            `when`(payments.findByExternalRef("ref")).thenReturn(pending)
            `when`(payments.save(any(Payment::class.java) ?: pending)).thenAnswer { it.arguments[0] }

            service.markPaymentPaidByExternalRef("ref")

            verify(financeService).recordPaymentAndSync(
                planId = 42L,
                amountMinor = 300_000,
                currency = "UZS",
                method = method,
                memo = "${gateway.name} ref",
                recordedByUser = null,
                financialRecord = null,
                linkedAppointment = null,
                onlinePaymentId = 11L,
            )
            verify(financeService).onlinePaymentRecorded(42L, 11L)
            verifyNoMoreInteractions(financeService)
        }
    }

    @Test
    fun `an online plan payment pays only installments in its own currency`() {
        val schedule = InstallmentPlan(treatmentPlan = plan, totalAmountMinor = 400_000, numInstallments = 2, startDate = LocalDate.now())
        fun item(id: Long, amountMinor: Long, currency: String) = InstallmentItem(
            id = id, installmentPlan = schedule, sequenceNumber = id.toInt(), dueDate = LocalDate.now(), amountMinor = amountMinor, currency = currency,
        )
        val pending = payment(kind = PaymentKind.TREATMENT_PLAN)
        `when`(payments.findByExternalRef("ref")).thenReturn(pending)
        `when`(payments.save(any(Payment::class.java) ?: pending)).thenAnswer { it.arguments[0] }
        // The dollar installment is due first and would fit the 300 000 so'm payment.
        `when`(installmentItems.findUnpaidByTreatmentPlan(42L, listOf(InstallmentItem.Status.PENDING, InstallmentItem.Status.OVERDUE)))
            .thenReturn(listOf(item(1L, 100_000, "USD"), item(2L, 300_000, "uzs")))

        service.markPaymentPaidByExternalRef("ref")

        val paidIds = mockingDetails(installmentService).invocations.filter { it.method.name == "markInstallmentPaid" }.map { it.arguments[0] }
        assertEquals(listOf(2L), paidIds)
    }

    @Test
    fun `a replayed plan payment that is already in the ledger allocates nothing again`() {
        val paid = payment(kind = PaymentKind.TREATMENT_PLAN, status = PaymentStatus.PAID, gateway = PaymentGatewayCode.STRIPE)
        `when`(payments.findByGatewayPaymentId("cs_1")).thenReturn(paid)
        `when`(financeService.onlinePaymentRecorded(42L, 11L)).thenReturn(true)

        service.markPaymentPaidByGatewayPaymentId("cs_1")

        verifyNoInteractions(installmentItems, installmentService)
        verify(financeService).onlinePaymentRecorded(42L, 11L)
        verifyNoMoreInteractions(financeService)
    }

    @Test
    fun `a plan payment is no longer payable when the balance dropped`() {
        val planPayment = payment(kind = PaymentKind.TREATMENT_PLAN)
        `when`(financeService.planLiveTotals(42L))
            .thenReturn(TreatmentPlanFinanceService.PlanLiveTotals(500_000, 300_000, 200_000, "UZS"))
        assertFalse(service.treatmentPlanAmountStillPayable(planPayment))

        `when`(financeService.planLiveTotals(42L))
            .thenReturn(TreatmentPlanFinanceService.PlanLiveTotals(500_000, 200_000, 300_000, "UZS"))
        assertTrue(service.treatmentPlanAmountStillPayable(planPayment))
    }

    /** A new USD checkout (Stripe, the only ready provider here) and the row it saves. */
    private fun newCheckoutSaves(): Payment {
        val apt = visit().apply { paymentAmountMinor = 5_000; paymentCurrency = "USD" }
        `when`(publicUrls.absolute(anyString())).thenReturn("https://example.test/return")
        `when`(stripeGateway.createCheckout(any() ?: dummyRequest)).thenReturn(
            GatewayCheckoutResult("cs_1", "https://checkout.test/cs_1", GatewayCheckoutStatus.PENDING),
        )
        var saved: Payment? = null
        `when`(payments.save(any(Payment::class.java) ?: payment())).thenAnswer { (it.arguments[0] as Payment).also { p -> saved = p } }
        checkout(apt)
        verify(clinicVisits).clinicIdOf(apt)
        return requireNotNull(saved)
    }

    private val dummyRequest = com.shifa.payments.infrastructure.GatewayCheckoutRequest("x", 1, "USD", PaymentKind.CONSULTATION, "x", null, null, null)

    @Test
    fun `a new consultation checkout stores the clinic ClinicVisits gives`() {
        `when`(clinicVisits.clinicIdOf(any(Appointment::class.java) ?: visit())).thenReturn(7L)
        assertEquals(7L, newCheckoutSaves().clinicId)
    }

    @Test
    fun `a visit that is no clinic's visit gives a null clinic`() {
        `when`(clinicVisits.clinicIdOf(any(Appointment::class.java) ?: visit())).thenReturn(null)
        assertNull(newCheckoutSaves().clinicId)
    }

    @Test
    fun `an unknown external reference is a 404`() {
        assertRefused(404, "Payment not found") { service.markPaymentPaidByExternalRef("x") }
    }
}
