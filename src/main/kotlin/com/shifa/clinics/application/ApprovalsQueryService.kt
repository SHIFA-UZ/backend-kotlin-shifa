package com.shifa.clinics.application

import com.shifa.appointments.application.Appointments
import com.shifa.appointments.domain.Appointment
import com.shifa.clinics.domain.Clinic
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime

/** One sum per currency; nothing is ever added across currencies. */
data class CurrencyTotal(val currency: String, val count: Long, val amountMinor: Long)

data class ToApproveSummary(val count: Long, val totals: List<CurrencyTotal>)

enum class ApprovalFilter { ALL, TODAY, UPCOMING, OVERDUE }

data class ApprovalsQuery(
    val filter: ApprovalFilter = ApprovalFilter.ALL,
    val q: String? = null,
    val doctorId: Long? = null,
    val service: String? = null,
    val page: Int = 0,
    val size: Int = 50,
)

/** A visit awaiting approval with what the clinic's day makes of it. */
data class ApprovalItem(
    val appointment: Appointment,
    val clinicDay: LocalDate,
    val bucket: String,
    val canConfirm: Boolean,
    val hint: String?,
) {
    val patientName: String? get() = appointment.patient.fullName.trim().takeIf { it.isNotEmpty() }
    val doctorName: String? get() = doctorNameOf(appointment)
    val priceMinor: Long get() = appointment.paymentAmountMinor ?: 0
    val currency: String get() = appointment.paymentCurrency.orEmpty()
}

data class ApprovalGroup(val bucket: String, val clinicDay: LocalDate?, val count: Long, val totals: List<CurrencyTotal>)

data class ApprovalCounts(val all: Long, val today: Long, val upcoming: Long, val overdue: Long)

data class ApprovalDoctor(val id: Long, val name: String, val count: Long)

data class ConfirmedRow(
    val paymentNumber: Long,
    val appointmentId: Long,
    val patientId: Long,
    val patientName: String?,
    val doctorName: String?,
    val serviceTitle: String?,
    val amountMinor: Long,
    val currency: String,
    val method: String,
    val paidAt: OffsetDateTime,
    val confirmedByName: String?,
    val hasReceipt: Boolean,
)

data class Approvals(
    val content: List<ApprovalItem>,
    val totalElements: Long,
    val last: Boolean,
    val page: Int,
    val size: Int,
    val counts: ApprovalCounts,
    val totals: List<CurrencyTotal>,
    val groups: List<ApprovalGroup>,
    val doctors: List<ApprovalDoctor>,
    val services: List<String>,
    val confirmedToday: List<ConfirmedRow>,
    val confirmedTodayTotals: List<CurrencyTotal>,
    val today: LocalDate,
    val timeZone: String,
    val truncated: Boolean,
)

data class ApprovalsCount(val count: Long, val totals: List<CurrencyTotal>, val truncated: Boolean)

internal fun doctorNameOf(appointment: Appointment): String? =
    "${appointment.doctor.firstName} ${appointment.doctor.lastName}".trim().takeIf { it.isNotEmpty() }

/**
 * The approvals queue (finance BE-W9): which pay-in-clinic visits wait for the desk, with counts, groups and per-currency
 * sums. The set itself is [Appointments.findAwaitingClinicPayment] (shared clinic rule, price, no "not collected" mark).
 * The two routes check clinic access and the finance-admin role here; [toApproveSummary] checks none (its caller does).
 */
