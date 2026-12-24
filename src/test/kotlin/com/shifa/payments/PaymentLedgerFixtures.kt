package com.shifa.payments

import com.shifa.payments.domain.PaymentLineSource
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Rows of the payment read model, inserted by SQL for the read-side tests (BE-R2 to BE-INT). Only this class knows the
 * write path's column names. No insert sets `payment_number`: the column default (online) and the V139 trigger (desk)
 * number the rows. After a JPA write and before these inserts or a JDBC read, the caller flushes.
 */
class PaymentLedgerFixtures(private val jdbc: JdbcTemplate) {

    /**
     * One `payments` row. [paidAt] is `paid_at` (and `updated_at`) of a `PAID` row; for any other status `paid_at`
     * stays NULL and [paidAt] becomes `updated_at`, the time the attempt closed.
     */
    fun onlinePayment(
        clinicId: Long?,
        appointmentId: Long?,
        amountMinor: Long,
        currency: String = "UZS",
        status: String = "PAID",
        gateway: String = "CLICK",
        paidAt: Instant = Instant.now(),
        failureReason: String? = null,
        kind: String = "CONSULTATION",
    ): Long = jdbc.queryForObject(
        """INSERT INTO payments (external_ref, gateway, kind, status, amount_minor, currency, appointment_id, clinic_id,
               paid_at, failure_reason, created_at, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
        Long::class.java,
        "fx-" + UUID.randomUUID(), gateway, kind, status, amountMinor, currency, appointmentId, clinicId,
        Timestamp.from(paidAt).takeIf { status == "PAID" }, failureReason, Timestamp.from(paidAt), Timestamp.from(paidAt),
    )!!

    fun numberOf(source: PaymentLineSource, id: Long): Long = jdbc.queryForObject(
        "SELECT payment_number FROM ${table(source)} WHERE id = ?", Long::class.java, id,
    )!!

    /**
     * One clinic settlement of [appointmentId]: a new VISIT plan of [clinicId] for the appointment's patient, then one
     * ledger row with the settlement kind. No plan line and no financial record (the read model reads neither).
     */
    fun settlement(
        clinicId: Long,
        appointmentId: Long,
        amountMinor: Long,
        currency: String = "UZS",
        method: String = "CASH",
        recordedAt: Instant = Instant.now(),
        byUserId: Long? = null,
        serviceTitle: String? = null,
        reference: String? = null,
        memo: String? = null,
    ): Long {
        val planId = jdbc.queryForObject(
            """INSERT INTO treatment_plans (clinic_id, patient_id, status, title, plan_kind)
               SELECT ?, patient_id, 'ACTIVE', 'Visit charges', 'VISIT' FROM appointments WHERE id = ? RETURNING id""",
            Long::class.java, clinicId, appointmentId,
        )!!
        return jdbc.queryForObject(
            """INSERT INTO treatment_plan_payments (plan_id, amount_minor, currency, method, memo, recorded_by_user_id,
                   linked_appointment_id, recorded_at, kind, reference, service_title)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'APPOINTMENT_SETTLEMENT', ?, ?) RETURNING id""",
            Long::class.java,
            planId, amountMinor, currency, method, memo, byUserId, appointmentId, Timestamp.from(recordedAt), reference, serviceTitle,
        )!!
    }

    /** An ordinary desk payment of a new plan (numbered, no settlement kind): never a payment line, never refundable. */
    fun deskPlanPayment(
        clinicId: Long,
        patientId: Long,
        amountMinor: Long,
        method: String = "CASH",
        linkedAppointmentId: Long? = null,
    ): Long = jdbc.queryForObject(
        """INSERT INTO treatment_plan_payments (plan_id, amount_minor, currency, method, linked_appointment_id)
           VALUES (?, ?, 'UZS', ?, ?) RETURNING id""",
        Long::class.java, plan(clinicId, patientId), amountMinor, method, linkedAppointmentId,
    )!!

    /** An online treatment-plan payment and its ledger mirror (`online_payment_id` set, method CLICK): neither is a line. */
    fun mirrorPair(clinicId: Long, patientId: Long, amountMinor: Long): Pair<Long, Long> {
        val online = onlinePayment(clinicId, null, amountMinor, kind = "TREATMENT_PLAN")
        val mirror = jdbc.queryForObject(
            """INSERT INTO treatment_plan_payments (plan_id, amount_minor, currency, method, online_payment_id)
               VALUES (?, ?, 'UZS', 'CLICK', ?) RETURNING id""",
            Long::class.java, plan(clinicId, patientId), amountMinor, online,
        )!!
        return online to mirror
    }

    /** One receipt row; no file is written (enough for `has_receipt` and `PaymentReceipts.latestFor`). */
    fun receipt(
        ledgerPaymentId: Long,
        storageKey: String = "clinic-receipts/0/receipt-test.pdf",
        contentType: String = "application/pdf",
        sizeBytes: Long = 3,
    ): Long = jdbc.queryForObject(
        "INSERT INTO clinic_payment_receipts (payment_id, file_path, content_type, size_bytes) VALUES (?, ?, ?, ?) RETURNING id",
        Long::class.java, ledgerPaymentId, storageKey, contentType, sizeBytes,
    )!!

    /** One `payment_refunds` row with a fresh key. The cap trigger runs as for any insert. */
    fun refund(
        source: PaymentLineSource,
        sourceId: Long,
        amountMinor: Long,
        byUserId: Long,
        status: String = "REFUNDED",
        currency: String = "UZS",
        reasonCode: String? = null,
        note: String? = null,
        createdAt: Instant = Instant.now(),
    ): Long = jdbc.queryForObject(
        """INSERT INTO payment_refunds (${parentColumn(source)}, amount_minor, currency, status, reason_code, note,
               refunded_by_user_id, idempotency_key, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
        Long::class.java,
        sourceId, amountMinor, currency, status, reasonCode, note, byUserId, "fx-" + UUID.randomUUID(), Timestamp.from(createdAt),
    )!!

