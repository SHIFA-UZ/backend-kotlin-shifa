package com.shifa.notifications.api.dto

import com.shifa.notifications.application.NotificationDetails
import com.shifa.notifications.domain.Notification

data class NotificationDto(
    val id: Long,
    val title: String,
    val message: String,
    val type: String,
    val appointmentId: Long?,
    val patientFormId: Long? = null,
    val documentAccessRequestId: Long?,
    val taskId: Long? = null,
    val documentId: Long? = null,
    val patientId: Long? = null,
    val documentAccessRequestStatus: String? = null,
    val patientName: String? = null,
    val documentTitle: String? = null,
    val requestingDoctorName: String? = null,
    val createdAt: String,
    val readAt: String?,
    val treatmentPlanId: Long? = null,
    val appointmentStartAt: String? = null,
    /** Chat notifications: the conversation (`GET /messages/conversations/{id}`). */
    val conversationId: Long? = null,
    /** Care-partnership notifications: the partnership. */
    val carePartnershipId: Long? = null,
    /** APPOINTMENT_CANCELLED with a reason: DOCTOR_UNAVAILABLE, PATIENT_REQUEST, RESCHEDULED or OTHER, and the note. */
    val cancelReasonCode: String? = null,
    val cancelNote: String? = null,
    /** PAYMENT_REFUND_ISSUED: the payment (`PAY-n`, open `GET /api/patients/me/payments/{ref}`) and the refund row. */
    val paymentRef: String? = null,
    val paymentRefundId: Long? = null,
    /** PAYMENT_REFUND_ISSUED only; null on every other item. */
    val refund: NotificationRefundDto? = null,
) {
    companion object {
        fun from(d: NotificationDetails): NotificationDto {
            val n = d.notification
            return NotificationDto(
                id = n.id,
                title = n.title,
                message = n.message,
                type = n.type.name,
                appointmentId = n.appointmentId,
                patientFormId = n.patientFormId,
                documentAccessRequestId = n.documentAccessRequestId,
                taskId = n.taskId,
                documentId = n.documentId,
                patientId = n.documentPatientId,
                documentAccessRequestStatus = d.documentAccessRequestStatus,
                // BE-R7: the refund item carries no person's name.
                patientName = d.patientName.takeUnless { n.type == Notification.Type.PAYMENT_REFUND_ISSUED },
                documentTitle = d.documentTitle,
                requestingDoctorName = d.requestingDoctorName,
                createdAt = n.createdAt.toString(),
                readAt = n.readAt?.toString(),
                treatmentPlanId = n.treatmentPlanId,
                appointmentStartAt = d.appointmentStartAt?.toString(),
                conversationId = n.conversationId,
                carePartnershipId = n.carePartnershipId,
                cancelReasonCode = n.cancelReasonCode,
                cancelNote = n.cancelNote,
                paymentRef = n.paymentRef,
                paymentRefundId = n.paymentRefundId,
                refund = n.refundAmountMinor?.let { amount ->
                    NotificationRefundDto(
                        amountMinor = amount,
                        currency = n.refundCurrency.orEmpty(),
                        route = n.refundRoute.orEmpty(),
                        providerName = n.refundProviderName,
                        payeeName = n.refundPayeeName.orEmpty(),
                        reasonCode = n.refundReasonCode,
                    )
                },
            )
        }
    }
}

/**
 * The refund behind a PAYMENT_REFUND_ISSUED item. `route` is `CLINIC` (reserved `CARD`); `providerName` is the app
 * payment's provider, null for a clinic payment; `reasonCode` only `VISIT_CANCELLED`, `SERVICE_NOT_PROVIDED` or `OVERCHARGE`.
 */
data class NotificationRefundDto(
    val amountMinor: Long,
    val currency: String,
    val route: String,
    val providerName: String?,
    val payeeName: String,
    val reasonCode: String?,
)