@Service
class ApprovalsQueryService(
    private val appointments: Appointments,
    private val clinics: Clinics,
    private val payments: TreatmentPlanPayments,
    private val receipts: PaymentReceipts,
    private val actorNames: ClinicActorNames,
    private val clinicAccess: ClinicAccessService,
    private val financeAccess: ClinicFinanceAccessService,
    private val clock: Clock,
) {
    /** One snapshot for the queue and "confirmed today", so a confirm in between is not counted on both sides. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun approvals(principal: Any, clinicId: Long, query: ApprovalsQuery): Approvals {
        assertFinanceAdmin(principal, clinicId)
        require(query.page >= 0) { "page must be 0 or more" }
        require(query.size in 1..MAX_PAGE_SIZE) { "size must be between 1 and $MAX_PAGE_SIZE" }
        val queue = queue(clinicId)
        val q = query.q?.trim()?.take(MAX_SEARCH)?.takeIf { it.isNotEmpty() }
        val service = query.service?.trim()?.takeIf { it.isNotEmpty() }
        val f1 = queue.items.filter { item ->
            (q == null || matches(item, q)) &&
                (query.doctorId == null || item.appointment.doctor.id == query.doctorId) &&
                (service == null || item.appointment.serviceTitle?.trim().equals(service, ignoreCase = true))
        }
        val f2 = f1.filter { query.filter == ApprovalFilter.ALL || it.filterBucket(queue.today) == query.filter }
        val from = query.page.toLong() * query.size
        val content = if (from >= f2.size) emptyList() else f2.subList(from.toInt(), minOf(f2.size, from.toInt() + query.size))
        val confirmed = confirmedToday(queue.clinic, queue.today)
        return Approvals(
            content = content,
            totalElements = f2.size.toLong(),
            last = from + query.size >= f2.size,
            page = query.page,
            size = query.size,
            counts = f1.groupingBy { it.filterBucket(queue.today) }.eachCount().let { by ->
                ApprovalCounts(
                    all = f1.size.toLong(),
                    today = (by[ApprovalFilter.TODAY] ?: 0).toLong(),
                    upcoming = (by[ApprovalFilter.UPCOMING] ?: 0).toLong(),
                    overdue = (by[ApprovalFilter.OVERDUE] ?: 0).toLong(),
                )
            },
            totals = totals(f2) { it.currency to it.priceMinor },
            groups = f2.groupBy { if (it.bucket == OVERDUE) null else it.clinicDay }.map { (day, items) ->
                ApprovalGroup(items.first().bucket, day, items.size.toLong(), totals(items) { it.currency to it.priceMinor })
            },
            doctors = queue.items.groupBy { it.appointment.doctor.id }
                .map { (id, items) -> ApprovalDoctor(id, items.first().doctorName.orEmpty(), items.size.toLong()) }
                .sortedWith(compareBy({ it.name.lowercase() }, { it.id })),
            services = queue.items.mapNotNull { it.appointment.serviceTitle?.trim()?.takeIf { t -> t.isNotEmpty() } }.distinct().sorted(),
            confirmedToday = confirmed,
            confirmedTodayTotals = totals(confirmed) { it.currency to it.amountMinor },
            today = queue.today,
            timeZone = AppointmentPaymentRules.zoneOf(queue.clinic).id,
            truncated = queue.truncated,
        )
    }

    /** The badge: visits of the queue whose day has come (today or overdue), all doctors. */
    @Transactional(readOnly = true)
    fun count(principal: Any, clinicId: Long): ApprovalsCount {
        assertFinanceAdmin(principal, clinicId)
        val queue = queue(clinicId)
        val due = queue.items.filter { it.canConfirm }
        return ApprovalsCount(due.size.toLong(), totals(due) { it.currency to it.priceMinor }, queue.truncated)
    }

    /** For Insights: [count] for all doctors; totals limited to [doctorId] when given. */
    @Transactional(readOnly = true)
    fun toApproveSummary(clinicId: Long, doctorId: Long?): ToApproveSummary {
        val due = queue(clinicId).items.filter { it.canConfirm }
        val forTotals = if (doctorId == null) due else due.filter { it.appointment.doctor.id == doctorId }
        return ToApproveSummary(due.size.toLong(), totals(forTotals) { it.currency to it.priceMinor })
    }

    private fun assertFinanceAdmin(principal: Any, clinicId: Long) {
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)
        financeAccess.assertFinanceAdmin(principal, clinicId)
    }

    private class Queue(val clinic: Clinic, val today: LocalDate, val items: List<ApprovalItem>, val truncated: Boolean)

    private fun queue(clinicId: Long): Queue {
        val clinic = clinics.findById(clinicId).orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Clinic not found") }
        // ponytail: at most 2000 open visits per clinic are grouped and paged in memory; filter, group and page in SQL if a clinic gets near it.
        val found = appointments.findAwaitingClinicPayment(clinicId, AppointmentPaymentRules.OPEN_VISIT_STATUSES, PageRequest.of(0, CEILING + 1))
        val today = AppointmentPaymentRules.today(clinic, clock)
        val now = clock.instant()
        return Queue(clinic, today, found.take(CEILING).map { item(it, clinic, today, now) }, found.size > CEILING)
    }

    private fun item(a: Appointment, clinic: Clinic, today: LocalDate, now: Instant): ApprovalItem {
        val day = AppointmentPaymentRules.clinicDay(a.startAt, clinic)
        val bucket = when {
            day < today -> OVERDUE
            day == today -> "TODAY"
            day == today.plusDays(1) -> "TOMORROW"
            else -> "LATER"
        }
        val hint = when {
            day < today -> "VISIT_PASSED"
            day == today && !a.endAt.isAfter(now) -> "VISIT_ENDED"
            else -> null
        }
        return ApprovalItem(a, day, bucket, canConfirm = day <= today, hint = hint)
    }

    private fun ApprovalItem.filterBucket(today: LocalDate): ApprovalFilter = when {
        clinicDay < today -> ApprovalFilter.OVERDUE
        clinicDay == today -> ApprovalFilter.TODAY
        else -> ApprovalFilter.UPCOMING
    }

    private fun matches(item: ApprovalItem, q: String): Boolean =
        item.appointment.patient.fullName.contains(q, ignoreCase = true) ||
            item.appointment.serviceTitle?.contains(q, ignoreCase = true) == true ||
            (q.all { it.isDigit() } && q.toLongOrNull() == item.appointment.patient.id)

    private fun confirmedToday(clinic: Clinic, today: LocalDate): List<ConfirmedRow> {
        val since = today.atStartOfDay(AppointmentPaymentRules.zoneOf(clinic)).toOffsetDateTime()
        val rows = payments.findSettlementsByClinicSince(clinic.id, since).filter { it.paymentNumber != null && it.linkedAppointment != null }
        val withReceipt = receipts.latestFor(rows.map { it.id }).keys
        val names = rows.mapNotNull { it.recordedByUser }.distinctBy { it.id }.associate { it.id to actorNames.displayName(it) }
        return rows.map { p ->
            val a = requireNotNull(p.linkedAppointment)
            ConfirmedRow(
                paymentNumber = requireNotNull(p.paymentNumber),
                appointmentId = a.id,
                patientId = requireNotNull(a.patient.id),
                patientName = a.patient.fullName.trim().takeIf { it.isNotEmpty() },
                doctorName = doctorNameOf(a),
                serviceTitle = p.serviceTitle ?: a.serviceTitle,
                amountMinor = p.amountMinor,
                currency = p.currency,
                method = p.method.name,
                paidAt = p.recordedAt,
                confirmedByName = p.recordedByUser?.let { names[it.id] },
                hasReceipt = p.id in withReceipt,
            )
        }
    }

    private fun <T> totals(items: List<T>, amount: (T) -> Pair<String, Long>): List<CurrencyTotal> =
        items.map(amount).groupBy({ it.first }, { it.second }).toSortedMap()
            .map { (currency, amounts) -> CurrencyTotal(currency, amounts.size.toLong(), amounts.fold(0L, Math::addExact)) }

    companion object {
        const val CEILING = 2000
        const val MAX_PAGE_SIZE = 200
        private const val MAX_SEARCH = 100
        private const val OVERDUE = "OVERDUE"
    }
}
