package com.shifa.payments.infrastructure

/**
 * The only definition of a payment line (History, Insights, patient list, refunds all start with [LINES_CTE]).
 *
 * - `ONLINE`: a `payments` row of kind `CONSULTATION`.
 * - `LEDGER`: a `treatment_plan_payments` settlement row (`kind = 'APPOINTMENT_SETTLEMENT'`) that is not a copy of an
 *   online payment. Its clinic is its plan's clinic, whatever the plan's status.
 *
 * Status `HIDDEN` (open or abandoned checkouts) is never selected: [PaymentLedgerJdbc.LineFilter] always excludes it.
 * Every column is cast so both arms have one type and a filter reaches both tables.
 * ponytail: a CTE, not a view; promote it to a view only when plain SQL (support, admin panel) needs the same definition.
 */
object PaymentLedgerSql {
    // Closes that are ours, not a provider failure. Literals from PaymentService, AppointmentPaymentSettlement and V118.
    // ponytail: free text; a close_reason column on payments when a sixth reason appears.
    const val ABANDONED_REASONS =
        "'Superseded by a new checkout', 'Checkout expired', 'Cancelled by patient', " +
            "'Payment hold expired', 'duplicate checkout cleanup 2026-10'"

    /** The service shown on a line: the one chosen at the desk, else the appointment's snapshot. */
    const val SERVICE_TITLE = "COALESCE(pl.desk_service_title, a.service_title)"

    internal fun doctorName(d: String) = "NULLIF(TRIM(CONCAT($d.first_name, ' ', $d.last_name)), '')"

    /**
     * The display name of a user who recorded money: the staff name, else the doctor profile's name. The same order as
     * `ClinicActorNames.displayName`, so History, payment detail, refunds and Approvals show one name for one person.
     */
    fun userName(u: String, d: String): String =
        "COALESCE(NULLIF(TRIM(CONCAT($u.staff_first_name, ' ', $u.staff_last_name)), ''), ${doctorName(d)})"

    val LINES_CTE = """
        WITH payment_lines AS (
            SELECT 'ONLINE'::text                         AS source,
                   p.id::bigint                           AS source_id,
                   p.payment_number::bigint               AS payment_number,
                   'APP'::text                            AS channel,
                   p.gateway::text                        AS method_code,
                   p.amount_minor::bigint                 AS amount_minor,
                   COALESCE(r.refunded_minor, 0)::bigint  AS refunded_minor,
                   COALESCE(r.refund_count, 0)::bigint    AS refund_count,
                   p.currency::text                       AS currency,
                   COALESCE(p.paid_at, p.updated_at)::timestamptz AS occurred_at,
                   (CASE WHEN p.status = 'PAID' THEN COALESCE(p.paid_at, p.updated_at) END)::timestamptz AS paid_at,
                   p.clinic_id::bigint                    AS clinic_id,
                   p.appointment_id::bigint               AS appointment_id,
                   NULL::bigint                           AS confirmed_by_user_id,
                   NULL::text                             AS reference,
                   NULL::text                             AS note,
                   NULL::text                             AS desk_service_title,
                   FALSE                                  AS has_receipt,
                   (CASE
                        WHEN p.status = 'PAID' AND COALESCE(r.refunded_minor, 0) = 0 THEN 'PAID'
                        WHEN p.status = 'PAID' AND r.refunded_minor >= p.amount_minor THEN 'REFUNDED'
                        WHEN p.status = 'PAID' THEN 'PARTIALLY_REFUNDED'
                        WHEN p.status = 'FAILED' THEN 'FAILED'
                        WHEN p.status = 'CANCELLED' AND p.gateway = 'CLICK' AND p.failure_reason IS NOT NULL
                             AND p.failure_reason NOT IN ($ABANDONED_REASONS) THEN 'FAILED'
                        ELSE 'HIDDEN'
                    END)::text                            AS status
              FROM payments p
              LEFT JOIN (SELECT online_payment_id, SUM(amount_minor) AS refunded_minor, COUNT(*) AS refund_count
                           FROM payment_refunds
                          WHERE online_payment_id IS NOT NULL AND status = 'REFUNDED'
                          GROUP BY online_payment_id) r ON r.online_payment_id = p.id
             WHERE p.kind = 'CONSULTATION'
            UNION ALL
            SELECT 'LEDGER'::text, l.id::bigint, l.payment_number::bigint, 'CLINIC'::text, l.method::text,
                   l.amount_minor::bigint, COALESCE(r.refunded_minor, 0)::bigint, COALESCE(r.refund_count, 0)::bigint,
                   l.currency::text, l.recorded_at::timestamptz, l.recorded_at::timestamptz,
                   tp.clinic_id::bigint, l.linked_appointment_id::bigint, l.recorded_by_user_id::bigint,
                   l.reference::text, l.memo::text, l.service_title::text,
                   EXISTS (SELECT 1 FROM clinic_payment_receipts cr WHERE cr.payment_id = l.id),
                   (CASE WHEN COALESCE(r.refunded_minor, 0) = 0 THEN 'PAID'
                         WHEN r.refunded_minor >= l.amount_minor THEN 'REFUNDED'
                         ELSE 'PARTIALLY_REFUNDED' END)::text
              FROM treatment_plan_payments l
              JOIN treatment_plans tp ON tp.id = l.plan_id
              LEFT JOIN (SELECT ledger_payment_id, SUM(amount_minor) AS refunded_minor, COUNT(*) AS refund_count
                           FROM payment_refunds
                          WHERE ledger_payment_id IS NOT NULL AND status = 'REFUNDED'
                          GROUP BY ledger_payment_id) r ON r.ledger_payment_id = l.id
             WHERE l.kind = 'APPOINTMENT_SETTLEMENT'
               AND l.online_payment_id IS NULL
        )
    """.trimIndent()

    /** Standard joins. Every query uses exactly these aliases: pl, a, pp, d, c, cu, cd. */
    val FROM_JOINS = """
        FROM payment_lines pl
        LEFT JOIN appointments a       ON a.id = pl.appointment_id
        LEFT JOIN patient_profiles pp  ON pp.id = a.patient_id
        LEFT JOIN doctor_profiles d    ON d.id = a.doctor_id
        LEFT JOIN clinics c            ON c.id = pl.clinic_id
        LEFT JOIN users cu             ON cu.id = pl.confirmed_by_user_id
        LEFT JOIN doctor_profiles cd   ON cd.user_id = cu.id
    """.trimIndent()

    val LINE_COLUMNS = """
        pl.*, c.name AS clinic_name, c.time_zone AS clinic_time_zone,
        a.start_at AS appointment_start_at, $SERVICE_TITLE AS service_title,
        a.is_video_consultation AS is_video, a.refund_required AS refund_required,
        a.patient_id, pp.full_name AS patient_name, a.doctor_id, d.avatar_url AS doctor_avatar_path,
        ${doctorName("d")} AS doctor_name,
        ${userName("cu", "cd")} AS confirmed_by_name
    """.trimIndent()
}
