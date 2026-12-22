package com.shifa.payments.infrastructure

import com.shifa.payments.domain.PaymentChannel
import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentLineSource
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.domain.PaymentRefundLine
import com.shifa.payments.domain.PaymentTotals
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant

/**
 * A `WHERE` clause over [PaymentLedgerSql.FROM_JOINS], built with bound values only. Nothing from a request is ever
 * concatenated into SQL. `HIDDEN` lines are always excluded. A null argument adds no clause.
 */
class LineFilter {
    private val clauses = mutableListOf("pl.status <> 'HIDDEN'")
    val params = MapSqlParameterSource()

    val whereSql: String get() = "WHERE " + clauses.joinToString(" AND ")

    /** Adds one clause; [clause] gets a fresh parameter name, so a filter may hold the same kind of clause twice. */
    private fun add(value: Any, clause: (param: String) -> String): LineFilter {
        val name = "lf${params.parameterNames.size}"
        params.addValue(name, value)
        clauses += clause(":$name")
        return this
    }

    fun clinic(id: Long) = add(id) { "pl.clinic_id = $it" }
    fun patient(id: Long) = add(id) { "a.patient_id = $it" }
    fun statuses(s: Collection<PaymentLineStatus>): LineFilter {
        require(s.isNotEmpty()) { "statuses must not be empty" }
        return add(s.map { it.name }) { "pl.status IN ($it)" }
    }
    fun channel(c: PaymentChannel?) = c?.let { add(it.name) { p -> "pl.channel = $p" } } ?: this
    fun doctor(id: Long?) = id?.let { add(it) { p -> "a.doctor_id = $p" } } ?: this
    fun currency(code: String?) = code?.let { add(it) { p -> "pl.currency = $p" } } ?: this
    fun paidFrom(i: Instant?) = i?.let { add(Timestamp.from(it)) { p -> "pl.paid_at >= $p" } } ?: this
    fun paidBefore(i: Instant?) = i?.let { add(Timestamp.from(it)) { p -> "pl.paid_at < $p" } } ?: this
    fun number(n: Long) = add(n) { "pl.payment_number = $it" }
    fun appointment(id: Long) = add(id) { "pl.appointment_id = $it" }
    fun refunded(yes: Boolean?) = when (yes) {
        null -> this
        true -> also { clauses += "pl.refunded_minor > 0" }
        false -> also { clauses += "pl.refunded_minor = 0" }
    }

    /**
     * Patient name, service or `PAY-n` contains the text. Trimmed, one leading `#` dropped, cut to 100 characters;
     * `%`, `_` and `\` are matched as text. Blank adds no clause.
     * ponytail: a sequential scan inside one clinic; a trigram index when a clinic passes about 100 000 payments.
     */
    fun search(q: String?): LineFilter {
        val text = q?.trim()?.removePrefix("#")?.take(MAX_SEARCH)?.takeIf { it.isNotBlank() } ?: return this
        val like = "%" + text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        return add(like) {
            "(pp.full_name ILIKE $it ESCAPE '\\' OR ${PaymentLedgerSql.SERVICE_TITLE} ILIKE $it ESCAPE '\\' " +
                "OR ('PAY-' || pl.payment_number) ILIKE $it ESCAPE '\\')"
        }
    }

    private companion object {
        const val MAX_SEARCH = 100
    }
}

/** Sort keys with their fixed SQL. The tie-break `pl.source, pl.source_id DESC` is always appended. */
enum class LineOrder(val sql: String) {
    PAID_AT("pl.paid_at"),
    OCCURRED_AT("pl.occurred_at"),
    REF("pl.payment_number"),
    PATIENT("pp.full_name"),
    APPOINTMENT("a.start_at"),
    SERVICE(PaymentLedgerSql.SERVICE_TITLE),
    AMOUNT("pl.amount_minor"),
    CHANNEL("pl.channel"),
    STATUS("pl.status"),
}

/** Reads the payment read model. Used only by services in `payments.application`. */
@Repository
class PaymentLedgerJdbc(private val jdbc: NamedParameterJdbcTemplate) {

    fun lines(filter: LineFilter, order: LineOrder, descending: Boolean, limit: Int, offset: Long): List<PaymentLine> {
        val dir = if (descending) "DESC" else "ASC"
        val sql = """
            SELECT ${PaymentLedgerSql.LINE_COLUMNS}
            ${PaymentLedgerSql.FROM_JOINS}
            ${filter.whereSql}
            ORDER BY ${order.sql} $dir NULLS LAST, pl.source, pl.source_id DESC
            LIMIT :pageLimit OFFSET :pageOffset
        """
        return query(sql, filter, mapOf("pageLimit" to limit, "pageOffset" to offset)) { rs, _ -> line(rs) }
    }

    /** One entry per currency, ordered by currency. */
    fun totals(filter: LineFilter): List<PaymentTotals> = query(
        """
            SELECT pl.currency, COUNT(*) AS payment_count,
                   COALESCE(SUM(pl.amount_minor), 0) AS gross_minor, COALESCE(SUM(pl.refunded_minor), 0) AS refunded_minor
            ${PaymentLedgerSql.FROM_JOINS}
            ${filter.whereSql}
            GROUP BY pl.currency ORDER BY pl.currency
        """,
        filter,
        emptyMap(),
    ) { rs, _ -> PaymentTotals(rs.getString("currency"), rs.getLong("payment_count"), rs.getLong("gross_minor"), rs.getLong("refunded_minor")) }

