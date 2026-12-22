package com.shifa.payments.api.dto

import com.shifa.clinics.application.ReceiptInfo
import com.shifa.payments.application.PatientPaymentDetail
import com.shifa.payments.application.PatientPaymentPage
import com.shifa.payments.application.PaymentProviders
import com.shifa.payments.domain.PaymentChannel
import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.domain.PaymentRefundLine
import com.shifa.payments.domain.patientVisibleReason
import java.time.Instant
import java.time.ZoneId

/** `GET /api/patients/me/payments` (finance BE-R6). Newest first; `last` = this is the final page. No totals. */
data class PatientPaymentPageDto(
    val content: List<PatientPaymentRowDto>,
    val last: Boolean,
    val number: Int,
    val size: Int,
    val totalElements: Long,
    val totalPages: Int,
) {
    companion object {
        fun of(p: PatientPaymentPage, photoUrl: (String?) -> String?): PatientPaymentPageDto {
            val totalPages = ((p.totalElements + p.size - 1) / p.size).toInt()
            return PatientPaymentPageDto(
                content = p.lines.map { PatientPaymentRowDto.of(it, photoUrl) },
                last = p.page.toLong() + 1 >= totalPages,
                number = p.page,
                size = p.size,
                totalElements = p.totalElements,
                totalPages = totalPages,
            )
        }
    }
}

/** One payment of the patient. Dates (`paidOn`) are the clinic's local day, `Asia/Tashkent` without a clinic. */
data class PatientPaymentRowDto(
    val ref: String,
    val status: String,
    val channel: String,
    val amountMinor: Long,
    val refundedMinor: Long,
    val currency: String,
    val occurredAt: Instant,
    val paidOn: String,
    val providerCode: String?,
    val providerName: String?,
    val clinicMethod: String?,
    val serviceTitle: String?,
    val appointmentId: Long,
    val isVideo: Boolean?,
    val doctorName: String?,
    val clinicName: String?,
    val doctorPhotoUrl: String?,
    val refundDue: Boolean,
    val hasReceipt: Boolean,
) {
    companion object {
        fun of(l: PaymentLine, photoUrl: (String?) -> String?): PatientPaymentRowDto {
            val app = l.channel == PaymentChannel.APP
            return PatientPaymentRowDto(
                ref = l.ref,
                status = l.status.name,
                channel = l.channel.name,
                amountMinor = l.amountMinor,
                refundedMinor = l.refundedMinor,
                currency = l.currency,
                occurredAt = l.occurredAt,
                paidOn = localDay(l.occurredAt, l.clinicTimeZone),
                providerCode = l.methodCode.takeIf { app },
                providerName = if (app) PaymentProviders.of(l.methodCode).displayName else null,
                clinicMethod = l.methodCode.takeIf { !app },
                serviceTitle = l.serviceTitle,
                appointmentId = requireNotNull(l.appointmentId) { "a patient line always has its appointment" },
                isVideo = l.isVideo,
                doctorName = l.doctorName,
                clinicName = l.clinicName,
                doctorPhotoUrl = photoUrl(l.doctorAvatarPath),
                refundDue = l.refundRequired == true && l.collectedMinor > 0 && l.status != PaymentLineStatus.FAILED,
                hasReceipt = l.hasReceipt,
            )
        }
    }
}

/** `GET /api/patients/me/payments/{ref}`: the row's fields plus these. No note, desk reference or confirming user. */
data class PatientPaymentDetailDto(
    val ref: String,
    val status: String,
    val channel: String,
    val amountMinor: Long,
    val refundedMinor: Long,
    val currency: String,
    val occurredAt: Instant,
    val paidOn: String,
    val providerCode: String?,
    val providerName: String?,
    val clinicMethod: String?,
    val serviceTitle: String?,
    val appointmentId: Long,
    val isVideo: Boolean?,
    val doctorName: String?,
    val clinicName: String?,
    val doctorPhotoUrl: String?,
    val refundDue: Boolean,
    val hasReceipt: Boolean,
    /** Null for a failed attempt. */
    val paidAt: Instant?,
    /** The clinic's name, else the doctor's. */
    val payeeName: String?,
    val doctorId: Long?,
    val appointmentStartAt: Instant?,
    /** Oldest first. */
    val refunds: List<PatientRefundDto>,
    /** Null when there is none; the file is downloaded from `…/{ref}/receipt`. */
    val receipt: PatientReceiptDto?,
) {
    companion object {
        fun of(d: PatientPaymentDetail, photoUrl: (String?) -> String?): PatientPaymentDetailDto {
            val l = d.line
            val row = PatientPaymentRowDto.of(l, photoUrl)
            return PatientPaymentDetailDto(
                ref = row.ref, status = row.status, channel = row.channel, amountMinor = row.amountMinor,
                refundedMinor = row.refundedMinor, currency = row.currency, occurredAt = row.occurredAt, paidOn = row.paidOn,
                providerCode = row.providerCode, providerName = row.providerName, clinicMethod = row.clinicMethod,
                serviceTitle = row.serviceTitle, appointmentId = row.appointmentId, isVideo = row.isVideo,
                doctorName = row.doctorName, clinicName = row.clinicName, doctorPhotoUrl = row.doctorPhotoUrl,
                refundDue = row.refundDue, hasReceipt = row.hasReceipt,
                paidAt = l.paidAt,
                payeeName = l.clinicName ?: l.doctorName,
                doctorId = l.doctorId,
                appointmentStartAt = l.appointmentStartAt,
                refunds = d.refunds.map { PatientRefundDto.of(it, l.clinicTimeZone) },
                receipt = d.receipt?.let(PatientReceiptDto::of),
            )
        }
    }
}

/** A refund as the patient sees it: no note, no staff name; `reasonCode` only for the three patient-visible codes. */
data class PatientRefundDto(
    val id: Long,
    val amountMinor: Long,
    val currency: String,
    val route: String,
    val status: String,
    val refundedAt: Instant,
    val refundedOn: String,
    val reasonCode: String?,
    /** Card route only; always null in this version. */
    val expectedDaysMin: Int? = null,
    val expectedDaysMax: Int? = null,
) {
    companion object {
        fun of(r: PaymentRefundLine, clinicTimeZone: String?) = PatientRefundDto(
            id = r.id,
            amountMinor = r.amountMinor,
            currency = r.currency,
            route = r.route,
            status = r.status,
            refundedAt = r.createdAt,
            refundedOn = localDay(r.createdAt, clinicTimeZone),
            reasonCode = patientVisibleReason(r.reasonCode),
        )
    }
}

/** Kind `FILE` only in this version (`PROVIDER_LINK` is reserved). Never a path or a link. */
data class PatientReceiptDto(val kind: String, val fileName: String, val contentType: String, val sizeBytes: Long) {
    companion object {
        fun of(r: ReceiptInfo) = PatientReceiptDto("FILE", r.fileName, r.contentType, r.sizeBytes)
    }
}

private val FALLBACK_ZONE: ZoneId = ZoneId.of("Asia/Tashkent")

/** The local date of [at] in the clinic's zone; `Asia/Tashkent` when there is no clinic or its zone is not valid. */
private fun localDay(at: Instant, timeZone: String?): String {
    val zone = timeZone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: FALLBACK_ZONE
    return at.atZone(zone).toLocalDate().toString()
}
