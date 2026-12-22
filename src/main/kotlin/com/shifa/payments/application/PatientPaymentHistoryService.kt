package com.shifa.payments.application

import com.shifa.clinics.application.AppointmentPaymentRules
import com.shifa.clinics.application.PaymentReceipts
import com.shifa.clinics.application.ReceiptInfo
import com.shifa.patients.application.CurrentPatientResolver
import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentLineSource
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.domain.PaymentRefundLine
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.LineOrder
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import com.shifa.shared.security.PatientPrincipal
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

/** `PAYMENTS` = lines with no refund, `REFUNDS` = lines with at least one. */
enum class PatientPaymentFilter(val refunded: Boolean?) { ALL(null), PAYMENTS(false), REFUNDS(true) }

data class PatientPaymentPage(val lines: List<PaymentLine>, val page: Int, val size: Int, val totalElements: Long)

data class PatientPaymentDetail(val line: PaymentLine, val refunds: List<PaymentRefundLine>, val receipt: ReceiptInfo?)

/**
 * The signed-in patient's payments (D19, finance BE-R6): lines of their own appointments only, decided here from the
 * resolved profile of a patient principal (any other principal is 403), never from an id in the request. Another
 * patient's payment is 404, exactly like a missing one. One snapshot per answer. Receipt bytes are opened by the controller, outside this transaction.
 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class PatientPaymentHistoryService(
    private val ledger: PaymentLedgerJdbc,
    private val currentPatient: CurrentPatientResolver,
    private val receipts: PaymentReceipts,
) {
    fun list(principal: Any?, filter: PatientPaymentFilter, page: Int, size: Int): PatientPaymentPage {
        val lines = patientLines(principal).refunded(filter.refunded)
        require(page >= 0) { "page must be 0 or more" }
        require(size in 1..MAX_PAGE_SIZE) { "size must be between 1 and $MAX_PAGE_SIZE" }
        val total = ledger.totals(lines).sumOf { it.paymentCount }
        return PatientPaymentPage(ledger.lines(lines, LineOrder.OCCURRED_AT, true, size, page.toLong() * size), page, size, total)
    }

    fun detail(principal: Any?, ref: String): PatientPaymentDetail {
        val line = find(principal, ref)
        return PatientPaymentDetail(
            line = line,
            refunds = ledger.refunds(line.source, line.sourceId).filter { it.status == REFUNDED },
            receipt = if (line.source == PaymentLineSource.LEDGER) receipts.latestFor(line.sourceId) else null,
        )
    }

    /** Proves the payment is the patient's and returns the ledger payment id whose receipt the caller opens. */
    fun receiptPaymentId(principal: Any?, ref: String): Long {
        val line = find(principal, ref)
        if (line.source != PaymentLineSource.LEDGER) receiptNotFound()
        return line.sourceId
    }

    private fun find(principal: Any?, ref: String): PaymentLine {
        val lines = patientLines(principal)
        val number = AppointmentPaymentRules.parsePaymentRef(ref) ?: paymentNotFound()
        return ledger.lines(lines.number(number), LineOrder.OCCURRED_AT, true, 1, 0).firstOrNull()
            ?: paymentNotFound()
    }

    // ponytail: `a.patient_id` is filtered after the union, so one patient's list scans every consultation payment;
    // select the patient inside each arm of LINES_CTE when that read gets slow.
    private fun patientLines(principal: Any?): LineFilter {
        // A doctor token of an account that is also a patient passes the route rule with a doctor principal.
        val patient = principal as? PatientPrincipal ?: throw ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied")
        val patientId = currentPatient.resolve(patient).id ?: paymentNotFound()
        return LineFilter().patient(patientId).statuses(PATIENT_STATUSES)
    }

    private fun paymentNotFound(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND, "Payment not found")

    companion object {
        private const val MAX_PAGE_SIZE = 50
        private const val REFUNDED = "REFUNDED"
        private val PATIENT_STATUSES = listOf(
            PaymentLineStatus.PAID, PaymentLineStatus.PARTIALLY_REFUNDED, PaymentLineStatus.REFUNDED, PaymentLineStatus.FAILED,
        )

        fun receiptNotFound(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND, "Receipt not found")
    }
}