    /** Every refund row of one payment line, oldest first. */
    fun refunds(source: PaymentLineSource, sourceId: Long): List<PaymentRefundLine> {
        val parent = when (source) {
            PaymentLineSource.ONLINE -> "online_payment_id"
            PaymentLineSource.LEDGER -> "ledger_payment_id"
        }
        val sql = """
            SELECT r.id, r.amount_minor, r.currency, r.route, r.status, r.reason_code, r.note, r.created_at,
                   r.refunded_by_user_id, ${PaymentLedgerSql.userName("u", "dp")} AS by_name
              FROM payment_refunds r
              LEFT JOIN users u ON u.id = r.refunded_by_user_id
              LEFT JOIN doctor_profiles dp ON dp.user_id = u.id
             WHERE r.$parent = :id
             ORDER BY r.created_at, r.id
        """
        return jdbc.query(sql, MapSqlParameterSource("id", sourceId)) { rs, _ ->
            PaymentRefundLine(
                id = rs.getLong("id"),
                amountMinor = rs.getLong("amount_minor"),
                currency = rs.getString("currency"),
                route = rs.getString("route"),
                status = rs.getString("status"),
                reasonCode = rs.getString("reason_code"),
                note = rs.getString("note"),
                createdAt = rs.getTimestamp("created_at").toInstant(),
                byUserId = rs.getLong("refunded_by_user_id"),
                byName = rs.getString("by_name"),
            )
        }
    }

    /**
     * Takes the row lock of a payment line's own row (inside the caller's transaction) and reads nothing else.
     * False when the row is gone. The table is one of two fixed names, never text from a request.
     */
    fun lockLine(source: PaymentLineSource, sourceId: Long): Boolean {
        val table = when (source) {
            PaymentLineSource.ONLINE -> "payments"
            PaymentLineSource.LEDGER -> "treatment_plan_payments"
        }
        return jdbc.query("SELECT id FROM $table WHERE id = :id FOR UPDATE", MapSqlParameterSource("id", sourceId)) { rs, _ -> rs.getLong(1) }
            .isNotEmpty()
    }

    /** Runs `LINES_CTE` + [sqlAfterCte] with the filter's values and [extra] bound (Insights' aggregates). */
    fun <T : Any> query(sqlAfterCte: String, filter: LineFilter, extra: Map<String, Any?>, mapper: RowMapper<T>): List<T> {
        val params = MapSqlParameterSource().addValues(filter.params.values).addValues(extra)
        return jdbc.query(PaymentLedgerSql.LINES_CTE + "\n" + sqlAfterCte, params, mapper)
    }

    private fun line(rs: ResultSet): PaymentLine {
        val source = PaymentLineSource.valueOf(rs.getString("source"))
        val sourceId = rs.getLong("source_id")
        return PaymentLine(
            source = source,
            sourceId = sourceId,
            // Every line has a number (V139). A NULL means the write path broke its rule: fail loudly.
            number = rs.longOrNull("payment_number") ?: error("payment line without a number: $source $sourceId"),
            channel = PaymentChannel.valueOf(rs.getString("channel")),
            methodCode = rs.getString("method_code"),
            status = PaymentLineStatus.valueOf(rs.getString("status")),
            amountMinor = rs.getLong("amount_minor"),
            refundedMinor = rs.getLong("refunded_minor"),
            refundCount = rs.getLong("refund_count"),
            currency = rs.getString("currency"),
            occurredAt = rs.getTimestamp("occurred_at").toInstant(),
            paidAt = rs.getTimestamp("paid_at")?.toInstant(),
            clinicId = rs.longOrNull("clinic_id"),
            clinicName = rs.getString("clinic_name"),
            clinicTimeZone = rs.getString("clinic_time_zone"),
            appointmentId = rs.longOrNull("appointment_id"),
            appointmentStartAt = rs.getTimestamp("appointment_start_at")?.toInstant(),
            serviceTitle = rs.getString("service_title"),
            isVideo = rs.getObject("is_video", Boolean::class.javaObjectType),
            refundRequired = rs.getObject("refund_required", Boolean::class.javaObjectType),
            patientId = rs.longOrNull("patient_id"),
            patientName = rs.getString("patient_name"),
            doctorId = rs.longOrNull("doctor_id"),
            doctorName = rs.getString("doctor_name"),
            doctorAvatarPath = rs.getString("doctor_avatar_path"),
            confirmedByUserId = rs.longOrNull("confirmed_by_user_id"),
            confirmedByName = rs.getString("confirmed_by_name"),
            reference = rs.getString("reference"),
            note = rs.getString("note"),
            hasReceipt = rs.getBoolean("has_receipt"),
        )
    }

    private fun ResultSet.longOrNull(column: String): Long? = getObject(column, Long::class.javaObjectType)
}
