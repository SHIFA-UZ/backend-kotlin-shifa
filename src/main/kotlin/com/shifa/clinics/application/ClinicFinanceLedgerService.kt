package com.shifa.clinics.application

import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import org.springframework.stereotype.Service
import java.time.Instant
import org.springframework.transaction.annotation.Transactional

/** The line written with a confirmed pay-in-clinic visit (BE-W4); old routines must not edit, move or re-bill it. */
internal fun TreatmentPlanLine.isSettlement() = origin == TreatmentPlanLine.ORIGIN_APPOINTMENT_SETTLEMENT

@Service
class ClinicFinanceLedgerService(
    private val linesRepo: TreatmentPlanLineRepository,
    private val paymentsRepo: TreatmentPlanPaymentRepository,
) {

    internal fun lineTotal(line: TreatmentPlanLine): Long =
        (line.unitPriceMinor * line.quantity - line.discountMinor).coerceAtLeast(0)

    /** Sum of the plan's line totals without settlement lines — the denominator of the pooled payment split. */
    @Transactional(readOnly = true)
    fun planTotalMinor(planId: Long): Long =
        linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(planId)
            .filter { !it.isSettlement() }
            .sumOf { lineTotal(it) }
            .coerceAtLeast(0L)

    /** Resolve which doctor earns credit for a charge line. */
    internal fun earningDoctorId(line: TreatmentPlanLine): Long? =
        line.assignedDoctor?.id ?: line.linkedAppointment?.doctor?.id

    /** UI label: UNPAID | PARTIAL | PAID | NONE — proportional allocation of plan payments across visit lines. */
    internal fun visitPaymentStatus(visitTotal: Long, planPaid: Long, planTotal: Long): String {
        if (visitTotal <= 0L) return "NONE"
        val denom = planTotal.coerceAtLeast(1L)
        val allocated = (planPaid * visitTotal) / denom
        return when {
            allocated >= visitTotal -> "PAID"
            allocated <= 0L -> "UNPAID"
            else -> "PARTIAL"
        }
    }

    internal fun planSimplePaymentStatus(planTotal: Long, planPaid: Long): String {
        if (planTotal <= 0L) return "NONE"
        return when {
            planPaid <= 0L -> "UNPAID"
            planPaid >= planTotal -> "PAID"
            else -> "PARTIAL"
        }
    }

    /**
     * Payments explicitly linked to [appointmentId] count only for that visit.
     * Payments with no appointment link remain in a pool and split across visits proportionally by [visitTotal] / plan total
     * (legacy / wizard "plan-wide" payments).
     */
    internal fun appointmentAttributedPaidMinorFromAllocations(
        appointmentId: Long,
        visitTotal: Long,
        planTotalMinor: Long,
        allocations: List<Pair<Long, Long?>>,
    ): Long {
        var explicit = 0L
        var unallocated = 0L
        for ((amount, apptId) in allocations) {
            when {
                apptId == appointmentId -> explicit += amount
                apptId == null -> unallocated += amount
            }
        }
        val denom = planTotalMinor.coerceAtLeast(1L)
        return explicit + (unallocated * visitTotal) / denom
    }

    /** Per-visit collected amount, capped at [visitTotal]. */
    internal fun appointmentCollectedMinor(
        appointmentId: Long,
        visitTotal: Long,
        planTotalMinor: Long,
        payments: List<TreatmentPlanPayment>,
    ): Long {
        if (visitTotal <= 0L) return 0L
        val raw = appointmentAttributedPaidMinorFromPayments(
            appointmentId,
            visitTotal,
            planTotalMinor,
            payments,
        )
        return raw.coerceAtMost(visitTotal)
    }

    internal fun appointmentAttributedPaidMinorFromPayments(
        appointmentId: Long,
        visitTotal: Long,
        planTotalMinor: Long,
        payments: List<TreatmentPlanPayment>,
    ): Long {
        return appointmentAttributedPaidMinorFromAllocations(
            appointmentId,
            visitTotal,
            planTotalMinor,
            payments.map { p ->
                val aid = runCatching { p.linkedAppointment?.id }.getOrNull()
                p.amountMinor to aid
            },
        )
    }

    /** Gross/collected/status for one visit — shared by appointment ledger rows and visit aggregations. */
    @Transactional(readOnly = true)
    fun visitLedgerFinance(
        appointmentId: Long,
        lines: List<TreatmentPlanLine>,
        paymentsByPlanId: Map<Long, List<TreatmentPlanPayment>> = emptyMap(),
    ): VisitLedgerFinance {
        require(lines.isNotEmpty()) { "lines must not be empty" }
        val visit = splitVisit(
            appointmentId,
            lines,
            planTotal = { planTotalMinor(it) },
            paymentsOf = { paymentsByPlanId[it] ?: paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(it) },
        )
        return VisitLedgerFinance(
            visitTotalMinor = visit.grossMinor,
            visitCollectedMinor = visit.collectedMinor,
            paymentStatus = planSimplePaymentStatus(visit.grossMinor, visit.collectedMinor),
        )
    }

    /** Month-scoped dashboard KPIs derived from visit-level gross/collected totals. */
    @Transactional(readOnly = true)
    fun monthScopedDashboardMetrics(
        clinicId: Long,
        from: Instant,
        toExclusive: Instant,
        patientFilter: Set<Long>?,
    ): MonthScopedFinanceMetrics {
        val visits = visitFinanceTotals(clinicId, from, toExclusive, patientFilter)
        val gross = visits.sumOf { it.grossMinor }
        val collected = visits.sumOf { it.collectedMinor }
        return MonthScopedFinanceMetrics(
            totalRevenueMinor = collected,
            totalExpectedMinor = gross,
            outstandingMinor = visits.sumOf { (it.grossMinor - it.collectedMinor).coerceAtLeast(0) },
        )
    }

    private fun loadPaymentsByPlanIds(planIds: Collection<Long>): Map<Long, List<TreatmentPlanPayment>> {
        if (planIds.isEmpty()) return emptyMap()
        return paymentsRepo.findByPlanIdsOrderByRecordedAtAsc(planIds)
            .groupBy { it.plan.id }
    }

    private fun computeVisitFinance(
        appointmentId: Long,
        apptLines: List<TreatmentPlanLine>,
        planTotalCache: MutableMap<Long, Long>,
        paymentsByPlanId: Map<Long, List<TreatmentPlanPayment>>,
    ): VisitFinanceTotal {
        return splitVisit(
            appointmentId,
            apptLines,
            planTotal = { planId -> planTotalCache.getOrPut(planId) { planTotalMinor(planId) } },
            paymentsOf = { paymentsByPlanId[it].orEmpty() },
        )
    }

    /**
     * One visit's figures. Ordinary lines follow the old rule (the plan of the first ordinary line, its payments
     * without settlements, pooled split). Settlement lines count the settlement payments of this visit from the
     * settlement line's own plan, capped at their total, so a settlement never moves another visit's share.
     */
    private fun splitVisit(
        appointmentId: Long,
        lines: List<TreatmentPlanLine>,
        planTotal: (Long) -> Long,
        paymentsOf: (Long) -> List<TreatmentPlanPayment>,
    ): VisitFinanceTotal {
        // ponytail: a visit's figures cover the currency of its first line; per-currency figures when a clinic really prices in two
        val currency = lines.first().currency
        val kept = lines.filter { it.currency.equals(currency, ignoreCase = true) }
        val (settled, ordinary) = kept.partition { it.isSettlement() }
        val ordinaryGross = ordinary.sumOf { lineTotal(it) }
        val ordinaryCollected = ordinary.firstOrNull()?.let { first ->
            val planId = first.plan.id
            val payments = paymentsOf(planId).filter { it.kind != TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT }
            appointmentCollectedMinor(appointmentId, ordinaryGross, planTotal(planId).coerceAtLeast(1L), payments)
        } ?: 0L
        val settledGross = settled.sumOf { lineTotal(it) }
        val settledCollected = settled.map { it.plan.id }.distinct()
            .flatMap(paymentsOf)
            .filter { it.kind == TreatmentPlanPayment.KIND_APPOINTMENT_SETTLEMENT && it.linkedAppointment?.id == appointmentId }
            .sumOf { it.amountMinor }
            .coerceAtMost(settledGross)
        return VisitFinanceTotal(
            appointmentId = appointmentId,
            grossMinor = ordinaryGross + settledGross,
            collectedMinor = ordinaryCollected + settledCollected,
            lines = kept,
            settledGrossMinor = settledGross,
            settledCollectedMinor = settledCollected,
        )
    }

    /** Loads ledger lines; omit both dates for all-time (matches appointment ledger default scope). */
    private fun loadLedgerLines(
        clinicId: Long,
        from: Instant?,
        toExclusive: Instant?,
    ): List<TreatmentPlanLine> {
        require((from == null) == (toExclusive == null)) {
            "from and toExclusive must both be set or both omitted"
        }
        return if (from == null) {
            linesRepo.findAllLinesForClinicLedger(clinicId)
        } else {
            linesRepo.findLinesForClinicLedgerInRange(clinicId, from, toExclusive!!)
        }
    }

    /**
     * Per-visit gross/collected totals using the same allocation rules as the appointment ledger.
     * Optional [from] / [toExclusive] filter on appointment.startAt (visit date).
     */
    @Transactional(readOnly = true)
    fun visitFinanceTotals(
        clinicId: Long,
        from: Instant?,
        toExclusive: Instant?,
        patientFilter: Set<Long>?,
    ): List<VisitFinanceTotal> {
        val lines = loadLedgerLines(clinicId, from, toExclusive)
        val filtered =
            if (patientFilter == null) lines
            else lines.filter { line ->
                val pid = line.linkedAppointment?.patient?.id ?: return@filter false
                pid in patientFilter
            }
        if (filtered.isEmpty()) return emptyList()

        val byAppointment = filtered.groupBy { it.linkedAppointment!!.id }
        // Every line's plan: a visit's settlement payments sit in the settlement line's plan.
        val planIds = filtered.map { it.plan.id }.toSet()
        val paymentsByPlanId = loadPaymentsByPlanIds(planIds)
        val planTotalCache = mutableMapOf<Long, Long>()
        return byAppointment.map { (apptId, apptLines) ->
            computeVisitFinance(apptId, apptLines, planTotalCache, paymentsByPlanId)
        }
    }

    /**
     * Aggregates doctor earnings from linked appointment charges.
     *
     * Scope matches Finance → By appointment: non-cancelled visits with treatment-plan
     * lines linked to an appointment. [from] / [toExclusive] filter on **appointment.startAt**
     * (visit date); when both are null, all qualifying visits for the clinic are included.
     */
    @Transactional(readOnly = true)
    fun doctorEarnings(
        clinicId: Long,
        from: Instant?,
        toExclusive: Instant?,
        patientFilter: Set<Long>?,
    ): List<DoctorEarningAgg> {
        val visits = visitFinanceTotals(clinicId, from, toExclusive, patientFilter)
        if (visits.isEmpty()) return emptyList()

        data class MutableAgg(var grossMinor: Long, var collectedMinor: Long, var visits: MutableSet<Long>)

        val byDoctor = mutableMapOf<Long, MutableAgg>()
        for (visit in visits) {
            val appt = visit.lines.first().linkedAppointment!!
            val patientId = appt.patient.id
            if (patientFilter != null && patientId != null && patientId !in patientFilter) continue
            for (line in visit.lines) {
                val doctorId = earningDoctorId(line) ?: continue
                val lineAmount = lineTotal(line)
                // A settlement payment belongs to its own line (one per visit); the rest spreads over ordinary lines.
                val ordinaryGross = visit.grossMinor - visit.settledGrossMinor
                val lineCollected = when {
                    line.isSettlement() -> visit.settledCollectedMinor
                    ordinaryGross > 0L -> ((visit.collectedMinor - visit.settledCollectedMinor) * lineAmount) / ordinaryGross
                    else -> 0L
                }
                val agg = byDoctor.getOrPut(doctorId) { MutableAgg(0L, 0L, mutableSetOf()) }
                agg.grossMinor += lineAmount
                agg.collectedMinor += lineCollected.coerceAtMost(lineAmount)
                agg.visits.add(appt.id)
            }
        }
        return byDoctor.map { (doctorId, agg) ->
            DoctorEarningAgg(
                doctorProfileId = doctorId,
                visitCount = agg.visits.size,
                grossMinor = agg.grossMinor,
                collectedMinor = agg.collectedMinor,
                outstandingMinor = (agg.grossMinor - agg.collectedMinor).coerceAtLeast(0),
            )
        }.sortedByDescending { it.grossMinor }
    }

    /** Validates that per-doctor totals reconcile with per-visit totals for the same scope. */
    @Transactional(readOnly = true)
    fun doctorEarningsReconcileWithVisitTotals(
        clinicId: Long,
        from: Instant?,
        toExclusive: Instant?,
        patientFilter: Set<Long>?,
    ): Boolean {
        val visits = visitFinanceTotals(clinicId, from, toExclusive, patientFilter)
        val earnings = doctorEarnings(clinicId, from, toExclusive, patientFilter)
        val visitGross = visits.sumOf { it.grossMinor }
        val visitCollected = visits.sumOf { it.collectedMinor }
        val doctorGross = earnings.sumOf { it.grossMinor }
        val doctorCollected = earnings.sumOf { it.collectedMinor }
        return visitGross == doctorGross && visitCollected == doctorCollected
    }

    data class VisitFinanceTotal(
        val appointmentId: Long,
        val grossMinor: Long,
        val collectedMinor: Long,
        val lines: List<TreatmentPlanLine>,
        val settledGrossMinor: Long = 0L,
        val settledCollectedMinor: Long = 0L,
    )

    data class VisitLedgerFinance(
        val visitTotalMinor: Long,
        val visitCollectedMinor: Long,
        val paymentStatus: String,
    )

    data class MonthScopedFinanceMetrics(
        val totalRevenueMinor: Long,
        val totalExpectedMinor: Long,
        val outstandingMinor: Long,
    )

    data class DoctorEarningAgg(
        val doctorProfileId: Long,
        val visitCount: Int,
        val grossMinor: Long,
        val collectedMinor: Long,
        val outstandingMinor: Long,
        val revenueSharePercent: Int? = null,
        val doctorShareGrossMinor: Long? = null,
        val clinicShareGrossMinor: Long? = null,
        val doctorShareCollectedMinor: Long? = null,
        val clinicShareCollectedMinor: Long? = null,
    )
}
