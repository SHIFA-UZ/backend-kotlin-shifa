package com.shifa.payments.api.dto

import com.shifa.clinics.application.ToApproveSummary
import com.shifa.payments.application.ClinicFinanceInsights
import com.shifa.payments.application.Ranked
import com.shifa.payments.application.TrendBucket
import com.shifa.payments.domain.ChannelSums
import com.shifa.payments.domain.DoctorSums
import com.shifa.payments.domain.HeatCell
import com.shifa.payments.domain.ServiceSums
import java.time.Instant
import java.time.LocalDate

/** The period's bounds as the server computed them in the clinic's time zone; `to` and `previousTo` are exclusive. */
data class InsightsPeriodDto(
    val code: String,
    val from: Instant,
    val to: Instant,
    val previousFrom: Instant,
    val previousTo: Instant,
    val timeZone: String,
    /** `WEEK` or `MONTH`. */
    val bucket: String,
)

data class InsightsCollectedDto(
    val paymentCount: Long,
    val grossMinor: Long,
    val refundedMinor: Long,
    val refundCount: Long,
    val collectedMinor: Long,
    val previousCollectedMinor: Long,
    /** Null when the previous window collected nothing. A later refund changes an earlier period's figure. */
    val deltaPercent: Int?,
)

data class InsightsChannelDto(
    val paymentCount: Long,
    val grossMinor: Long,
    val refundedMinor: Long,
    val refundCount: Long,
    val collectedMinor: Long,
    /** Null when the total collected is 0. */
    val sharePercent: Int?,
)

/** `from` and `to` are local dates, `to` exclusive. */
data class InsightsTrendDto(
    val from: LocalDate,
    val to: LocalDate,
    val paymentCount: Long,
    val appCollectedMinor: Long,
    val clinicCollectedMinor: Long,
    val collectedMinor: Long,
    val refundedMinor: Long,
)

data class InsightsServiceDto(
    val serviceTitle: String?,
    val paymentCount: Long,
    val appCollectedMinor: Long,
    val clinicCollectedMinor: Long,
    val collectedMinor: Long,
)

data class InsightsServicesDto(val items: List<InsightsServiceDto>, val otherPaymentCount: Long, val otherCollectedMinor: Long)

data class InsightsDoctorDto(val doctorId: Long?, val doctorName: String?, val paymentCount: Long, val collectedMinor: Long, val sharePercent: Int?)

data class InsightsDoctorsDto(val items: List<InsightsDoctorDto>, val otherPaymentCount: Long, val otherCollectedMinor: Long)

/** `weekday` 1 = Monday … 7 = Sunday, `hour` 0–23, both in the clinic's time zone. */
data class InsightsHeatCellDto(val weekday: Int, val hour: Int, val paidVisits: Long)

/** `GET /api/clinics/{clinicId}/finance/insights`: every figure is of [currency] only; [otherCurrencies] lists the rest. */
data class ClinicFinanceInsightsDto(
    val period: InsightsPeriodDto,
    val currency: String,
    val otherCurrencies: List<String>,
    val collected: InsightsCollectedDto,
    val app: InsightsChannelDto,
    val clinic: InsightsChannelDto,
    /** The Approvals summary as is: `count` is the badge (all doctors), `totals` one entry per currency for the doctor filter. */
    val toApprove: ToApproveSummary,
    val trend: List<InsightsTrendDto>,
    val byService: InsightsServicesDto,
    val byDoctor: InsightsDoctorsDto,
    /** Only non-zero cells. */
    val heatmap: List<InsightsHeatCellDto>,
    /** The single busiest cell; null when the heat map is empty. */
    val busiestWeekday: Int?,
    val busiestHour: Int?,
) {
    companion object {
        fun from(i: ClinicFinanceInsights): ClinicFinanceInsightsDto {
            val p = i.period
            fun channel(s: ChannelSums) =
                InsightsChannelDto(s.paymentCount, s.grossMinor, s.refundedMinor, s.refundCount, s.collectedMinor, i.sharePercent(s.collectedMinor))
            return ClinicFinanceInsightsDto(
                period = InsightsPeriodDto(
                    code = i.periodCode,
                    from = checkNotNull(p.from),
                    to = checkNotNull(p.to),
                    previousFrom = checkNotNull(p.previousFrom),
                    previousTo = checkNotNull(p.previousTo),
                    timeZone = i.timeZone,
                    bucket = p.bucket.name,
                ),
                currency = i.currency,
                otherCurrencies = i.otherCurrencies,
                collected = InsightsCollectedDto(
                    i.paymentCount, i.grossMinor, i.refundedMinor, i.refundCount, i.collectedMinor, i.previousCollectedMinor, i.deltaPercent,
                ),
                app = channel(i.app),
                clinic = channel(i.clinic),
                toApprove = i.toApprove,
                trend = i.trend.map(::trend),
                byService = services(i.byService),
                byDoctor = InsightsDoctorsDto(
                    i.byDoctor.items.map { doctor(it, i.sharePercent(it.collectedMinor)) },
                    i.byDoctor.otherPaymentCount,
                    i.byDoctor.otherCollectedMinor,
                ),
                heatmap = i.heatmap.map(::heatCell),
                busiestWeekday = i.busiest?.weekday,
                busiestHour = i.busiest?.hour,
            )
        }

        private fun trend(b: TrendBucket) =
            InsightsTrendDto(b.from, b.to, b.paymentCount, b.appCollectedMinor, b.clinicCollectedMinor, b.collectedMinor, b.refundedMinor)

        private fun services(r: Ranked<ServiceSums>) = InsightsServicesDto(
            r.items.map { InsightsServiceDto(it.serviceTitle, it.paymentCount, it.appCollectedMinor, it.clinicCollectedMinor, it.collectedMinor) },
            r.otherPaymentCount,
            r.otherCollectedMinor,
        )

        private fun doctor(d: DoctorSums, share: Int?) = InsightsDoctorDto(d.doctorId, d.doctorName, d.paymentCount, d.collectedMinor, share)

        private fun heatCell(c: HeatCell) = InsightsHeatCellDto(c.weekday, c.hour, c.paidVisits)
    }
}
