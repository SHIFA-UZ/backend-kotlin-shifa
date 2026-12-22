package com.shifa.clinics.api.dto

import com.shifa.clinics.application.AppointmentPaymentRules
import com.shifa.clinics.application.ApprovalItem
import com.shifa.clinics.application.Approvals
import com.shifa.clinics.application.ApprovalsCount
import com.shifa.clinics.application.ConfirmedRow
import com.shifa.clinics.application.CurrencyTotal

/** `GET /api/clinics/{clinicId}/finance/approvals` (finance BE-W9). Every sum is a list of [CurrencyTotal]. */
data class ApprovalsResponse(
    val content: List<ApprovalRowDto>,
    val totalElements: Long,
    val last: Boolean,
    val page: Int,
    val size: Int,
    val counts: ApprovalCountsDto,
    val count: Long,
    val totals: List<CurrencyTotal>,
    val groups: List<ApprovalGroupDto>,
    val doctors: List<ApprovalDoctorDto>,
    val services: List<String>,
    val confirmedToday: List<ConfirmedRowDto>,
    val confirmedTodayCount: Long,
    val confirmedTodayTotals: List<CurrencyTotal>,
    val today: String,
    val timeZone: String,
    val truncated: Boolean,
) {
    companion object {
        fun from(a: Approvals) = ApprovalsResponse(
            content = a.content.map(ApprovalRowDto::from),
            totalElements = a.totalElements,
            last = a.last,
            page = a.page,
            size = a.size,
            counts = a.counts.let { ApprovalCountsDto(it.all, it.today, it.upcoming, it.overdue) },
            count = a.totalElements,
            totals = a.totals,
            groups = a.groups.map { ApprovalGroupDto(it.bucket, it.clinicDay?.toString(), it.count, it.totals) },
            doctors = a.doctors.map { ApprovalDoctorDto(it.id, it.name, it.count) },
            services = a.services,
            confirmedToday = a.confirmedToday.map(ConfirmedRowDto::from),
            confirmedTodayCount = a.confirmedToday.size.toLong(),
            confirmedTodayTotals = a.confirmedTodayTotals,
            today = a.today.toString(),
            timeZone = a.timeZone,
            truncated = a.truncated,
        )
    }
}

data class ApprovalRowDto(
    val appointmentId: Long,
    val startAt: String,
    val endAt: String,
    val clinicDay: String,
    val bucket: String,
    val canConfirm: Boolean,
    val hint: String?,
    val appointmentStatus: String,
    val patientId: Long,
    val patientName: String?,
    val doctorId: Long,
    val doctorName: String?,
    val serviceId: Long?,
    val serviceTitle: String?,
    val priceMinor: Long,
    val currency: String,
) {
    companion object {
        fun from(i: ApprovalItem) = ApprovalRowDto(
            appointmentId = i.appointment.id,
            startAt = i.appointment.startAt.toString(),
            endAt = i.appointment.endAt.toString(),
            clinicDay = i.clinicDay.toString(),
            bucket = i.bucket,
            canConfirm = i.canConfirm,
            hint = i.hint,
            appointmentStatus = i.appointment.status.name,
            patientId = requireNotNull(i.appointment.patient.id),
            patientName = i.patientName,
            doctorId = i.appointment.doctor.id,
            doctorName = i.doctorName,
            serviceId = i.appointment.serviceId,
            serviceTitle = i.appointment.serviceTitle,
            priceMinor = i.priceMinor,
            currency = i.currency,
        )
    }
}

data class ApprovalCountsDto(val all: Long, val today: Long, val upcoming: Long, val overdue: Long)

data class ApprovalDoctorDto(val id: Long, val name: String, val count: Long)

/** `GET /api/clinics/{clinicId}/finance/approvals/count`: the badge (today and overdue, all doctors). */
data class ApprovalsCountResponse(val count: Long, val totals: List<CurrencyTotal>, val truncated: Boolean) {
    companion object {
        fun from(c: ApprovalsCount) = ApprovalsCountResponse(c.count, c.totals, c.truncated)
    }
}

data class ApprovalGroupDto(val bucket: String, val clinicDay: String?, val count: Long, val totals: List<CurrencyTotal>)

data class ConfirmedRowDto(
    val paymentRef: String,
    val paymentNumber: Long,
    val appointmentId: Long,
    val patientId: Long,
    val patientName: String?,
    val doctorName: String?,
    val serviceTitle: String?,
    val amountMinor: Long,
    val currency: String,
    val method: String,
    val paidAt: String,
    val confirmedByName: String?,
    val hasReceipt: Boolean,
) {
    companion object {
        fun from(c: ConfirmedRow) = ConfirmedRowDto(
            paymentRef = requireNotNull(AppointmentPaymentRules.paymentRef(c.paymentNumber)),
            paymentNumber = c.paymentNumber,
            appointmentId = c.appointmentId,
            patientId = c.patientId,
            patientName = c.patientName,
            doctorName = c.doctorName,
            serviceTitle = c.serviceTitle,
            amountMinor = c.amountMinor,
            currency = c.currency,
            method = c.method,
            paidAt = c.paidAt.toInstant().toString(),
            confirmedByName = c.confirmedByName,
            hasReceipt = c.hasReceipt,
        )
    }
}

