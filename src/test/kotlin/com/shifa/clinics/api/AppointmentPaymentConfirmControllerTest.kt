package com.shifa.clinics.api

import com.shifa.clinics.api.dto.ConfirmAppointmentPaymentRequest
import com.shifa.clinics.api.dto.ConfirmAppointmentPaymentResponse
import com.shifa.clinics.application.AppointmentPaymentConfirmationService
import com.shifa.clinics.application.ConfirmedPayment
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.domain.TreatmentPlanPayment.PaymentMethod
import com.shifa.patients.domain.PatientProfile
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import com.shifa.shared.api.IdempotencyFilter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.springframework.mock.web.MockHttpServletRequest
import java.time.OffsetDateTime

/** BE-W6: the answer mapping, and the route never runs without the idempotency filter in front of it. */
class AppointmentPaymentConfirmControllerTest {

    private var result: ConfirmedPayment? = null
    private val service = mock(AppointmentPaymentConfirmationService::class.java) { inv ->
        if (inv.method.name == "confirm") result else RETURNS_DEFAULTS.answer(inv)
    }
    private val controller = AppointmentPaymentConfirmController(service)
    private val body = ConfirmAppointmentPaymentRequest(amountMinor = 100, method = PaymentMethod.CASH)

    private fun refused(key: String?, path: String): CodedStatusException = assertThrows<CodedStatusException> {
        controller.confirmAppointmentPayment("principal", 3L, 8L, key, body, MockHttpServletRequest("POST", path))
    }

    @Test
    fun `a confirm answers with the reference, the booked amount and the clinic channel`() {
        val clinic = Clinic(id = 3L, name = "C")
        val plan = TreatmentPlan(id = 1L, clinic = clinic, patient = PatientProfile(id = 7L, fullName = "P"))
        val payment = TreatmentPlanPayment(
            id = 100L, plan = plan, amountMinor = 80_000, currency = "UZS", method = PaymentMethod.CARD_EXTERNAL, memo = "less",
            paymentNumber = 131L, reference = "R-1", serviceId = 40L, serviceTitle = "Consultation", expectedAmountMinor = 100_000,
            recordedAt = OffsetDateTime.parse("2026-12-22T15:00:00+05:00"),
        )
        result = ConfirmedPayment(payment, 1L, 3L, 8L, 5L, "Desk")

        val answer = controller.confirmAppointmentPayment(
            "principal", 3L, 8L, "key-12345678", body, MockHttpServletRequest("POST", "/api/clinics/3/finance/appointments/8/confirm-payment"),
        )

        val expected = ConfirmAppointmentPaymentResponse(
            paymentId = 100L, paymentNumber = 131L, paymentRef = "PAY-131", appointmentId = 8L, clinicId = 3L, amountMinor = 80_000,
            currency = "UZS", expectedAmountMinor = 100_000, method = "CARD_EXTERNAL", reference = "R-1", note = "less", serviceId = 40L,
            serviceTitle = "Consultation", paidAt = "2026-12-22T10:00:00Z", confirmedByUserId = 5L, confirmedByName = "Desk",
            paymentChannel = "CLINIC", appointmentPaymentStatus = "PAID", treatmentPlanId = 1L,
        )
        assertEquals(expected, answer)
    }

    @Test
    fun `a missing key or a path the filter does not cover is refused before the use-case`() {
        val canonical = "/api/clinics/3/finance/appointments/8/confirm-payment"
        for ((key, path) in listOf(null to canonical, " " to canonical, "key-12345678" to "/api/clinics/3/finance/appointments/8/other")) {
            val e = refused(key, path)
            assertEquals(400, e.statusCode.value())
            assertEquals(ErrorCode.IDEMPOTENCY_KEY_INVALID, e.code)
        }
        assertTrue(mockingDetails(service).invocations.isEmpty())
        // Spring binds "+8" to 8, so the filter covers that form too.
        assertTrue(IdempotencyFilter.covers("/api/clinics/3/finance/appointments/+8/confirm-payment"))
    }
}
