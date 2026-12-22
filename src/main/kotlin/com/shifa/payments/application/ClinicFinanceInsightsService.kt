package com.shifa.payments.application

import com.shifa.clinics.application.ApprovalsQueryService
import com.shifa.clinics.application.AppointmentPaymentRules
import com.shifa.clinics.application.ClinicFinanceAccessService
import com.shifa.clinics.application.Clinics
import com.shifa.clinics.application.ToApproveSummary
import com.shifa.payments.domain.FinancePeriod
import com.shifa.payments.domain.PaymentChannel
import com.shifa.payments.domain.ChannelSums
import com.shifa.payments.domain.DoctorSums
import com.shifa.payments.domain.HeatCell
import com.shifa.payments.domain.ServiceSums
import com.shifa.payments.domain.TrendCell
import com.shifa.payments.infrastructure.FinanceInsightsJdbc
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

/** The Insights request, as the route received it; the service validates every value. */
data class ClinicFinanceInsightsQuery(val period: String, val doctorId: Long?, val channel: String?, val currency: String?)

/** One trend bucket: payments **paid** in `[from, to)` (local dates), with their refunds whenever those were made. */
data class TrendBucket(
    val from: LocalDate,
    val to: LocalDate,
    val paymentCount: Long,
    val appCollectedMinor: Long,
    val clinicCollectedMinor: Long,
    val refundedMinor: Long,
) {
    val collectedMinor: Long get() = appCollectedMinor + clinicCollectedMinor
}

/** Top items plus the remainder of the same filter, so items + other = the whole. */
data class Ranked<T>(val items: List<T>, val otherPaymentCount: Long, val otherCollectedMinor: Long)

/** Everything one Insights answer shows, for ONE currency. Every figure is computed here, none in the app. */
data class ClinicFinanceInsights(
    val periodCode: String,
    val period: FinancePeriod,
    val timeZone: String,
    val currency: String,
    val otherCurrencies: List<String>,
    val app: ChannelSums,
    val clinic: ChannelSums,
    val previousCollectedMinor: Long,
    val toApprove: ToApproveSummary,
    val trend: List<TrendBucket>,
    val byService: Ranked<ServiceSums>,
    val byDoctor: Ranked<DoctorSums>,
    val heatmap: List<HeatCell>,
) {
    val paymentCount: Long get() = app.paymentCount + clinic.paymentCount
    val grossMinor: Long get() = app.grossMinor + clinic.grossMinor
    val refundedMinor: Long get() = app.refundedMinor + clinic.refundedMinor
    val refundCount: Long get() = app.refundCount + clinic.refundCount
    val collectedMinor: Long get() = app.collectedMinor + clinic.collectedMinor

    /** `(current − previous) × 100 / previous`, half up; null when the previous window collected nothing. */
    val deltaPercent: Int? get() = percent(collectedMinor - previousCollectedMinor, previousCollectedMinor)

    /** [part] as a whole percent of the collected total, half up; null when the total is 0. */
    fun sharePercent(part: Long): Int? = percent(part, collectedMinor)

    /** The single largest heat-map cell; on a tie the earlier weekday, then the earlier hour (the cells come in that order). */
    val busiest: HeatCell? get() = heatmap.maxByOrNull { it.paidVisits }

    // ponytail: a percent beyond Int (previous window of a few minor units) is capped at Int.MAX_VALUE; widen the field if it matters.
    private fun percent(part: Long, whole: Long): Int? = if (whole == 0L) {
        null
    } else {
        BigDecimal.valueOf(part).multiply(HUNDRED).divide(BigDecimal.valueOf(whole), 0, RoundingMode.HALF_UP)
            .coerceIn(INT_MIN, INT_MAX).toInt()
    }

    private companion object {
        val HUNDRED: BigDecimal = BigDecimal.valueOf(100)
        val INT_MIN: BigDecimal = BigDecimal.valueOf(Int.MIN_VALUE.toLong())
        val INT_MAX: BigDecimal = BigDecimal.valueOf(Int.MAX_VALUE.toLong())
    }
}

