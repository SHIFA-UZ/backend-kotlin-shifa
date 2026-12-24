package com.shifa.clinics.application

import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.User
import com.shifa.clinics.domain.Clinic
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.patients.domain.PatientProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class AppointmentPaymentRulesTest {

    private val clinic = Clinic(id = 1L, name = "Clinic", timeZone = "Asia/Tashkent")

    private fun visit(
        startAt: Instant = Instant.parse("2026-12-22T20:30:00Z"),
        status: Appointment.Status = Appointment.Status.CONFIRMED,
        paymentStatus: Appointment.PaymentStatus = Appointment.PaymentStatus.PAY_IN_CLINIC,
        amountMinor: Long? = 50_000,
        currency: String? = "UZS",
    ) = Appointment(
        doctor = DoctorProfile(user = User(id = 1L, passwordHash = "x"), firstName = "D", lastName = "D"),
        patient = PatientProfile(id = 2L, fullName = "P"),
        startAt = startAt,
        endAt = startAt.plusSeconds(1800),
        location = "Clinic",
        status = status,
        paymentStatus = paymentStatus,
        paymentAmountMinor = amountMinor,
        paymentCurrency = currency,
    )

    private fun clockAt(instant: String) = Clock.fixed(Instant.parse(instant), ZoneOffset.UTC)

    @Test
    fun `the visit day is taken in the clinic's time zone`() {
        val v = visit()
        assertEquals(LocalDate.of(2026, 12, 23), AppointmentPaymentRules.clinicDay(v.startAt, clinic))
        assertTrue(AppointmentPaymentRules.visitDayReached(v, clinic, clockAt("2026-12-22T19:30:00Z")))
        assertFalse(AppointmentPaymentRules.visitDayReached(v, clinic, clockAt("2026-12-22T18:30:00Z")))
    }

    @Test
    fun `a bad time zone falls back to Asia-Tashkent`() {
        assertEquals(ZoneId.of("Asia/Tashkent"), AppointmentPaymentRules.zoneOf(Clinic(name = "X", timeZone = "Mars/Base")))
        assertEquals(LocalDate.of(2026, 12, 23), AppointmentPaymentRules.today(Clinic(name = "X", timeZone = ""), clockAt("2026-12-22T19:30:00Z")))
    }

    @Test
    fun `a visit awaits payment only when pay-in-clinic, open and priced`() {
        val open = setOf(Appointment.Status.CONFIRMED, Appointment.Status.IN_PROGRESS, Appointment.Status.COMPLETED)
        Appointment.Status.entries.forEach { status ->
            assertEquals(status in open, AppointmentPaymentRules.awaitsPayment(visit(status = status)), status.name)
        }
        assertFalse(AppointmentPaymentRules.awaitsPayment(visit(paymentStatus = Appointment.PaymentStatus.PAID)))
        assertFalse(AppointmentPaymentRules.awaitsPayment(visit(paymentStatus = Appointment.PaymentStatus.REFUNDED)))
        assertFalse(AppointmentPaymentRules.awaitsPayment(visit(amountMinor = null)))
        assertFalse(AppointmentPaymentRules.awaitsPayment(visit(amountMinor = 0)))
        assertFalse(AppointmentPaymentRules.awaitsPayment(visit(currency = null)))
        assertFalse(AppointmentPaymentRules.awaitsPayment(visit(currency = " ")))
    }

    @Test
    fun `a payment reference is read with or without its prefix`() {
        listOf("PAY-12", "pay-12", " 12 ", "#PAY-12", "#pay-12").forEach { assertEquals(12L, AppointmentPaymentRules.parsePaymentRef(it), it) }
        listOf("PAY-", "PAY-abc", "12a", "", "#12", "PAY--12", "1234567890123456789").forEach { assertNull(AppointmentPaymentRules.parsePaymentRef(it), it) }
        assertEquals("PAY-12", AppointmentPaymentRules.paymentRef(12))
        assertNull(AppointmentPaymentRules.paymentRef(null))
    }
}
