package com.shifa.clinics.application


import tools.jackson.core.type.TypeReference
import tools.jackson.databind.ObjectMapper
import com.shifa.appointments.domain.Appointment
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.clinics.infrastructure.ClinicRepository
import com.shifa.clinics.infrastructure.TreatmentPlanCatalogItemRepository
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanRepository
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.patients.domain.PatientProfile
import com.shifa.shared.api.MAX_AMOUNT_MINOR
import com.shifa.shared.api.MAX_LINE_QUANTITY
import com.shifa.shared.api.requireWithin
import java.math.BigDecimal
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
class VisitChargeService(
    private val appts: com.shifa.appointments.application.Appointments,
    private val plans: TreatmentPlanRepository,
    private val linesRepo: TreatmentPlanLineRepository,
    private val catalogRepo: TreatmentPlanCatalogItemRepository,
    private val clinics: ClinicRepository,
    private val doctors: com.shifa.doctors.application.DoctorProfiles,
    private val clinicAccess: ClinicAccessService,
    private val financeService: TreatmentPlanFinanceService,
    private val objectMapper: ObjectMapper,
) {

    data class VisitChargeLine(val catalogItemId: Long, val quantity: Int = 1, val unitPriceMinor: Long? = null)

    @Transactional
    fun addVisitCharges(
        principal: Any,
        clinicId: Long,
        appointmentId: Long,
        lines: List<VisitChargeLine>,
    ): TreatmentPlan {
        if (lines.isEmpty()) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "At least one service line required")
        }
        val appt = appts.findByIdWithDoctorAndPatient(appointmentId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found")
        }
        clinicAccess.assertCanAccessAppointmentResource(principal, appt.doctor.id!!)
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)

        val clinicDoctorIds = doctors.findAllByPracticeClinic_Id(clinicId).mapNotNull { it.id }.toSet()
        if (appt.doctor.id !in clinicDoctorIds) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Appointment doctor is not part of this clinic")
        }

        val patientId = appt.patient.id
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Patient not found")
        clinicAccess.assertPatientVisible(principal, patientId)

        val clinic = clinics.findById(clinicId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Clinic not found")
        }

        // ponytail: charges in two currencies in one call go to the plan of the first; split per currency when a clinic prices in two.
        val currency = catalogRepo.findById(lines.first().catalogItemId).map { it.currency }.orElse(clinic.currency)
        val visitPlan = visitPlanFor(clinic, appt.patient, appt.doctor, currency, appointmentId = appointmentId)

        var firstLine: TreatmentPlanLine? = null
        var order = linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(visitPlan.id).maxOfOrNull { it.sortOrder } ?: -1

        for (spec in lines) {
            order += 1
            val catalog = catalogRepo.findById(spec.catalogItemId).orElseThrow {
                ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown catalog item: ${spec.catalogItemId}")
            }
            if (catalog.clinic.id != clinicId) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Catalog item does not belong to this clinic")
            }
            val qty = requireWithin(spec.quantity.toLong(), MAX_LINE_QUANTITY, "quantity").toInt().coerceAtLeast(1)
            val price = requireWithin(spec.unitPriceMinor ?: catalog.defaultPriceMinor, MAX_AMOUNT_MINOR, "unitPriceMinor")
            requireWithin(qty * price, MAX_AMOUNT_MINOR, "unitPriceMinor") // the line total, so plan sums cannot overflow
            val line = TreatmentPlanLine(
                plan = visitPlan,
                catalogItem = catalog,
                title = catalog.title,
                quantity = qty,
                unitPriceMinor = price,
                discountMinor = 0,
                currency = catalog.currency,
                sortOrder = order,
                linkedAppointment = appt,
                status = TreatmentPlanLine.LineStatus.COMPLETED,
            )
            val saved = linesRepo.save(line)
            if (firstLine == null) firstLine = saved
            if (appt.linkedTreatmentPlanLine == null) {
                appt.linkedTreatmentPlanLine = saved
                appts.save(appt)
            }
        }

        visitPlan.updatedAt = java.time.OffsetDateTime.now()
        plans.save(visitPlan)
        financeService.recalculatePlanTotals(visitPlan.id)
        return plans.findById(visitPlan.id).orElseThrow()
    }

    /**
     * Auto-convert priced lines saved inside [Appointment.dentalDocumentation] into
     * a VISIT treatment plan (unpaid by default). Designed to be called from the
     * appointment-complete flow so the doctor doesn't have to re-pick services after
     * already entering them in the per-teeth diagram.
     *
     * - Idempotent: if any line in the VISIT plan is already linked to this
     *   appointment, the method skips (no duplicates on re-completion / retries).
     * - Lines inherit price / currency / title from the stored teeth payload.
     * - Catalog item linkage is preserved when the saved entry exposes it under
     *   `catalogItemId`; otherwise the line is recorded as a free-form charge.
     * - Discount percent (plan-wide in the dental panel) is distributed
     *   proportionally onto each line's `discountMinor` so the finance subtotal
     *   matches the doctor's on-screen total.
     */
    @Transactional
    fun addDentalChargesFromDocumentation(
        principal: Any,
        clinicId: Long,
        appointmentId: Long,
    ): TreatmentPlan? {
        val raw = run {
            val a = appts.findByIdWithDoctorAndPatient(appointmentId).orElse(null) ?: return null
            a.dentalDocumentation?.trim().orEmpty()
        }
        if (raw.isEmpty()) return null

        val parsed: Map<String, Any?> = try {
            objectMapper.readValue(raw, object : TypeReference<Map<String, Any?>>() {})
        } catch (_: Exception) {
            return null
        }
        val teeth = parsed["teeth"] as? Map<*, *> ?: return null

        // Flatten every priced row across all teeth into a list of charges,
        // preserving insertion order for stable sortOrder.
        val charges = mutableListOf<DentalChargeSpec>()
        for ((_, value) in teeth) {
            val list = value as? List<*> ?: continue
            for (row in list) {
                val m = row as? Map<*, *> ?: continue
                // Exact whole minor units only (no wrap of a huge number, no cut fraction); a row outside the bound is left out.
                val amount = (m["amountMinor"] as? Number)?.let { runCatching { BigDecimal(it.toString()).longValueExact() }.getOrNull() } ?: 0L
                if (amount <= 0L || amount > MAX_AMOUNT_MINOR) continue
                val title = m["title"]?.toString()?.trim().orEmpty().ifEmpty { "Service" }
                val currency = m["currency"]?.toString()?.trim().orEmpty().ifEmpty { "UZS" }
                val catalogItemId = (m["catalogItemId"] as? Number)?.toLong()
                charges += DentalChargeSpec(
                    title = title,
                    amountMinor = amount,
                    currency = currency,
                    catalogItemId = catalogItemId,
                )
            }
        }
        if (charges.isEmpty()) return null

        val discountPct = (parsed["discountPercent"] as? Number)?.toDouble()?.coerceIn(0.0, 100.0) ?: 0.0

        val appt = appts.findByIdWithDoctorAndPatient(appointmentId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found")
        }
        clinicAccess.assertCanAccessAppointmentResource(principal, appt.doctor.id!!)
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)

        val clinicDoctorIds = doctors.findAllByPracticeClinic_Id(clinicId).mapNotNull { it.id }.toSet()
        if (appt.doctor.id !in clinicDoctorIds) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Appointment doctor is not part of this clinic")
        }
        val patientId = appt.patient.id
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Patient not found")
        clinicAccess.assertPatientVisible(principal, patientId)

        val clinic = clinics.findById(clinicId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Clinic not found")
        }

        val visitPlan = visitPlanFor(clinic, appt.patient, appt.doctor, charges.first().currency, appointmentId = appointmentId)

        // Idempotency: if any existing line on this VISIT plan is already linked
        // to this appointment, assume we've already converted the dental data
        // (possibly by an earlier completion retry) and skip.
        val existing = linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(visitPlan.id)
        if (existing.any { !it.isSettlement() && it.linkedAppointment?.id == appointmentId }) {
            return visitPlan
        }

        var order = existing.maxOfOrNull { it.sortOrder } ?: -1
        for (spec in charges) {
            order += 1
            val catalog = spec.catalogItemId?.let { id ->
                catalogRepo.findById(id).orElse(null)?.takeIf { it.clinic.id == clinicId }
            }
            val discountMinor = if (discountPct > 0) {
                ((spec.amountMinor.toDouble() * discountPct) / 100.0).toLong()
            } else 0L
            val line = TreatmentPlanLine(
                plan = visitPlan,
                catalogItem = catalog,
                title = spec.title,
                quantity = 1,
                unitPriceMinor = spec.amountMinor,
                discountMinor = discountMinor.coerceAtMost(spec.amountMinor),
                currency = spec.currency,
                sortOrder = order,
                linkedAppointment = appt,
                status = TreatmentPlanLine.LineStatus.COMPLETED,
            )
            val saved = linesRepo.save(line)
            if (appt.linkedTreatmentPlanLine == null) {
                appt.linkedTreatmentPlanLine = saved
                appts.save(appt)
            }
        }

        visitPlan.updatedAt = java.time.OffsetDateTime.now()
        plans.save(visitPlan)
        financeService.recalculatePlanTotals(visitPlan.id)
        return plans.findById(visitPlan.id).orElseThrow()
    }

    /**
     * The VISIT plan that money of this visit in this currency goes to. One rule for visit charges, dental charges and
     * settlements: one VISIT plan per patient, clinic and currency. First a plan of this clinic that already holds a line
     * of the visit, else the newest fitting plan, else a new one. "Fits": its currency is [currency] or not set yet, and
     * for a settlement its status is one the old payments list shows (never DRAFT or ON_HOLD).
     */
    @Transactional
    fun visitPlanFor(
        clinic: Clinic,
        patient: PatientProfile,
        attendingDoctor: DoctorProfile,
        currency: String,
        appointmentId: Long? = null,
        forSettlement: Boolean = false,
    ): TreatmentPlan {
        val wanted = currency.trim().uppercase()
        fun fits(plan: TreatmentPlan): Boolean {
            if (forSettlement && plan.status !in SETTLEMENT_PLAN_STATUSES) return false
            val planCurrency = financeService.planCurrency(plan.id) ?: return true
            return planCurrency.trim().uppercase() == wanted
        }
        val holdingVisit = appointmentId?.let { id ->
            linesRepo.findByLinkedAppointment_Id(id).map { it.plan }.distinctBy { it.id }.filter {
                it.planKind == TreatmentPlan.PlanKind.VISIT && it.clinic.id == clinic.id && it.status != TreatmentPlan.Status.CANCELLED
            }
        }.orEmpty()
        val patientId = requireNotNull(patient.id) { "Patient is not saved" }
        return holdingVisit.firstOrNull(::fits)
            ?: plans.findActiveVisitPlansForPatient(clinic.id, patientId, TreatmentPlan.PlanKind.VISIT).firstOrNull(::fits)
            ?: plans.save(
                TreatmentPlan(
                    clinic = clinic,
                    patient = patient,
                    attendingDoctor = attendingDoctor,
                    status = TreatmentPlan.Status.ACTIVE,
                    title = "Visit charges",
                    planKind = TreatmentPlan.PlanKind.VISIT,
                ),
            )
    }

    private companion object {
        /** The plan statuses the old payments list shows (`ClinicFinanceController.listPayments`). */
        val SETTLEMENT_PLAN_STATUSES = setOf(TreatmentPlan.Status.ACTIVE, TreatmentPlan.Status.IN_PROGRESS, TreatmentPlan.Status.COMPLETED)
    }

    private data class DentalChargeSpec(
        val title: String,
        val amountMinor: Long,
        val currency: String,
        val catalogItemId: Long?,
    )
}
