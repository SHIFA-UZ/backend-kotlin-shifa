package com.shifa.payments.application

import com.shifa.appointments.domain.Appointment
import com.shifa.auth.domain.User
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.notifications.application.NotificationService
import com.shifa.notifications.domain.Notification
import com.shifa.patients.domain.PatientProfile
import com.shifa.payments.domain.PaymentChannel
import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentLineSource
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.domain.PaymentRefund
import com.shifa.payments.domain.RefundReason
import com.shifa.payments.domain.RefundRoute
import com.shifa.payments.domain.RefundStatus
import java.time.Instant
import java.time.OffsetDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

class PaymentRefundNotifierTest {
    private val placeholder = Notification(title = "", message = "", type = Notification.Type.GENERAL)
    private val doctor = DoctorProfile(id = 5, user = User(id = 1, passwordHash = "x"), firstName = "Ada", lastName = "L", timeZone = "UTC")

    private fun patient(lang: String? = "en", user: User? = User(id = 9, passwordHash = "x"), phone: String? = "+998900000000", email: String? = null) =
        PatientProfile(id = 3L, fullName = "Private Patient").apply {
            language = lang
            fcmToken = "tok"
            this.user = user
            this.phone = phone
            this.email = email
        }

    private fun visit(patient: PatientProfile = patient()) = Appointment(
        id = 10, doctor = doctor, patient = patient, startAt = Instant.EPOCH, endAt = Instant.EPOCH.plusSeconds(1800), location = "Clinic",
    )

    private fun refund(amount: Long = 30_000, currency: String = "UZS", reason: RefundReason? = null) = PaymentRefund(
        id = 44, onlinePaymentId = 1, clinicId = 2, amountMinor = amount, currency = currency, route = RefundRoute.CLINIC,
        status = RefundStatus.REFUNDED, reasonCode = reason, note = "internal desk note", refundedByUserId = 8, idempotencyKey = "k-12345678",
    )

    private fun line(channel: PaymentChannel = PaymentChannel.APP, method: String = "CLICK") = PaymentLine(
        source = if (channel == PaymentChannel.APP) PaymentLineSource.ONLINE else PaymentLineSource.LEDGER, sourceId = 1, number = 12,
        channel = channel, methodCode = method, status = PaymentLineStatus.PAID, amountMinor = 100_000, refundedMinor = 0, refundCount = 0,
        currency = "UZS", occurredAt = Instant.EPOCH, paidAt = Instant.EPOCH, clinicId = 2, clinicName = "Shifa Dev Clinic",
        clinicTimeZone = "Asia/Tashkent", appointmentId = 10, appointmentStartAt = Instant.EPOCH, serviceTitle = "Consultation", isVideo = false,
        refundRequired = false, patientId = 3, patientName = "Private Patient", doctorId = 5, doctorName = "Ada L", doctorAvatarPath = null,
        confirmedByUserId = 8, confirmedByName = "Staff Member", reference = "REF-1", note = "internal desk note", hasReceipt = false,
    )

    private data class Sent(val row: Notification, val token: String?, val pushed: Notification, val data: Map<String, String>)

    /** Runs the notifier on a fresh mock and returns the saved row and the one push registered after commit. */
    @Suppress("UNCHECKED_CAST")
    private fun sendFor(refund: PaymentRefund = refund(), line: PaymentLine = line(), visit: Appointment = visit()): Sent {
        val service = mock(NotificationService::class.java)
        // The saved row gets its id, as the IDENTITY insert gives it.
        `when`(service.save(any(Notification::class.java) ?: placeholder)).thenAnswer {
            val n = it.arguments[0] as Notification
            Notification(id = 77, patient = n.patient, title = n.title, message = n.message, type = n.type, appointmentId = n.appointmentId)
        }
        PaymentRefundNotifier(service).refundIssued(refund, line, visit)
        val row = ArgumentCaptor.forClass(Notification::class.java)
        verify(service, times(1)).save(row.capture() ?: placeholder)
        val token = ArgumentCaptor.forClass(String::class.java)
        val pushed = ArgumentCaptor.forClass(Notification::class.java)
        val data = ArgumentCaptor.forClass(Map::class.java) as ArgumentCaptor<Map<String, String>>
        verify(service, times(1)).sendPatientNotificationAfterCommit(token.capture(), pushed.capture() ?: placeholder, data.capture() ?: emptyMap())
        verify(service, never()).sendPatientNotification(any(), any(Notification::class.java) ?: placeholder, anyMap() ?: emptyMap())
        return Sent(row.value, token.value, pushed.value, data.value)
    }

