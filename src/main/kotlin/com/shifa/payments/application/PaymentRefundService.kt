package com.shifa.payments.application

import com.shifa.appointments.application.Appointments
import com.shifa.appointments.domain.Appointment
import com.shifa.clinics.application.AppointmentPaymentRules
import com.shifa.clinics.application.ClinicAccessService
import com.shifa.clinics.application.ClinicFinanceAccessService
import com.shifa.clinics.application.ClinicFinanceAuditService
import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentLineSource
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.domain.PaymentRefund
import com.shifa.payments.domain.RefundReason
import com.shifa.payments.domain.RefundRoute
import com.shifa.payments.domain.RefundStatus
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.LineOrder
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import com.shifa.payments.infrastructure.PaymentRefundRepository
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

data class RecordRefundCommand(
    val amountMinor: Long,
    val reasonCode: RefundReason?,
    val note: String?,
    val route: RefundRoute,
    val idempotencyKey: String,
)

data class RefundRecorded(val refundId: Long, val paymentRef: String, val refundableMinor: Long)

/**
 * Records money the clinic handed back (BE-R5, route `CLINIC`). No provider is called. One transaction: the refund
 * row, the visit's payment status, the audit row and the patient's inbox item commit together or not at all.
 *
 * Lock order (the same as every money write): the visit row, then the payment row. No plan lock: a refund changes no
 * plan, ledger row or plan total. The cap trigger on `payment_refunds` is the last guard. No isolation level is set:
 * the cap and the re-read under the locks need READ COMMITTED.
 */