/**
 * Finances › Insights (BE-R4): totals, delta, trend, by service, by doctor, heat map and "to approve" for one clinic and
 * one currency. OWNER and CLINIC_ADMIN only, checked here. Every query composes History's [LineFilter], and all of one
 * answer read one snapshot.
 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class ClinicFinanceInsightsService(
    private val insights: FinanceInsightsJdbc,
    private val financeAccess: ClinicFinanceAccessService,
    private val clinics: Clinics,
    private val approvals: ApprovalsQueryService,
    private val clock: Clock,
) {
    fun insights(principal: Any, clinicId: Long, query: ClinicFinanceInsightsQuery): ClinicFinanceInsights {
        financeAccess.assertFinanceAdmin(principal, clinicId)
        val channel = query.channel?.let { c -> PaymentChannel.entries.firstOrNull { it.name == c } ?: invalid("channel") }
        if (query.currency != null && !CURRENCY.matches(query.currency)) invalid("currency")
        val clinic = clinics.findById(clinicId).orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Clinic not found") }
        val zone = AppointmentPaymentRules.zoneOf(clinic)
        val period = query.period.takeIf { it in PERIODS }?.let { FinancePeriod.resolve(it, zone, clock) } ?: invalid("period")
        val currency = query.currency ?: clinic.currency
        val from = checkNotNull(period.from)
        val to = checkNotNull(period.to)
        val fromDate = checkNotNull(period.fromDate)

        // History's filter for the same parameters, plus the currency: the KPI test compares the two.
        fun filter(from: Instant?, to: Instant?, currency: String?) = LineFilter().clinic(clinicId)
            .statuses(ClinicPaymentHistoryService.CLINIC_STATUSES).currency(currency).doctor(query.doctorId).channel(channel)
            .paidFrom(from).paidBefore(to)
        val f = filter(from, to, currency)

        val sums = insights.channelSums(f).associateBy { it.channel }
        val app = sums[PaymentChannel.APP] ?: ChannelSums(PaymentChannel.APP, 0, 0, 0, 0)
        val clinicSums = sums[PaymentChannel.CLINIC] ?: ChannelSums(PaymentChannel.CLINIC, 0, 0, 0, 0)
        val totalCount = app.paymentCount + clinicSums.paymentCount
        val totalCollected = app.collectedMinor + clinicSums.collectedMinor
        val services = insights.byService(f, TOP_SERVICES)
        val doctors = insights.byDoctor(f, TOP_DOCTORS)
        val toDate = to.atZone(zone).toLocalDate()
        val monthly = period.bucket == FinancePeriod.Bucket.MONTH

        return ClinicFinanceInsights(
            periodCode = query.period,
            period = period,
            timeZone = zone.id,
            currency = currency,
            otherCurrencies = insights.currencies(filter(from, to, null)) - currency,
            app = app,
            clinic = clinicSums,
            previousCollectedMinor = insights.channelSums(filter(period.previousFrom, period.previousTo, currency)).sumOf { it.collectedMinor },
            // The write path's one definition; it ignores period, channel and currency, and checks no access (done above).
            toApprove = approvals.toApproveSummary(clinicId, query.doctorId),
            trend = trend(insights.trend(f, zone, fromDate, monthly), fromDate, toDate, monthly),
            byService = Ranked(services, totalCount - services.sumOf { it.paymentCount }, totalCollected - services.sumOf { it.collectedMinor }),
            byDoctor = Ranked(doctors, totalCount - doctors.sumOf { it.paymentCount }, totalCollected - doctors.sumOf { it.collectedMinor }),
            heatmap = insights.heatmap(f, zone),
        )
    }

    private fun invalid(parameter: String): Nothing =
        throw CodedStatusException(HttpStatus.BAD_REQUEST, "Invalid value for parameter '$parameter'", ErrorCode.VALIDATION)

    companion object {
        private val PERIODS = setOf("30d", "mtd", "3m", "6m")
        private val CURRENCY = Regex("[A-Z]{3}")
        private const val TOP_SERVICES = 8
        private const val TOP_DOCTORS = 20

        /**
         * Every bucket from [fromDate] to [toDate] (exclusive), zero-filled: 7 local days, or calendar months when
         * [monthly] ([fromDate] is then the first of a month). The last bucket ends at [toDate].
         * Candidate to fold into `FinancePeriod` (bucket edges) at the join.
         */
        private fun trend(
            cells: List<TrendCell>,
            fromDate: LocalDate,
            toDate: LocalDate,
            monthly: Boolean,
        ): List<TrendBucket> {
            fun start(i: Int): LocalDate = if (monthly) fromDate.plusMonths(i.toLong()) else fromDate.plusDays(WEEK_DAYS * i)
            val byBucket = cells.groupBy { it.bucket }
            return generateSequence(0) { it + 1 }.takeWhile { start(it) < toDate }.map { i ->
                val inBucket = byBucket[i].orEmpty()
                fun collected(c: PaymentChannel) = inBucket.filter { it.channel == c }.sumOf { it.grossMinor - it.refundedMinor }
                TrendBucket(
                    from = start(i),
                    to = minOf(start(i + 1), toDate),
                    paymentCount = inBucket.sumOf { it.paymentCount },
                    appCollectedMinor = collected(PaymentChannel.APP),
                    clinicCollectedMinor = collected(PaymentChannel.CLINIC),
                    refundedMinor = inBucket.sumOf { it.refundedMinor },
                )
            }.toList()
        }

        private const val WEEK_DAYS = 7L
    }
}
