package com.shifa.payments.api.dto

import com.shifa.clinics.application.ReceiptInfo
import com.shifa.payments.application.ClinicPaymentDetail
import com.shifa.payments.application.ClinicPaymentHistoryPage
import com.shifa.payments.application.PaymentProviders
import com.shifa.payments.domain.PaymentChannel
import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentRefundLine
import com.shifa.payments.domain.PaymentTotals
import java.time.Instant

/** One row of Finances › History. No storage path, no note: those are the detail's (note) or nobody's (path). */
data class ClinicPaymentRowDto(
    val ref: String,
    val number: Long,
    val channel: String,
    val status: String,
    val amountMinor: Long,
    val refundedMinor: Long,
    val collectedMinor: Long,
    val currency: String,
    val paidAt: Instant,
    val providerCode: String?,
    val providerName: String?,
    val clinicMethod: String?,
    val patientId: Long?,
    val patientName: String?,
    val appointmentId: Long?,
    val appointmentStartAt: Instant?,
    val serviceTitle: String?,
    val doctorId: Long?,
    val doctorName: String?,
    val hasReceipt: Boolean,
    /** The visit is marked for a refund and this payment still holds money (same rule as the patient list). */
    val refundDue: Boolean,
) {
    companion object {
        fun from(l: PaymentLine): ClinicPaymentRowDto {
            val app = l.channel == PaymentChannel.APP
            val provider = if (app) PaymentProviders.of(l.methodCode) else null
            return ClinicPaymentRowDto(
                ref = l.ref,
                number = l.number,
                channel = l.channel.name,
                status = l.status.name,
                amountMinor = l.amountMinor,
                refundedMinor = l.refundedMinor,
                collectedMinor = l.collectedMinor,
                currency = l.currency,
                paidAt = l.paidAt ?: l.occurredAt,
                providerCode = provider?.code,
                providerName = provider?.displayName,
                clinicMethod = l.methodCode.takeUnless { app },
                patientId = l.patientId,
                patientName = l.patientName,
                appointmentId = l.appointmentId,
                appointmentStartAt = l.appointmentStartAt,
                serviceTitle = l.serviceTitle,
                doctorId = l.doctorId,
                doctorName = l.doctorName,
                hasReceipt = l.hasReceipt,
                refundDue = l.refundDue,
            )
        }
    }
}

/** Totals of one currency over every page of the filter. Never added across currencies. */
data class PaymentTotalsDto(
    val currency: String,
    val paymentCount: Long,
    val grossMinor: Long,
    val refundedMinor: Long,
    val collectedMinor: Long,
) {
    companion object {
        fun from(t: PaymentTotals) = PaymentTotalsDto(t.currency, t.paymentCount, t.grossMinor, t.refundedMinor, t.collectedMinor)
    }
}

data class ClinicPaymentHistoryPageDto(
    val content: List<ClinicPaymentRowDto>,
    val number: Int,
    val size: Int,
    val totalElements: Long,
    val totalPages: Int,
    val totals: List<PaymentTotalsDto>,
    val timeZone: String,
    /** Null for `period = all`. */
    val from: Instant?,
    val to: Instant?,
) {
    companion object {
        fun from(p: ClinicPaymentHistoryPage) = ClinicPaymentHistoryPageDto(
            content = p.lines.map(ClinicPaymentRowDto::from),
            number = p.page,
            size = p.size,
            totalElements = p.totalElements,
            totalPages = ((p.totalElements + p.size - 1) / p.size).toInt(),
            totals = p.totals.map(PaymentTotalsDto::from),
            timeZone = p.timeZone,
            from = p.period.from,
            to = p.period.to,
        )
    }
}

data class ClinicRefundDto(
    val id: Long,
    val amountMinor: Long,
    val currency: String,
    val route: String,
    val status: String,
    val reasonCode: String?,
    val note: String?,
    val createdAt: Instant,
    val byUserId: Long,
    val byName: String?,
) {
    companion object {
        fun from(r: PaymentRefundLine) =
            ClinicRefundDto(r.id, r.amountMinor, r.currency, r.route, r.status, r.reasonCode, r.note, r.createdAt, r.byUserId, r.byName)
    }
}

