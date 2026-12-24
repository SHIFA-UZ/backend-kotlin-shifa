package com.shifa.payments.application

import com.shifa.appointments.domain.Appointment
import com.shifa.notifications.application.NotificationService
import com.shifa.notifications.application.PatientPaymentPushI18n
import com.shifa.notifications.domain.Notification
import com.shifa.patients.domain.PatientProfile
import com.shifa.payments.domain.PaymentChannel
import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentRefund
import com.shifa.payments.domain.patientVisibleReason
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * BE-R7: the patient's PAYMENT_REFUND_ISSUED inbox item and push for one new refund row. Called by
 * [PaymentRefundService.record] inside the refund's transaction, never on a replay: the inbox row commits or rolls back
 * with the refund (unique per refund, V147), and the push is registered to leave only after the commit.
 * The push carries ids and text only; the refund values sit on the inbox row, which the patient reads signed in.
 */
@Service
class PaymentRefundNotifier(private val notifications: NotificationService) {

    @Transactional(propagation = Propagation.MANDATORY)
    fun refundIssued(refund: PaymentRefund, line: PaymentLine, appointment: Appointment?) {
        if (appointment == null) {
            log.info("Refund {} has no appointment: no patient notification", refund.id)
            return
        }
        val patient = appointment.patient
        val lang = patient.language
        val payee = line.clinicName.orEmpty()
        val saved = notifications.save(
            Notification(
                patient = patient,
                title = PatientPaymentPushI18n.refundIssuedTitle(lang),
                message = PatientPaymentPushI18n.refundIssuedClinicBody(lang, payee, amountText(refund.amountMinor, refund.currency), line.serviceTitle),
                type = Notification.Type.PAYMENT_REFUND_ISSUED,
                appointmentId = appointment.id,
                paymentRef = line.ref,
                paymentRefundId = refund.id,
                refundAmountMinor = refund.amountMinor,
                refundCurrency = refund.currency,
                refundRoute = refund.route.name,
                refundProviderName = PaymentProviders.of(line.methodCode).displayName.takeIf { line.channel == PaymentChannel.APP },
                refundPayeeName = payee,
                refundReasonCode = patientVisibleReason(refund.reasonCode?.name),
            ),
        )
        notifications.sendPatientNotificationAfterCommit(
            patient.fcmToken.takeUnless { isClosed(patient) },
            saved,
            mapOf("notificationId" to saved.id.toString(), "paymentRef" to line.ref),
        )
    }

    /**
     * No push to a closed account (the deletion keeps the token): the account was deleted, or the patient side was
     * removed from an account that kept another role (unlinked, phone and e-mail blanked; nobody can sign in to it).
     */
    private fun isClosed(patient: PatientProfile): Boolean {
        val user = patient.user
        return user?.deletedAt != null || (user == null && patient.phone.isNullOrBlank() && patient.email.isNullOrBlank())
    }

    private companion object {
        val log = LoggerFactory.getLogger(PaymentRefundNotifier::class.java)

        /**
         * Exact: `1 250 000 UZS`, `10.50 USD`, `0.49 UZS`; nothing is rounded. The groups are joined by a no-break
         * space, so a large font never breaks a line inside the amount.
         * ponytail: every currency is taken to have two minor digits, as the rest of the backend takes it; a currency
         * table when a zero- or three-digit currency is sold.
         */
        fun amountText(minor: Long, currency: String): String {
            val whole = (minor / 100).toString().reversed().chunked(3).joinToString("\u00A0").reversed()
            val part = minor % 100
            return if (part == 0L) "$whole $currency" else "$whole.${part.toString().padStart(2, '0')} $currency"
        }
    }
}