@Service
@Transactional
class PaymentRefundService(
    private val ledger: PaymentLedgerJdbc,
    private val refunds: PaymentRefundRepository,
    private val financeAccess: ClinicFinanceAccessService,
    private val clinicAccess: ClinicAccessService,
    private val appointments: Appointments,
    private val financeAudit: ClinicFinanceAuditService,
    private val notifier: PaymentRefundNotifier,
) {
    fun record(principal: Any, clinicId: Long, ref: String, command: RecordRefundCommand): RefundRecorded {
        financeAccess.assertFinanceAdmin(principal, clinicId)
        // Another clinic's payment, a failed attempt and an unknown reference all answer "not found".
        val number = AppointmentPaymentRules.parsePaymentRef(ref) ?: notFound()
        val found = clinicLine(clinicId, number) ?: notFound()
        // Before the replay lookup, so a repeat with another route never gets an old answer.
        if (command.route != RefundRoute.CLINIC) {
            conflict("Only a refund returned by the clinic can be recorded", "REFUND_ROUTE_NOT_AVAILABLE")
        }
        val actorId = clinicAccess.resolveBookingActorUserId(principal)
        refunds.findByRefundedByUserIdAndIdempotencyKey(actorId, command.idempotencyKey)?.let { return replay(it, found, command) }

        val visit = found.appointmentId?.let { appointments.findByIdForUpdate(it).orElse(null) }
        if (!ledger.lockLine(found.source, found.sourceId)) notFound()
        // Read again under the locks: a second refund of this payment waits above and sees the first one here.
        val visitLines = if (visit != null) {
            ledger.lines(LineFilter().appointment(visit.id).statuses(PAID_STATUSES), LineOrder.PAID_AT, false, Int.MAX_VALUE, 0)
        } else {
            listOfNotNull(clinicLine(clinicId, number))
        }
        val line = visitLines.firstOrNull { it.isSameAs(found) } ?: notFound()
        val refundable = line.collectedMinor
        if (command.amountMinor > refundable) exceedsRemaining(refundable)

        val refund = refunds.saveAndFlush(
            PaymentRefund(
                onlinePaymentId = line.sourceId.takeIf { line.source == PaymentLineSource.ONLINE },
                ledgerPaymentId = line.sourceId.takeIf { line.source == PaymentLineSource.LEDGER },
                clinicId = clinicId,
                amountMinor = command.amountMinor,
                currency = line.currency,
                route = RefundRoute.CLINIC,
                status = RefundStatus.REFUNDED,
                reasonCode = command.reasonCode,
                note = command.note?.trim()?.takeIf { it.isNotEmpty() },
                refundedByUserId = actorId,
                idempotencyKey = command.idempotencyKey,
            ),
        )
        val visitRefunded = visit?.let { applyToVisit(it, line, visitLines, command.amountMinor) } ?: false
        financeAudit.record(
            clinicId, actorId, "REFUND_PAYMENT", "PAYMENT_REFUND", refund.id,
            mapOf(
                "paymentRef" to line.ref,
                "source" to line.source.name,
                "sourceId" to line.sourceId,
                "amountMinor" to command.amountMinor,
                "currency" to line.currency,
                "route" to RefundRoute.CLINIC.name,
                "reasonCode" to command.reasonCode?.name,
                "refundedBeforeMinor" to line.refundedMinor,
                "refundedAfterMinor" to line.refundedMinor + command.amountMinor,
                "appointmentId" to visit?.id,
                "visitRefunded" to visitRefunded,
            ),
        )
        // BE-R7: only a new refund row reaches this line (a replay returned above); the push leaves after the commit.
        notifier.refundIssued(refund, line, visit)
        return RefundRecorded(refund.id, line.ref, refundable - command.amountMinor)
    }

    private fun clinicLine(clinicId: Long, number: Long): PaymentLine? =
        ledger.lines(LineFilter().clinic(clinicId).statuses(PAID_STATUSES).number(number), LineOrder.PAID_AT, true, 1, 0).firstOrNull()

    /** Same actor and key: the stored refund when parent, amount and route match; nothing is written. */
    private fun replay(existing: PaymentRefund, line: PaymentLine, command: RecordRefundCommand): RefundRecorded {
        val parent = if (line.source == PaymentLineSource.ONLINE) existing.onlinePaymentId else existing.ledgerPaymentId
        if (parent != line.sourceId || existing.amountMinor != command.amountMinor || existing.route != command.route) {
            throw CodedStatusException(HttpStatus.CONFLICT, "This Idempotency-Key was used for another request", ErrorCode.IDEMPOTENCY_KEY_REUSED)
        }
        return RefundRecorded(existing.id, line.ref, line.collectedMinor)
    }

    /**
     * The visit becomes REFUNDED only when no payment line of it holds money any more (one visit can hold two paid
     * payments). `refundRequired` is cleared when the refunded payment was the only one holding money, or when none
     * holds money now. REFUNDED is final; the visit's own `status` is never touched. True when the visit is REFUNDED.
     */
    private fun applyToVisit(visit: Appointment, line: PaymentLine, visitLines: List<PaymentLine>, amountMinor: Long): Boolean {
        val moneyLeft = visitLines.any { (if (it.isSameAs(line)) it.collectedMinor - amountMinor else it.collectedMinor) > 0 }
        val otherHolds = visitLines.any { !it.isSameAs(line) && it.collectedMinor > 0 }
        val status = visit.paymentStatus
        val refundRequired = visit.refundRequired
        when {
            !moneyLeft && status == Appointment.PaymentStatus.PAID -> {
                visit.paymentStatus = Appointment.PaymentStatus.REFUNDED
                visit.refundRequired = false
            }
            !moneyLeft && status == Appointment.PaymentStatus.REFUNDED -> visit.refundRequired = false
            !otherHolds && status == Appointment.PaymentStatus.PAID -> visit.refundRequired = false
            else -> Unit
        }
        if (visit.paymentStatus != status || visit.refundRequired != refundRequired) appointments.save(visit)
        return visit.paymentStatus == Appointment.PaymentStatus.REFUNDED
    }

    private fun PaymentLine.isSameAs(other: PaymentLine) = source == other.source && sourceId == other.sourceId

    private fun notFound(): Nothing = throw CodedStatusException(HttpStatus.NOT_FOUND, "Payment not found", ErrorCode.NOT_FOUND)

    private fun exceedsRemaining(refundableMinor: Long): Nothing =
        conflict("The refund is more than is left to refund", "REFUND_EXCEEDS_REMAINING", mapOf("refundableMinor" to refundableMinor))

    private fun conflict(message: String, reason: String, extra: Map<String, Any> = emptyMap()): Nothing =
        throw CodedStatusException(HttpStatus.CONFLICT, message, ErrorCode.CONFLICT, extra = mapOf("reason" to reason) + extra)

    private companion object {
        /** The lines that hold (or held) money; failed attempts are never refundable. */
        val PAID_STATUSES = listOf(PaymentLineStatus.PAID, PaymentLineStatus.PARTIALLY_REFUNDED, PaymentLineStatus.REFUNDED)
    }
}
