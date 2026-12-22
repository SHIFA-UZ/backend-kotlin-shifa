package com.shifa.payments.domain

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * A Finances period (`30d`, `mtd`, `3m`, `6m`, `all`) as instants, computed in the clinic's time zone. `to` is the start
 * of tomorrow (exclusive); a query compares `paid_at` with `[from, to)`. `all` has no bounds and no previous window.
 * Month steps use [LocalDate.minusMonths], which clamps the day (31 March − 1 month = end of February).
 */
data class FinancePeriod(
    val from: Instant?,
    val to: Instant?,
    val previousFrom: Instant?,
    val previousTo: Instant?,
    val fromDate: LocalDate?,
    val bucket: Bucket,
) {
    enum class Bucket { WEEK, MONTH, NONE }

    companion object {
        /** Null for a code that is not `30d`, `mtd`, `3m`, `6m` or `all`. */
        fun resolve(code: String, zone: ZoneId, clock: Clock): FinancePeriod? {
            val today = LocalDate.now(clock.withZone(zone))
            val toDate = today.plusDays(1)
            val (fromDate, bucket) = when (code) {
                "30d" -> today.minusDays(29) to Bucket.WEEK
                "mtd" -> today.withDayOfMonth(1) to Bucket.WEEK
                "3m" -> today.withDayOfMonth(1).minusMonths(2) to Bucket.WEEK
                "6m" -> today.withDayOfMonth(1).minusMonths(5) to Bucket.MONTH
                "all" -> return FinancePeriod(null, null, null, null, null, Bucket.NONE)
                else -> return null
            }
            val previous: (LocalDate) -> LocalDate = when (code) {
                "30d" -> { d -> d.minusDays(30) }
                "mtd" -> { d -> d.minusMonths(1) }
                "3m" -> { d -> d.minusMonths(3) }
                else -> { d -> d.minusMonths(6) }
            }
            fun start(d: LocalDate) = d.atStartOfDay(zone).toInstant()
            return FinancePeriod(start(fromDate), start(toDate), start(previous(fromDate)), start(previous(toDate)), fromDate, bucket)
        }
    }
}
