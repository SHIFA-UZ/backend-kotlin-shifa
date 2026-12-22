package com.shifa.payments.infrastructure

import com.shifa.payments.domain.ChannelSums
import com.shifa.payments.domain.DoctorSums
import com.shifa.payments.domain.HeatCell
import com.shifa.payments.domain.PaymentChannel
import com.shifa.payments.domain.ServiceSums
import com.shifa.payments.domain.TrendCell
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.LocalDate
import java.time.ZoneId

/**
 * Finances › Insights aggregates (BE-R4). Every query is `LINES_CTE` + `FROM_JOINS` + the caller's [LineFilter], so
 * "collected" has one definition (History's). Aggregates only, never lines; each result is bounded (2, ≤ 28, 8, 20, 168 rows).
 */
@Repository
class FinanceInsightsJdbc(private val ledger: PaymentLedgerJdbc) {

    /** Q1: one row per channel that has lines; a missing channel has none. */
    fun channelSums(f: LineFilter): List<ChannelSums> = ledger.query(
        """
            SELECT pl.channel, COUNT(*) AS payment_count,
                   COALESCE(SUM(pl.amount_minor), 0) AS gross_minor, COALESCE(SUM(pl.refunded_minor), 0) AS refunded_minor,
                   COALESCE(SUM(pl.refund_count), 0) AS refund_count
            ${PaymentLedgerSql.FROM_JOINS}
            ${f.whereSql}
            GROUP BY pl.channel
        """,
        f,
        emptyMap(),
    ) { rs, _ ->
        ChannelSums(channel(rs), rs.getLong("payment_count"), rs.getLong("gross_minor"), rs.getLong("refunded_minor"), rs.getLong("refund_count"))
    }

    /**
     * Q2: sums per bucket and channel. Week buckets are 7 local days counted from [fromDate]; month buckets are calendar
     * months, [fromDate] being the first of a month. `date − date` is whole days and `/ 7` on integers truncates.
     */
    fun trend(f: LineFilter, zone: ZoneId, fromDate: LocalDate, monthly: Boolean): List<TrendCell> {
        val local = "(pl.paid_at AT TIME ZONE :tz)"
        val bucket = if (monthly) {
            "((EXTRACT(YEAR FROM $local) - EXTRACT(YEAR FROM CAST(:fromDate AS date))) * 12 " +
                "+ EXTRACT(MONTH FROM $local) - EXTRACT(MONTH FROM CAST(:fromDate AS date)))::int"
        } else {
            "(($local::date - CAST(:fromDate AS date)) / 7)::int"
        }
        return ledger.query(
            """
                SELECT $bucket AS bucket, pl.channel, COUNT(*) AS payment_count,
                       SUM(pl.amount_minor) AS gross_minor, SUM(pl.refunded_minor) AS refunded_minor
                ${PaymentLedgerSql.FROM_JOINS}
                ${f.whereSql}
                GROUP BY 1, 2
            """,
            f,
            mapOf("tz" to zone.id, "fromDate" to fromDate),
        ) { rs, _ -> TrendCell(rs.getInt("bucket"), channel(rs), rs.getLong("payment_count"), rs.getLong("gross_minor"), rs.getLong("refunded_minor")) }
    }

    /** Q3: the [limit] services with the most collected; a line without a service title is its own group (null). */
    fun byService(f: LineFilter, limit: Int): List<ServiceSums> = ledger.query(
        """
            SELECT ${PaymentLedgerSql.SERVICE_TITLE} AS service_title, COUNT(*) AS payment_count,
                   SUM(pl.amount_minor - pl.refunded_minor) AS collected_minor,
                   COALESCE(SUM(pl.amount_minor - pl.refunded_minor) FILTER (WHERE pl.channel = 'APP'), 0) AS app_collected_minor,
                   COALESCE(SUM(pl.amount_minor - pl.refunded_minor) FILTER (WHERE pl.channel = 'CLINIC'), 0) AS clinic_collected_minor
            ${PaymentLedgerSql.FROM_JOINS}
            ${f.whereSql}
            GROUP BY 1
            ORDER BY collected_minor DESC, service_title NULLS LAST
            LIMIT :groupLimit
        """,
        f,
        mapOf("groupLimit" to limit),
    ) { rs, _ ->
        ServiceSums(rs.getString("service_title"), rs.getLong("payment_count"), rs.getLong("app_collected_minor"), rs.getLong("clinic_collected_minor"))
    }

    /** Q4: the [limit] doctors (of the visit) with the most collected; a line whose visit was deleted has no doctor (null). */
    fun byDoctor(f: LineFilter, limit: Int): List<DoctorSums> = ledger.query(
        """
            SELECT a.doctor_id, NULLIF(TRIM(CONCAT(d.first_name, ' ', d.last_name)), '') AS doctor_name,
                   COUNT(*) AS payment_count, SUM(pl.amount_minor - pl.refunded_minor) AS collected_minor
            ${PaymentLedgerSql.FROM_JOINS}
            ${f.whereSql}
            GROUP BY a.doctor_id, d.first_name, d.last_name
            ORDER BY collected_minor DESC, a.doctor_id NULLS LAST
            LIMIT :groupLimit
        """,
        f,
        mapOf("groupLimit" to limit),
    ) { rs, _ ->
        val doctorId = rs.getObject("doctor_id", Long::class.javaObjectType)
        DoctorSums(doctorId, rs.getString("doctor_name"), rs.getLong("payment_count"), rs.getLong("collected_minor"))
    }

    /**
     * Q5: distinct visits with money left (a fully refunded visit is not a paid visit), by the visit's local start.
     * Only non-empty cells, ordered by weekday and hour.
     */
    fun heatmap(f: LineFilter, zone: ZoneId): List<HeatCell> = ledger.query(
        """
            SELECT EXTRACT(ISODOW FROM a.start_at AT TIME ZONE :tz)::int AS weekday,
                   EXTRACT(HOUR FROM a.start_at AT TIME ZONE :tz)::int AS hour,
                   COUNT(DISTINCT pl.appointment_id) AS paid_visits
            ${PaymentLedgerSql.FROM_JOINS}
            ${f.whereSql} AND pl.appointment_id IS NOT NULL AND pl.amount_minor > pl.refunded_minor
            GROUP BY 1, 2
            ORDER BY 1, 2
        """,
        f,
        mapOf("tz" to zone.id),
    ) { rs, _ -> HeatCell(rs.getInt("weekday"), rs.getInt("hour"), rs.getLong("paid_visits")) }

    /** Q6: the currencies present under [f] (the caller leaves the currency clause out), alphabetical. */
    fun currencies(f: LineFilter): List<String> = ledger.query(
        """
            SELECT DISTINCT pl.currency
            ${PaymentLedgerSql.FROM_JOINS}
            ${f.whereSql}
            ORDER BY pl.currency
        """,
        f,
        emptyMap(),
    ) { rs, _ -> rs.getString("currency") }

    private fun channel(rs: ResultSet) = PaymentChannel.valueOf(rs.getString("channel"))
}
