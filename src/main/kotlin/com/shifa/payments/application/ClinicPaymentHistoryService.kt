package com.shifa.payments.application

import com.shifa.clinics.application.AppointmentPaymentRules
import com.shifa.clinics.application.ClinicFinanceAccessService
import com.shifa.clinics.application.Clinics
import com.shifa.clinics.application.PaymentReceipts
import com.shifa.clinics.application.ReceiptInfo
import com.shifa.payments.domain.FinancePeriod
import com.shifa.payments.domain.PaymentChannel
import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentLineSource
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.domain.PaymentRefundLine
import com.shifa.payments.domain.PaymentTotals
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.LineOrder
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.Clock

/** The History list's request, as the route received it; the service validates every value. */
data class ClinicPaymentHistoryQuery(
    val page: Int,
    val size: Int,
    val q: String?,
    val channel: String?,
    val status: String?,
    val doctorId: Long?,
    val period: String,
    val sort: String,
    val dir: String,
)

data class ClinicPaymentHistoryPage(
    val lines: List<PaymentLine>,
    val page: Int,
    val size: Int,
    val totals: List<PaymentTotals>,
    val timeZone: String,
    val period: FinancePeriod,
) {
    val totalElements: Long get() = totals.sumOf { it.paymentCount }
}

data class ClinicPaymentDetail(val line: PaymentLine, val refunds: List<PaymentRefundLine>, val receipt: ReceiptInfo?)

/**
 * Finances › History (BE-R3): the clinic's payment lines, paged and totalled by the database, and one line's detail.
 * OWNER and CLINIC_ADMIN only, checked here. One snapshot per answer, so a page and its totals always agree.
 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class ClinicPaymentHistoryService(
    private val ledger: PaymentLedgerJdbc,
    private val financeAccess: ClinicFinanceAccessService,
    private val clinics: Clinics,
    private val receipts: PaymentReceipts,
    private val clock: Clock,
) {
    fun history(principal: Any, clinicId: Long, query: ClinicPaymentHistoryQuery): ClinicPaymentHistoryPage {
        financeAccess.assertFinanceAdmin(principal, clinicId)
        if (query.page < 0) invalid("page")
        if (query.size !in 1..MAX_PAGE_SIZE) invalid("size")
        val order = SORT_KEYS[query.sort] ?: invalid("sort")
        val descending = when (query.dir) {
            "desc" -> true
            "asc" -> false
            else -> invalid("dir")
        }
        val channel = query.channel?.let { c -> PaymentChannel.entries.firstOrNull { it.name == c } ?: invalid("channel") }
        val statuses = query.status?.let { s -> listOf(CLINIC_STATUSES.firstOrNull { it.name == s } ?: invalid("status")) } ?: CLINIC_STATUSES
        val zone = AppointmentPaymentRules.zoneOf(
            clinics.findById(clinicId).orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Clinic not found") },
        )
        val period = FinancePeriod.resolve(query.period, zone, clock) ?: invalid("period")

        val filter = LineFilter().clinic(clinicId).statuses(statuses).channel(channel).doctor(query.doctorId)
            .paidFrom(period.from).paidBefore(period.to).search(query.q)
        val lines = ledger.lines(filter, order, descending, query.size, query.page.toLong() * query.size)
        return ClinicPaymentHistoryPage(lines, query.page, query.size, ledger.totals(filter), zone.id, period)
    }

    /** A payment of another clinic, a failed attempt and an unknown reference are all "not found", never "forbidden". */
    fun detail(principal: Any, clinicId: Long, ref: String): ClinicPaymentDetail {
        financeAccess.assertFinanceAdmin(principal, clinicId)
        val number = AppointmentPaymentRules.parsePaymentRef(ref) ?: notFound()
        val filter = LineFilter().clinic(clinicId).statuses(CLINIC_STATUSES).number(number)
        val line = ledger.lines(filter, LineOrder.PAID_AT, true, 1, 0).firstOrNull() ?: notFound()
        // latestFor only reads a row; the receipt bytes are BE-W8's route. An app payment has no receipt (C7).
        val receipt = if (line.source == PaymentLineSource.LEDGER) receipts.latestFor(line.sourceId) else null
        return ClinicPaymentDetail(line, ledger.refunds(line.source, line.sourceId), receipt)
    }

    private fun invalid(parameter: String): Nothing =
        throw CodedStatusException(HttpStatus.BAD_REQUEST, "Invalid value for parameter '$parameter'", ErrorCode.VALIDATION)

    private fun notFound(): Nothing = throw CodedStatusException(HttpStatus.NOT_FOUND, "Payment not found", ErrorCode.NOT_FOUND)

    companion object {
        const val MAX_PAGE_SIZE = 100
        val CLINIC_STATUSES = listOf(PaymentLineStatus.PAID, PaymentLineStatus.PARTIALLY_REFUNDED, PaymentLineStatus.REFUNDED)
        private val SORT_KEYS = mapOf(
            "paidAt" to LineOrder.PAID_AT,
            "ref" to LineOrder.REF,
            "patient" to LineOrder.PATIENT,
            "appointment" to LineOrder.APPOINTMENT,
            "service" to LineOrder.SERVICE,
            "amount" to LineOrder.AMOUNT,
            "channel" to LineOrder.CHANNEL,
            "status" to LineOrder.STATUS,
        )
    }
}