    /**
     * A copy of [seedAppointmentId] (every column, so no NOT NULL column is missed) at [startAt], keeping the seed
     * visit's length, with [serviceTitle] and optionally another doctor. `created_at` is now.
     */
    fun cloneAppointment(seedAppointmentId: Long, startAt: Instant, serviceTitle: String?, doctorId: Long? = null): Long {
        val changed = setOf("id", "start_at", "end_at", "service_title", "doctor_id", "created_at", "updated_at")
        val copied = jdbc.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = 'appointments'",
            String::class.java,
        ).filterNot { it in changed }.joinToString(", ")
        return jdbc.queryForObject(
            """INSERT INTO appointments (start_at, end_at, service_title, doctor_id, created_at, updated_at, $copied)
               SELECT CAST(? AS timestamptz), CAST(? AS timestamptz) + (end_at - start_at), ?, COALESCE(CAST(? AS bigint), doctor_id), now(), now(), $copied
                 FROM appointments WHERE id = ? RETURNING id""",
            Long::class.java, Timestamp.from(startAt), Timestamp.from(startAt), serviceTitle, doctorId, seedAppointmentId,
        )!!
    }

    /** The dev seed's clinic ("Shifa Dev Clinic"). */
    fun seedClinicId(): Long =
        jdbc.queryForObject("SELECT id FROM clinics WHERE name = 'Shifa Dev Clinic' ORDER BY id LIMIT 1", Long::class.java)!!

    fun userId(email: String): Long = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long::class.java, email)!!

    /** A new visit: a copy of the first seed visit of `seed.doctor1` (the seed clinic's owner), see [cloneAppointment]. */
    fun visit(serviceTitle: String? = "Consultation", startAt: Instant = Instant.now().minusSeconds(7200)): Long {
        val seed = jdbc.queryForObject(
            """SELECT a.id FROM appointments a JOIN doctor_profiles d ON d.id = a.doctor_id JOIN users u ON u.id = d.user_id
               WHERE u.email = 'seed.doctor1@shifa.dev' ORDER BY a.id LIMIT 1""",
            Long::class.java,
        )!!
        return cloneAppointment(seed, startAt, serviceTitle)
    }

    fun patientOf(appointmentId: Long): Long =
        jdbc.queryForObject("SELECT patient_id FROM appointments WHERE id = ?", Long::class.java, appointmentId)!!

    private fun plan(clinicId: Long, patientId: Long): Long = jdbc.queryForObject(
        "INSERT INTO treatment_plans (clinic_id, patient_id, status, title) VALUES (?, ?, 'ACTIVE', 'Plan') RETURNING id",
        Long::class.java, clinicId, patientId,
    )!!

    private fun table(source: PaymentLineSource) = if (source == PaymentLineSource.ONLINE) "payments" else "treatment_plan_payments"
    private fun parentColumn(source: PaymentLineSource) = if (source == PaymentLineSource.ONLINE) "online_payment_id" else "ledger_payment_id"
}