/** The newest uploaded receipt. No path, no link: the file comes from `GET …/payment-history/{ref}/receipt`. */
data class ClinicReceiptDto(val fileName: String, val contentType: String, val sizeBytes: Long, val uploadedAt: Instant) {
    companion object {
        fun from(r: ReceiptInfo) = ClinicReceiptDto(r.fileName, r.contentType, r.sizeBytes, r.uploadedAt.toInstant())
    }
}

/** `PAID` (app payment), `CONFIRMED` (clinic payment) or `REFUNDED` (one per refund). Apps ignore a type they do not know. */
data class PaymentEventDto(val type: String, val at: Instant, val amountMinor: Long, val currency: String, val byUserId: Long?, val byName: String?)

data class ClinicPaymentDetailDto(
    val ref: String,
    val number: Long,
    val channel: String,
    val status: String,
    val amountMinor: Long,
    val refundedMinor: Long,
    val collectedMinor: Long,
    val currency: String,
    val paidAt: Instant,
    val providerCode: String?,
    val providerName: String?,
    val clinicMethod: String?,
    val patientId: Long?,
    val patientName: String?,
    val appointmentId: Long?,
    val appointmentStartAt: Instant?,
    val serviceTitle: String?,
    val doctorId: Long?,
    val doctorName: String?,
    val hasReceipt: Boolean,
    val refundDue: Boolean,
    val reference: String?,
    val note: String?,
    val confirmedByUserId: Long?,
    val confirmedByName: String?,
    val refundableMinor: Long,
    /** `["CLINIC"]` while money is left; `CARD` comes with the card route. */
    val refundRoutes: List<String>,
    val refunds: List<ClinicRefundDto>,
    val receipt: ClinicReceiptDto?,
    val canAttachReceipt: Boolean,
    val events: List<PaymentEventDto>,
) {
    companion object {
        fun from(d: ClinicPaymentDetail): ClinicPaymentDetailDto {
            val l = d.line
            val row = ClinicPaymentRowDto.from(l)
            val clinic = l.channel == PaymentChannel.CLINIC
            // ponytail: paid/confirmed and refunds only; audit-log rows (receipt uploads, "not collected") join when a screen needs them.
            val paid = PaymentEventDto(
                type = if (clinic) "CONFIRMED" else "PAID",
                at = row.paidAt,
                amountMinor = l.amountMinor,
                currency = l.currency,
                byUserId = l.confirmedByUserId,
                byName = l.confirmedByName,
            )
            val refunded = d.refunds.filter { it.status == "REFUNDED" }
                .map { PaymentEventDto("REFUNDED", it.createdAt, it.amountMinor, it.currency, it.byUserId, it.byName) }
            return ClinicPaymentDetailDto(
                ref = row.ref, number = row.number, channel = row.channel, status = row.status,
                amountMinor = row.amountMinor, refundedMinor = row.refundedMinor, collectedMinor = row.collectedMinor,
                currency = row.currency, paidAt = row.paidAt,
                providerCode = row.providerCode, providerName = row.providerName, clinicMethod = row.clinicMethod,
                patientId = row.patientId, patientName = row.patientName,
                appointmentId = row.appointmentId, appointmentStartAt = row.appointmentStartAt, serviceTitle = row.serviceTitle,
                doctorId = row.doctorId, doctorName = row.doctorName, hasReceipt = row.hasReceipt, refundDue = row.refundDue,
                reference = l.reference,
                note = l.note,
                confirmedByUserId = l.confirmedByUserId,
                confirmedByName = l.confirmedByName,
                refundableMinor = l.collectedMinor,
                refundRoutes = if (l.collectedMinor > 0) listOf("CLINIC") else emptyList(),
                refunds = d.refunds.map(ClinicRefundDto::from),
                receipt = d.receipt?.let(ClinicReceiptDto::from),
                canAttachReceipt = clinic,
                events = (listOf(paid) + refunded).sortedBy { it.at },
            )
        }
    }
}