    @Test
    fun `saves one inbox row of type PAYMENT_REFUND_ISSUED with appointment id, payment ref and refund id`() {
        val n = sendFor().row
        assertEquals(Notification.Type.PAYMENT_REFUND_ISSUED, n.type)
        assertEquals(3L, n.patient?.id)
        assertEquals(10L, n.appointmentId)
        assertEquals("PAY-12", n.paymentRef)
        assertEquals(44L, n.paymentRefundId)
        assertEquals("Refund issued", n.title)
        assertEquals("Shifa Dev Clinic refunded 300 UZS for Consultation. The clinic returned it to you directly.", n.message)
    }

    @Test
    fun `stores amount, currency, route and payee on the inbox row, and the provider name only for an app payment`() {
        val app = sendFor(refund(1_050, "USD")).row
        assertEquals(1_050L, app.refundAmountMinor)
        assertEquals("USD", app.refundCurrency)
        assertEquals("CLINIC", app.refundRoute)
        assertEquals("Shifa Dev Clinic", app.refundPayeeName)
        assertEquals("Click", app.refundProviderName)
        val clinic = sendFor(line = line(PaymentChannel.CLINIC, "CASH")).row
        assertNull(clinic.refundProviderName)
        assertEquals("Shifa Dev Clinic", clinic.refundPayeeName)
    }

    @Test
    fun `stores the reason only for the three patient-visible codes`() {
        val expected = mapOf(
            RefundReason.VISIT_CANCELLED to "VISIT_CANCELLED",
            RefundReason.SERVICE_NOT_PROVIDED to "SERVICE_NOT_PROVIDED",
            RefundReason.OVERCHARGE to "OVERCHARGE",
            RefundReason.PATIENT_COMPLAINT to null,
            RefundReason.OTHER to null,
            null to null,
        )
        for ((reason, stored) in expected) assertEquals(stored, sendFor(refund(reason = reason)).row.refundReasonCode, reason.toString())
    }

    @Test
    fun `sends no push when the account was deleted`() {
        val deleted = User(id = 9, passwordHash = "x").apply { deletedAt = OffsetDateTime.now() }
        val sent = sendFor(visit = visit(patient(user = deleted)))
        assertNull(sent.token)
        assertEquals(Notification.Type.PAYMENT_REFUND_ISSUED, sent.row.type, "the inbox row is still written")
    }

    @Test
    fun `sends no push for an unlinked profile without phone and e-mail`() {
        assertNull(sendFor(visit = visit(patient(user = null, phone = null, email = null))).token)
    }

    @Test
    fun `still pushes for an unlinked profile that has a phone`() {
        assertEquals("tok", sendFor(visit = visit(patient(user = null, phone = "+998900000000"))).token)
    }

    @Test
    fun `registers one push after commit whose extra data is exactly notificationId and paymentRef`() {
        val sent = sendFor()
        assertEquals("tok", sent.token)
        assertEquals(77L, sent.pushed.id)
        assertEquals(10L, sent.pushed.appointmentId, "FcmService sends appointmentId from the row")
        assertEquals(mapOf("notificationId" to "77", "paymentRef" to "PAY-12"), sent.data)
    }

    @Test
    fun `puts no reason in the push for any reason code`() {
        for (reason in RefundReason.entries + listOf(null)) {
            val sent = sendFor(refund(reason = reason))
            assertEquals(setOf("notificationId", "paymentRef"), sent.data.keys, reason.toString())
            // Besides extraData, FcmService pushes the row's title, message and id keys.
            for (text in listOf(sent.pushed.title, sent.pushed.message) + sent.data.values) {
                RefundReason.entries.forEach { assertFalse(it.name in text, "$reason: $text") }
                listOf("internal desk note", "Private Patient", "Staff Member").forEach { assertFalse(it in text, "$reason: $text") }
            }
        }
    }

    @Test
    fun `uses the patient's language`() {
        val n = sendFor(visit = visit(patient(lang = "ru"))).row
        assertEquals("Возврат оформлен", n.title)
        assertEquals("Shifa Dev Clinic: возврат 300 UZS за «Consultation». Клиника вернула деньги вам напрямую.", n.message)
    }

    @Test
    fun `does nothing when the appointment is gone`() {
        val service = mock(NotificationService::class.java)
        PaymentRefundNotifier(service).refundIssued(refund(), line(), null)
        verifyNoInteractions(service)
    }

    @Test
    fun `the amount text is exact`() {
        val cases = listOf(
            Triple(125_000_000L, "UZS", "1\u00A0250\u00A0000 UZS"),
            Triple(49L, "UZS", "0.49 UZS"),
            Triple(1_050L, "USD", "10.50 USD"),
            Triple(100_005L, "UZS", "1\u00A0000.05 UZS"),
        )
        for ((minor, currency, text) in cases) {
            assertEquals(
                "Shifa Dev Clinic refunded $text for Consultation. The clinic returned it to you directly.",
                sendFor(refund(minor, currency)).row.message,
            )
        }
    }
}
