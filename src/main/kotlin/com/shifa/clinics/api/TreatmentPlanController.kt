package com.shifa.clinics.api

import tools.jackson.core.type.TypeReference
import tools.jackson.databind.ObjectMapper
import com.shifa.appointments.application.PatientDaySlotsService
import com.shifa.appointments.domain.Appointment
import com.shifa.clinics.api.dto.AppendLinesRequest
import com.shifa.clinics.api.dto.BookSlotReq
import com.shifa.clinics.api.dto.CatalogItemDto
import com.shifa.clinics.api.dto.ComposePlanInstallmentsReq
import com.shifa.clinics.api.dto.ComposeTreatmentPlanRequest
import com.shifa.clinics.api.dto.CreatePlanRequest
import com.shifa.clinics.api.dto.DoctorRef
import com.shifa.clinics.api.dto.FulfillPlanRequest
import com.shifa.clinics.api.dto.FulfillmentCandidateDto
import com.shifa.clinics.api.dto.InstallmentScheduleRowDto
import com.shifa.clinics.api.dto.InstallmentSummaryDto
import com.shifa.clinics.api.dto.LineReq
import com.shifa.clinics.api.dto.LinkAppointmentReq
import com.shifa.clinics.api.dto.PatchCatalogItemRequest
import com.shifa.clinics.api.dto.PatchPlanRequest
import com.shifa.clinics.api.dto.PatchPlanStatusRequest
import com.shifa.clinics.api.dto.PaymentReq
import com.shifa.clinics.api.dto.PlanDoctorLocationDto
import com.shifa.clinics.api.dto.PlanServiceOptionDto
import com.shifa.clinics.api.dto.PlanVisitDto
import com.shifa.clinics.api.dto.TreatmentPlanDetailDto
import com.shifa.clinics.api.dto.TreatmentPlanSummaryDto
import com.shifa.clinics.api.dto.UpsertCatalogItemRequest
import com.shifa.clinics.application.ClinicAccessService
import com.shifa.clinics.application.ClinicCatalogService
import com.shifa.clinics.application.ClinicFinanceLedgerService
import com.shifa.clinics.application.DeskPaymentAccess
import com.shifa.clinics.application.DeskPaymentCommand
import com.shifa.clinics.application.DeskPaymentService
import com.shifa.clinics.application.TreatmentPlanFinanceService
import com.shifa.clinics.application.TreatmentPlanFulfillmentService
import com.shifa.clinics.application.isSettlement
import com.shifa.clinics.domain.InstallmentPlan
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanCatalogItem
import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.notifications.domain.Notification
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import com.shifa.shared.api.MAX_AMOUNT_MINOR
import com.shifa.shared.api.requireWithin
import jakarta.validation.Valid
import java.time.Instant
import java.time.OffsetDateTime
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException



@RestController
@RequestMapping("/api/treatment-plans")
class TreatmentPlanController(
    private val clinicAccess: ClinicAccessService,
    private val clinicCatalog: ClinicCatalogService,
    private val financeService: TreatmentPlanFinanceService,
    private val clinicFinanceLedger: ClinicFinanceLedgerService,
    private val fulfillmentService: TreatmentPlanFulfillmentService,
    private val clinics: com.shifa.clinics.application.Clinics,
    private val patients: com.shifa.patients.application.PatientProfiles,
    private val doctors: com.shifa.doctors.application.DoctorProfiles,
    private val catalogRepo: com.shifa.clinics.application.TreatmentPlanCatalogItems,
    private val plans: com.shifa.clinics.application.TreatmentPlans,
    private val linesRepo: com.shifa.clinics.application.TreatmentPlanLines,
    private val paymentsRepo: com.shifa.clinics.application.TreatmentPlanPayments,
    private val appts: com.shifa.appointments.application.Appointments,
    private val installmentPlans: com.shifa.clinics.application.InstallmentPlans,
    private val installmentItems: com.shifa.clinics.application.InstallmentItems,
    private val users: com.shifa.auth.application.Users,
    private val notificationService: com.shifa.notifications.application.NotificationService,
    private val objectMapper: ObjectMapper,
    private val doctorLocations: com.shifa.doctors.application.DoctorLocations,
    private val patientDaySlots: PatientDaySlotsService,
    private val doctorServices: com.shifa.doctors.application.DoctorServices,
    private val doctorServicePrices: com.shifa.doctors.application.DoctorServicePrices,
    private val doctorSettings: com.shifa.doctors.application.DoctorSettingsDoor,
    private val financeAccess: com.shifa.clinics.application.ClinicFinanceAccessService,
    private val installmentService: com.shifa.clinics.application.InstallmentService,
    private val auditService: com.shifa.clinics.application.ClinicFinanceAuditService,
    private val deskPayments: DeskPaymentService,
) {

    data class AppointmentSummaryDto(
        val id: Long,
        val startAt: String,
        val endAt: String,
        val status: String,
        val doctorProfileId: Long,
        val doctorName: String,
    )

    data class LineDetailDto(
        val id: Long,
        val catalogItemId: Long?,
        val title: String,
        val quantity: Int,
        val unitPriceMinor: Long,
        val discountMinor: Long,
        val currency: String,
        val sortOrder: Int,
        val status: String,
        val linkedAppointment: AppointmentSummaryDto?,
        val lineTotalMinor: Long,
        val specialtyMetadata: String?,
        val assignedDoctorId: Long?,
        val notes: String?,
    )

    private fun lineAmt(line: TreatmentPlanLine): Long =
        (line.unitPriceMinor * line.quantity - line.discountMinor).coerceAtLeast(0)

    private fun parseSymptoms(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            objectMapper.readValue(json, object : TypeReference<List<String>>() {})
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun totals(planId: Long): Triple<Long, Long, String> {
        val lineRows = linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(planId)
        val currency = lineRows.firstOrNull()?.currency ?: "UZS"
        val total = lineRows.sumOf { lineAmt(it) }
        val paid = paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(planId).sumOf { it.amountMinor }
        return Triple(total, paid, currency)
    }

    private fun planPaymentLabel(total: Long, paid: Long): String {
        if (total <= 0L) return "NONE"
        return when {
            paid <= 0L -> "UNPAID"
            paid >= total -> "PAID"
            else -> "PARTIAL"
        }
    }

    /** [lineRows] and [paid] are passed by the list endpoint, which loads them for all its plans at once. */
    private fun toSummary(
        plan: TreatmentPlan,
        visitCount: Int? = null,
        lineRows: List<TreatmentPlanLine> = linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(plan.id),
        paid: Long = paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(plan.id).sumOf { it.amountMinor },
    ): TreatmentPlanSummaryDto {
        val total = lineRows.sumOf { lineAmt(it) }
        val cur = lineRows.firstOrNull()?.currency ?: "UZS"
        val visits =
            visitCount
                ?: linesRepo.countDistinctLinkedAppointmentsByPlanId(plan.id).toInt()
        // Settlement lines are not editable plan lines (see toDetail): the counts leave them out, the total keeps them.
        val editable = lineRows.filter { !it.isSettlement() }
        val linesTotal = editable.count { it.status != TreatmentPlanLine.LineStatus.CANCELLED }
        val linesCompleted = editable.count { it.status == TreatmentPlanLine.LineStatus.COMPLETED }
        val patientName = plan.patient.fullName.trim().takeIf { it.isNotEmpty() }
        val doctor = plan.attendingDoctor
        val doctorName = doctor?.let { "${it.firstName} ${it.lastName}".trim() }
        val doctorRefs = plan.attendingDoctors
            .map { DoctorRef(it.id!!, "${it.firstName} ${it.lastName}".trim()) }
            .sortedBy { it.name.lowercase() }
        return TreatmentPlanSummaryDto(
            id = plan.id,
            clinicId = plan.clinic.id!!,
            patientId = plan.patient.id,
            patientName = patientName,
            attendingDoctorId = doctor?.id,
            attendingDoctorName = doctorName,
            attendingDoctors = doctorRefs,
            title = plan.title,
            diagnosis = plan.diagnosis,
            status = plan.status.name,
            notes = plan.notes,
            paymentReminderDays = plan.paymentReminderDays,
            planKind = plan.planKind.name,
            symptoms = parseSymptoms(plan.symptoms),
            totalMinor = total,
            paidMinor = paid,
            owedMinor = (total - paid).coerceAtLeast(0),
            currency = cur,
            planPaymentStatus = planPaymentLabel(total, paid),
            visitCount = visits,
            linesCompletedCount = linesCompleted,
            linesTotalCount = linesTotal,
            createdAt = plan.createdAt.toString(),
            updatedAt = plan.updatedAt.toString(),
        )
    }

    private fun batchVisitCounts(planIds: List<Long>): Map<Long, Int> {
        if (planIds.isEmpty()) return emptyMap()
        return linesRepo.countDistinctLinkedAppointmentsGrouped(planIds).associate { row ->
            (row[0] as Number).toLong() to (row[1] as Number).toInt()
        }
    }

    private fun toLineDetail(line: TreatmentPlanLine): LineDetailDto {
        val appt = line.linkedAppointment
        val apptDto = appt?.let {
            AppointmentSummaryDto(
                id = it.id,
                startAt = it.startAt.toString(),
                endAt = it.endAt.toString(),
                status = it.status.name,
                doctorProfileId = it.doctor.id!!,
                doctorName = "${it.doctor.firstName} ${it.doctor.lastName}",
            )
        }
        return LineDetailDto(
            id = line.id,
            catalogItemId = line.catalogItem?.id,
            title = line.title,
            quantity = line.quantity,
            unitPriceMinor = line.unitPriceMinor,
            discountMinor = line.discountMinor,
            currency = line.currency,
            sortOrder = line.sortOrder,
            status = line.status.name,
            linkedAppointment = apptDto,
            lineTotalMinor = lineAmt(line),
            specialtyMetadata = line.specialtyMetadata,
            assignedDoctorId = line.assignedDoctor?.id,
            notes = line.notes,
        )
    }

    private fun saveLineFromReq(
        plan: TreatmentPlan,
        row: LineReq,
        principal: Any,
    ): TreatmentPlanLine {
        val catalog = row.catalogItemId?.let {
            catalogRepo.findById(it).orElseThrow { ResponseStatusException(HttpStatus.BAD_REQUEST, "Bad catalog item") }
                .also { c ->
                    if (c.clinic.id != plan.clinic.id) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Catalog mismatch")
                }
        }
        val linkedAppt = row.linkedAppointmentId?.let { aid ->
            val a = appts.findById(aid).orElseThrow { ResponseStatusException(HttpStatus.BAD_REQUEST, "Bad appointment") }
            if (a.patient.id != plan.patient.id) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Appointment patient mismatch")
            clinicAccess.assertCanViewDoctorCalendar(principal, a.doctor.id!!)
            a
        }
        val assignedDoctor = row.assignedDoctorId?.let { did ->
            val d = doctors.findById(did).orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Doctor not found") }
            clinicAccess.assertCanViewDoctorCalendar(principal, d.id!!)
            d
        }
        requireWithin(row.quantity * row.unitPriceMinor, MAX_AMOUNT_MINOR, "unitPriceMinor") // the line total, so plan sums cannot overflow
        val line = TreatmentPlanLine(
            plan = plan,
            catalogItem = catalog,
            title = row.title.trim(),
            quantity = row.quantity,
            unitPriceMinor = row.unitPriceMinor,
            discountMinor = row.discountMinor,
            currency = row.currency,
            sortOrder = row.sortOrder,
            linkedAppointment = linkedAppt,
            status = row.status ?: TreatmentPlanLine.LineStatus.PLANNED,
            specialtyMetadata = row.specialtyMetadata,
            notes = row.notes?.trim()?.takeIf { it.isNotEmpty() },
        )
        line.assignedDoctor = assignedDoctor
        val saved = linesRepo.save(line)
        if (linkedAppt != null) {
            linkedAppt.linkedTreatmentPlanLine = saved
            appts.save(linkedAppt)
        }
        return saved
    }

    private fun toDetail(plan: TreatmentPlan): TreatmentPlanDetailDto {
        val summaries = installmentPlans.findByTreatmentPlan_IdOrderByCreatedAtDesc(plan.id).map { ip ->
            val schedule =
                installmentItems.findByInstallmentPlan_IdOrderBySequenceNumberAsc(ip.id).map { ii ->
                    InstallmentScheduleRowDto(
                        installmentItemId = ii.id,
                        sequenceNumber = ii.sequenceNumber,
                        dueDate = ii.dueDate.toString(),
                        amountMinor = ii.amountMinor,
                        currency = ii.currency,
                        status = ii.status.name,
                    )
                }
            InstallmentSummaryDto(
                installmentPlanId = ip.id,
                status = ip.status.name,
                totalAmountMinor = ip.totalAmountMinor,
                currency = ip.currency,
                numInstallments = ip.numInstallments,
                scheduleRows = schedule,
            )
        }
        // Settlement lines stay out of the editable lines, so a client that sends them back cannot duplicate them.
        val lines = linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(plan.id).filter { !it.isSettlement() }.map { toLineDetail(it) }
        return TreatmentPlanDetailDto(
            summary = toSummary(plan),
            lines = lines,
            installmentPlans = summaries,
            dentalPlanDocumentation = plan.dentalPlanDocumentation,
        )
    }

    private fun notifyPatient(
        plan: TreatmentPlan,
        type: Notification.Type,
        title: String,
        message: String,
        afterCommit: Boolean = false,
    ) {
        val patient = plan.patient
        val pid = patient.id ?: return
        // Patient-only notification: do NOT tag the attending doctor here.
        // The doctor row is filtered by `doctor_id` in NotificationController, so
        // including the doctor would surface a patient-facing message in the
        // doctor's feed (e.g. "Your treatment plan status is now CANCELLED").
        val n = Notification(
            patient = patient,
            doctor = null,
            title = title,
            message = message,
            type = type,
            treatmentPlanId = plan.id,
        )
        val saved = notificationService.save(n)
        val data = mapOf("route" to "/bookings/treatment-plan/${plan.id}")
        if (afterCommit) {
            notificationService.sendPatientNotificationAfterCommit(patient.fcmToken, saved, data)
            return
        }
        patient.fcmToken?.let { notificationService.sendPatientNotification(it, saved, data) }
    }

    private fun toCatalogItemDto(item: TreatmentPlanCatalogItem): CatalogItemDto {
        val assigned =
            if (item.appliesToAllDoctors) {
                emptyList()
            } else {
                clinicCatalog.explicitAssignmentIds(item.id)
            }
        return CatalogItemDto(
            id = item.id,
            clinicId = item.clinic.id!!,
            code = item.code,
            title = item.title,
            defaultPriceMinor = item.defaultPriceMinor,
            currency = item.currency,
            active = item.active,
            sortOrder = item.sortOrder,
            appliesToAllDoctors = item.appliesToAllDoctors,
            assignedDoctorProfileIds = assigned,
        )
    }

    /**
     * Clinic-wide plan list with optional patient / status / free-text filters.
     *
     * - When [patientId] is supplied the result is scoped to that patient (legacy
     *   behaviour required by the per-patient view).
     * - Otherwise every plan in the clinic is returned, ordered by most-recent
     *   update first, so the doctor app's "Treatment plans" tab can render a
     *   ledger without forcing the user to pick a patient first.
     * - [status] filters by [TreatmentPlan.Status] case-insensitively.
     * - [planKind] filters by [TreatmentPlan.PlanKind] case-insensitively
     *   (e.g. `COMPREHENSIVE` for the treatment-plan tab; omit to include
     *   auto-generated `VISIT` charge buckets used by finance).
     * - [q] is a free-text needle matched against the plan title and the
     *   patient's full name.
     */
    @GetMapping
    @Transactional(readOnly = true)
    fun listPlans(
        @AuthenticationPrincipal principal: Any,
        @RequestParam clinicId: Long,
        @RequestParam(required = false) patientId: Long? = null,
        @RequestParam(required = false) status: String? = null,
        @RequestParam(required = false) planKind: String? = null,
        @RequestParam(required = false) q: String? = null,
    ): List<TreatmentPlanSummaryDto> {
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)

        val source = if (patientId != null) {
            clinicAccess.assertPatientVisible(principal, patientId)
            plans.findByClinic_IdAndPatient_IdOrderByCreatedAtDesc(clinicId, patientId)
        } else {
            plans.findByClinic_IdOrderByUpdatedAtDescIdDesc(clinicId)
        }

        val statusFilter = status?.trim()?.takeIf { it.isNotEmpty() }
        val planKindFilter = planKind?.trim()?.takeIf { it.isNotEmpty() }
        val needle = q?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()

        return source
            .asSequence()
            .filter { plan ->
                if (statusFilter == null) true
                else plan.status.name.equals(statusFilter, ignoreCase = true)
            }
            .filter { plan ->
                if (planKindFilter == null) true
                else plan.planKind.name.equals(planKindFilter, ignoreCase = true)
            }
            .filter { plan ->
                if (needle == null) return@filter true
                val title = plan.title?.lowercase().orEmpty()
                val pname = plan.patient.fullName.lowercase()
                title.contains(needle) || pname.contains(needle)
            }
            .toList()
            .let { planList ->
                val ids = planList.map { it.id }
                val visitCounts = batchVisitCounts(ids)
                val lines = linesRepo.findByPlan_IdInOrderBySortOrderAscIdAsc(ids).groupBy { it.plan.id }
                val paid = paymentsRepo.sumAmountMinorByPlan(ids)
                planList.map { toSummary(it, visitCounts[it.id] ?: 0, lines[it.id].orEmpty(), paid[it.id] ?: 0L) }
            }
    }

    @GetMapping("/catalog-items")
    fun listCatalog(
        @AuthenticationPrincipal principal: Any,
        @RequestParam clinicId: Long,
    ): List<CatalogItemDto> {
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)
        return catalogRepo.findByClinic_IdOrderByActiveDescSortOrderAscIdAsc(clinicId).map { toCatalogItemDto(it) }
    }

    /**
     * Unified service catalog combining the clinic-managed catalog with
     * doctor-defined profile services.
     *
     * - When [doctorIds] is null/empty, returns the full set: every clinic
     *   catalog item + every doctor-only service (not mirroring a catalog row)
     *   for every doctor practising at the clinic. Used by the Clinic →
     *   Services tab to show the full picture (so doctor-defined services
     *   appear without forcing them through clinic-level provisioning first).
     * - When [doctorIds] is supplied, returns the union of:
     *     - catalog items that apply to at least one of those doctors
     *       (either `appliesToAllDoctors = true`, or one of the doctors is in
     *       the explicit assignment list), and
     *     - doctor-only services from those same doctors.
     *   Used by the treatment-plan wizard so the service picker is filtered to
     *   what the selected attending doctors can actually deliver, and each
     *   line shows a doctor tag.
     *
     * By default inactive doctor services are skipped; clinic catalog rows are
     * always returned (the UI greys out inactive ones), matching the existing
     * `/catalog-items` behaviour.
     */
    @GetMapping("/plan-services")
    @Transactional(readOnly = true)
    fun listPlanServices(
        @AuthenticationPrincipal principal: Any,
        @RequestParam clinicId: Long,
        @RequestParam(required = false) doctorIds: List<Long>? = null,
        @RequestParam(required = false, defaultValue = "false") includeInactiveDoctorServices: Boolean,
    ): List<PlanServiceOptionDto> {
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)

        val practiceDoctors = doctors.findAllByPracticeClinic_Id(clinicId)
        val practiceIds = practiceDoctors.mapNotNull { it.id }.toSet()
        val nameByDoctorId: Map<Long, String> = practiceDoctors.associate { d ->
            (d.id ?: 0L) to "${d.firstName} ${d.lastName}".trim()
        }

        val doctorIdFilter = doctorIds?.toSet()?.takeIf { it.isNotEmpty() }
        if (doctorIdFilter != null) {
            val unknown = doctorIdFilter - practiceIds
            if (unknown.isNotEmpty()) {
                throw ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Doctor(s) not in clinic practice: ${unknown.joinToString()}",
                )
            }
        }

        val out = mutableListOf<PlanServiceOptionDto>()

        val groupLookupDoctorIds = doctorIdFilter ?: practiceIds
        val catalogGroupByItemId = buildCatalogGroupLookup(groupLookupDoctorIds)

        // --- Clinic catalog items -------------------------------------------
        val catalogItems = catalogRepo.findByClinic_IdOrderByActiveDescSortOrderAscIdAsc(clinicId)
        for (item in catalogItems) {
            val offeredBy: Set<Long> = if (item.appliesToAllDoctors) {
                practiceIds
            } else {
                clinicCatalog.explicitAssignmentIds(item.id).toSet()
            }
            if (doctorIdFilter != null && offeredBy.intersect(doctorIdFilter).isEmpty()) {
                continue
            }
            val offeredIds = offeredBy.toList().sorted()
            val catalogGroup = catalogGroupByItemId[item.id]
            out.add(
                PlanServiceOptionDto(
                    key = "catalog:${item.id}",
                    kind = "CLINIC_CATALOG",
                    catalogItemId = item.id,
                    doctorServiceId = null,
                    title = item.title,
                    code = item.code,
                    defaultPriceMinor = item.defaultPriceMinor,
                    currency = item.currency,
                    active = item.active,
                    offeredByDoctorIds = offeredIds,
                    offeredByDoctorNames = offeredIds.map { id ->
                        nameByDoctorId[id]?.takeIf { it.isNotEmpty() } ?: "Doctor #$id"
                    },
                    groupId = catalogGroup?.id,
                    groupName = catalogGroup?.name,
                    groupSortOrder = catalogGroup?.sortOrder,
                ),
            )
        }

        // --- Doctor-only services (not synced from a clinic catalog item) ---
        val targetDoctorIds = doctorIdFilter ?: practiceIds
        for (doctorId in targetDoctorIds) {
            val displayName = nameByDoctorId[doctorId]?.takeIf { it.isNotEmpty() }
                ?: "Doctor #$doctorId"
            val services = doctorServices.findByDoctorIdOrderByCreatedAtAsc(doctorId)
            for (svc in services) {
                if (svc.sourceCatalogItem != null) continue // already represented by a CLINIC_CATALOG row
                if (!includeInactiveDoctorServices && !svc.isActive) continue

                val price = pickDoctorServicePrice(svc.id)
                val amountMinor = price?.amountMinor ?: 0L
                val currency = price?.currency
                    ?: svc.sourceCatalogItem?.currency
                    ?: "UZS"
                out.add(
                    PlanServiceOptionDto(
                        key = "doctor:$doctorId:service:${svc.id}",
                        kind = "DOCTOR_SERVICE",
                        catalogItemId = null,
                        doctorServiceId = svc.id,
                        title = svc.title,
                        code = null,
                        defaultPriceMinor = amountMinor,
                        currency = currency,
                        active = svc.isActive,
                        offeredByDoctorIds = listOf(doctorId),
                        offeredByDoctorNames = listOf(displayName),
                        groupId = svc.group?.id,
                        groupName = svc.group?.name,
                        groupSortOrder = svc.group?.sortOrder,
                    ),
                )
            }
        }

        // Stable display ordering: group order, then title.
        return out.sortedWith(
            compareBy<PlanServiceOptionDto> { it.groupSortOrder ?: Int.MAX_VALUE }
                .thenBy { it.groupName?.lowercase().orEmpty() }
                .thenBy { it.kind != "CLINIC_CATALOG" }
                .thenBy { it.title.lowercase() },
        )
    }

    /** First doctor-service group linked to a clinic catalog item (synced rows). */
    private fun buildCatalogGroupLookup(
        doctorIds: Set<Long>,
    ): Map<Long, com.shifa.doctors.domain.DoctorServiceGroup> {
        val out = mutableMapOf<Long, com.shifa.doctors.domain.DoctorServiceGroup>()
        for (doctorId in doctorIds) {
            val services = doctorServices.findByDoctorIdOrderByCreatedAtAsc(doctorId)
            for (svc in services) {
                val catalogId = svc.sourceCatalogItem?.id ?: continue
                val group = svc.group ?: continue
                out.putIfAbsent(catalogId, group)
            }
        }
        return out
    }

    /**
     * Pick a representative price row for a doctor service. Prefers a row with
     * no `locationId` (the doctor's default) and falls back to the first row
     * the repo returns when only per-location prices exist. Used when surfacing
     * doctor services in the clinic-wide picker, where per-location pricing
     * isn't shown (the treatment-plan line stores a single unit price anyway).
     */
    private fun pickDoctorServicePrice(serviceId: Long): com.shifa.doctors.domain.DoctorServicePrice? {
        val rows = doctorServicePrices.findByService_IdOrderByCurrencyAsc(serviceId)
        if (rows.isEmpty()) return null
        return rows.firstOrNull { it.location == null } ?: rows.first()
    }

    @PostMapping("/catalog-items")
    @Transactional
    fun createCatalogItem(
        @AuthenticationPrincipal principal: Any,
        @RequestBody @Valid req: UpsertCatalogItemRequest,
    ): CatalogItemDto {
        clinicAccess.assertPrincipalMayAccessClinic(principal, req.clinicId)
        val clinic = clinics.findById(req.clinicId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Clinic not found")
        }
        clinicCatalog.validateAssignment(
            req.clinicId,
            req.appliesToAllDoctors,
            req.assignedDoctorProfileIds,
        )
        val saved = catalogRepo.save(
            TreatmentPlanCatalogItem(
                clinic = clinic,
                code = req.code?.trim()?.takeIf { it.isNotEmpty() },
                title = req.title.trim(),
                defaultPriceMinor = req.defaultPriceMinor,
                currency = req.currency,
                active = req.active,
                sortOrder = req.sortOrder,
                appliesToAllDoctors = req.appliesToAllDoctors,
            ),
        )
        if (req.appliesToAllDoctors) {
            clinicCatalog.replaceExplicitAssignments(saved, emptyList())
        } else {
            clinicCatalog.replaceExplicitAssignments(saved, req.assignedDoctorProfileIds)
        }
        clinicCatalog.syncCatalogItemToDoctorServices(saved)
        return toCatalogItemDto(saved)
    }

    @PatchMapping("/catalog-items/{catalogItemId}")
    @Transactional
    fun patchCatalogItem(
        @AuthenticationPrincipal principal: Any,
        @PathVariable catalogItemId: Long,
        @RequestBody @Valid body: PatchCatalogItemRequest,
    ): CatalogItemDto {
        val item = catalogRepo.findById(catalogItemId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Catalog item not found")
        }
        val clinicId = item.clinic.id!!
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)

        body.code?.let { raw ->
            item.code = raw.trim().takeIf { it.isNotEmpty() }
        }
        body.title?.let {
            val t = it.trim()
            if (t.isEmpty()) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Title required")
            item.title = t
        }
        body.defaultPriceMinor?.let { item.defaultPriceMinor = it }
        body.currency?.let { c ->
            val t = c.trim()
            if (t.isNotEmpty()) item.currency = t
        }
        body.active?.let { item.active = it }
        body.sortOrder?.let { item.sortOrder = it }
        item.updatedAt = OffsetDateTime.now()

        when {
            body.appliesToAllDoctors == true -> {
                item.appliesToAllDoctors = true
                clinicCatalog.replaceExplicitAssignments(item, emptyList())
            }
            body.assignedDoctorProfileIds != null -> {
                clinicCatalog.validateAssignment(clinicId, false, body.assignedDoctorProfileIds)
                item.appliesToAllDoctors = false
                clinicCatalog.replaceExplicitAssignments(item, body.assignedDoctorProfileIds)
            }
            body.appliesToAllDoctors == false -> {
                if (item.appliesToAllDoctors) {
                    val ids =
                        body.assignedDoctorProfileIds ?: throw ResponseStatusException(
                            HttpStatus.BAD_REQUEST,
                            "assignedDoctorProfileIds required when switching off all-doctors mode",
                        )
                    clinicCatalog.validateAssignment(clinicId, false, ids)
                    item.appliesToAllDoctors = false
                    clinicCatalog.replaceExplicitAssignments(item, ids)
                }
            }
        }

        catalogRepo.save(item)
        clinicCatalog.syncCatalogItemToDoctorServices(item)
        return toCatalogItemDto(item)
    }

    @PostMapping
    @Transactional
    fun createPlan(
        @AuthenticationPrincipal principal: Any,
        @RequestBody @Valid req: CreatePlanRequest,
    ): TreatmentPlanSummaryDto = toSummary(newPlan(principal, req))

    private fun newPlan(principal: Any, req: CreatePlanRequest): TreatmentPlan {
        clinicAccess.assertPrincipalMayAccessClinic(principal, req.clinicId)
        clinicAccess.assertPatientVisible(principal, req.patientId)
        val clinic = clinics.findById(req.clinicId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Clinic not found")
        }
        val patient = patients.findById(req.patientId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Patient not found")
        }
        // Resolve every requested doctor and de-duplicate while keeping the
        // caller-provided order so the first id can play the role of the
        // back-compat "primary" attending doctor.
        val combinedIds = buildList {
            req.attendingDoctorIds?.let { addAll(it) }
            req.attendingDoctorId?.let { add(it) }
        }.distinct()
        val resolvedDoctors = combinedIds.map { docId ->
            val d = doctors.findById(docId).orElseThrow {
                ResponseStatusException(HttpStatus.NOT_FOUND, "Doctor $docId not found")
            }
            clinicAccess.assertCanViewDoctorCalendar(principal, d.id!!)
            d
        }
        val attending = resolvedDoctors.firstOrNull()
        val uid = clinicAccess.resolveBookingActorUserId(principal)
        val user = users.findById(uid).orElse(null)
        val symptomsJson = req.symptoms?.takeIf { it.isNotEmpty() }?.let { objectMapper.writeValueAsString(it) }
        return plans.save(
            TreatmentPlan(
                clinic = clinic,
                patient = patient,
                attendingDoctor = attending,
                attendingDoctors = resolvedDoctors.toMutableSet(),
                status = TreatmentPlan.Status.DRAFT,
                title = req.title?.trim(),
                symptoms = symptomsJson,
                planKind = req.planKind ?: TreatmentPlan.PlanKind.COMPREHENSIVE,
                diagnosis = req.diagnosis?.trim(),
                notes = req.notes?.trim(),
                paymentReminderDays = req.paymentReminderDays,
                createdByUser = user,
                dentalPlanDocumentation = req.dentalPlanDocumentation?.trim()?.takeIf { it.isNotEmpty() },
            ),
        )
    }

    /**
     * The plan wizard in one transaction (BE-12): plan, lines, booked slots, initial payment, installments and the target
     * status, or nothing at all. Installments must add up to the outstanding amount (400 `INSTALLMENTS_MISMATCH` with
     * `outstandingMinor` and `scheduledMinor`). The patient gets one notification, after the commit. Honours
     * `Idempotency-Key` (shared/api/IdempotencyFilter).
     */
    @PostMapping("/compose")
    @io.swagger.v3.oas.annotations.Parameter(
        name = "Idempotency-Key",
        `in` = io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER,
        required = false,
        description = "Optional, 8-128 of [A-Za-z0-9_-] (a UUID). The first 2xx answer for the key is replayed for 24 h " +
            "(header Idempotent-Replayed: true); another path or body with the same key is 409 IDEMPOTENCY_KEY_REUSED, " +
            "a key still running is 409 IDEMPOTENCY_IN_PROGRESS, a malformed key is 400 IDEMPOTENCY_KEY_INVALID.",
    )
    @Transactional
    fun composePlan(
        @AuthenticationPrincipal principal: Any,
        @RequestBody @Valid req: ComposeTreatmentPlanRequest,
    ): TreatmentPlanDetailDto {
        val plan = newPlan(principal, req.plan)
        if (req.initialPayment != null || req.installments != null) {
            financeAccess.assertCanManagePatientFinance(principal, plan.clinic.id!!, plan.patient.id!!)
        }
        val lines = req.lines.map { saveLineFromReq(plan, it, principal) }
        val slots = req.slots.map { s ->
            val lineId = s.lineIndex?.let { i ->
                lines.getOrNull(i)?.id ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Slot lineIndex $i has no line")
            }
            BookSlotReq(s.doctorId, s.startAt, s.slotMinutes, s.locationId, lineId, s.notes)
        }
        if (slots.isNotEmpty()) bookSlotsOnPlan(principal, plan, slots)
        financeService.recalculatePlanTotals(plan.id)

        val user = users.findById(clinicAccess.resolveBookingActorUserId(principal)).orElse(null)
        req.initialPayment?.let { p ->
            deskPayments.record(
                DeskPaymentCommand(
                    principal, DeskPaymentAccess.FINANCE_ROUTE, plan.id, p.amountMinor, p.currency, p.method, p.memo,
                    allowOverpayment = p.allowOverpayment,
                ),
            )
        }
        req.installments?.let { composeInstallments(plan, it, user) }
        req.status?.let { plan.status = it }
        plan.updatedAt = OffsetDateTime.now()
        plans.save(plan)
        notifyPatient(
            plan,
            Notification.Type.TREATMENT_PLAN_UPDATED,
            "Treatment plan",
            "Your clinic prepared a treatment plan for you. Please review it and the payment details in the app.",
            afterCommit = true,
        )
        return toDetail(plan)
    }

    private fun composeInstallments(plan: TreatmentPlan, req: ComposePlanInstallmentsReq, user: com.shifa.auth.domain.User?) {
        val outstanding = financeService.planLiveTotals(plan.id).remainingMinor
        val schedule = req.scheduleItems?.takeIf { it.isNotEmpty() }
            ?.map { com.shifa.clinics.application.InstallmentService.InstallmentScheduleItem(it.dueDate, it.amountMinor) }
        val scheduled = schedule?.sumOf { it.amountMinor } ?: req.totalAmountMinor ?: outstanding
        if (scheduled != outstanding || outstanding <= 0) {
            throw CodedStatusException(
                HttpStatus.BAD_REQUEST,
                "Installments add up to $scheduled but $outstanding is outstanding",
                ErrorCode.INSTALLMENTS_MISMATCH,
                extra = mapOf("outstandingMinor" to outstanding, "scheduledMinor" to scheduled),
            )
        }
        val frequency = InstallmentPlan.Frequency.entries.find { it.name == req.frequency.uppercase() }
        val startDate = req.startDate ?: schedule?.first()?.dueDate
        require(frequency != null) { "Unknown frequency '${req.frequency}'. Allowed: WEEKLY, BIWEEKLY, MONTHLY, CUSTOM" }
        require(startDate != null) { "startDate is required without scheduleItems" }
        val installmentPlan = installmentService.createInstallmentPlan(
            treatmentPlanId = plan.id,
            request = com.shifa.clinics.application.InstallmentService.CreateInstallmentRequest(
                totalAmountMinor = outstanding,
                currency = req.currency,
                numInstallments = schedule?.size ?: req.numInstallments,
                frequency = frequency,
                startDate = startDate,
                notes = req.notes?.trim(),
                scheduleItems = schedule,
            ),
            createdByUser = user,
        )
        val items = installmentItems.findByInstallmentPlan_IdOrderBySequenceNumberAsc(installmentPlan.id)
        financeService.ensureInstallmentInvoice(
            treatmentPlan = plan,
            installmentPlanId = installmentPlan.id,
            totalScheduledMinor = items.sumOf { it.amountMinor },
            currency = installmentPlan.currency,
            firstDueDate = items.minOfOrNull { it.dueDate },
            createdByUser = user,
        )
        user?.let { auditService.log(plan.clinic, it, "CREATE", "INSTALLMENT_PLAN", installmentPlan.id) }
    }

    @GetMapping("/{planId}")
    fun getPlan(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
    ): TreatmentPlanSummaryDto {
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        clinicAccess.assertPrincipalMayAccessClinic(principal, plan.clinic.id!!)
        clinicAccess.assertPatientVisible(principal, plan.patient.id!!)
        return toSummary(plan)
    }

    @GetMapping("/{planId}/detail")
    @Transactional(readOnly = true)
    fun getPlanDetail(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
    ): TreatmentPlanDetailDto {
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        clinicAccess.assertPrincipalMayAccessClinic(principal, plan.clinic.id!!)
        clinicAccess.assertPatientVisible(principal, plan.patient.id!!)
        return toDetail(plan)
    }

    /**
     * The plan as a PDF (BE-01): the detail's data in the doctor app's layout. Same access as [getPlanDetail].
     * [lang] (`en`, `uz`, `ru`) defaults to the profile language of the signed-in doctor (staff: the attending doctor).
     */
    @GetMapping("/{planId}/pdf")
    @Transactional(readOnly = true)
    fun getPlanPdf(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
        @RequestParam(required = false) lang: String?,
    ): org.springframework.http.ResponseEntity<ByteArray> {
        val language = com.shifa.shared.pdf.PdfLanguage.parse(lang)
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        clinicAccess.assertPrincipalMayAccessClinic(principal, plan.clinic.id!!)
        clinicAccess.assertPatientVisible(principal, plan.patient.id!!)
        val doctorId = (principal as? com.shifa.shared.security.DoctorPrincipal)?.profile?.id ?: plan.attendingDoctor?.id
        val labels = com.shifa.clinics.application.TreatmentPlanPdfLabels.of(
            language ?: doctorId?.let { id -> doctorSettings.findByDoctorId(id).map { it.language }.orElse(null) },
        )
        val bytes = com.shifa.clinics.application.TreatmentPlanPdf.pdf(toPdfData(plan, toDetail(plan)), labels)
        return org.springframework.http.ResponseEntity.ok()
            .contentType(org.springframework.http.MediaType.APPLICATION_PDF)
            .header(
                org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                org.springframework.http.ContentDisposition.inline().filename("treatment-plan-${plan.id}.pdf").build().toString(),
            )
            .body(bytes)
    }

    /** The detail as the PDF's input; dates in the clinic's zone, as the app showed them. */
    private fun toPdfData(plan: TreatmentPlan, detail: TreatmentPlanDetailDto): com.shifa.clinics.application.TreatmentPlanPdfData {
        val zone = runCatching { java.time.ZoneId.of(plan.clinic.timeZone) }.getOrElse { java.time.ZoneId.of("Asia/Tashkent") }
        val day = java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy")
        val s = detail.summary
        return com.shifa.clinics.application.TreatmentPlanPdfData(
            summary = com.shifa.clinics.application.PlanPdfSummary(
                id = s.id,
                patientId = s.patientId,
                patientName = s.patientName,
                title = s.title,
                diagnosis = s.diagnosis,
                status = s.status,
                notes = s.notes,
                symptoms = s.symptoms,
                totalMinor = s.totalMinor,
                paidMinor = s.paidMinor,
                owedMinor = s.owedMinor,
                currency = s.currency,
            ),
            lines = detail.lines.map {
                com.shifa.clinics.application.PlanPdfLine(
                    id = it.id,
                    title = it.title,
                    quantity = it.quantity,
                    unitPriceMinor = it.unitPriceMinor,
                    discountMinor = it.discountMinor,
                    currency = it.currency,
                    sortOrder = it.sortOrder,
                    status = it.status,
                    lineTotalMinor = it.lineTotalMinor,
                    tooth = toothOf(it.specialtyMetadata),
                )
            },
            schedules = detail.installmentPlans.map { ip ->
                com.shifa.clinics.application.PlanPdfSchedule(
                    id = ip.installmentPlanId,
                    status = ip.status,
                    totalAmountMinor = ip.totalAmountMinor,
                    currency = ip.currency,
                    items = ip.scheduleRows.map {
                        com.shifa.clinics.application.PlanPdfInstallment(it.sequenceNumber, it.amountMinor, it.currency, it.dueDate, it.status)
                    },
                )
            },
            clinic = plan.clinic.name.takeIf { it.isNotBlank() },
            generatedAt = java.time.ZonedDateTime.now(zone).format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")),
            created = plan.createdAt.atZoneSameInstant(zone).format(day),
            updated = plan.updatedAt.atZoneSameInstant(zone).format(day),
            doctors = s.attendingDoctors.map { it.name }.filter { it.isNotBlank() }
                .ifEmpty { listOfNotNull(s.attendingDoctorName) }
                .joinToString(", ")
                .ifEmpty { null },
        )
    }

    /** The FDI tooth in a line's specialty metadata (`{"fdi":"16",...}`); null when none or unreadable. */
    private fun toothOf(metadata: String?): String? =
        metadata?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { objectMapper.readTree(raw).path("fdi") }.getOrNull()
                ?.takeIf { it.isValueNode }
                ?.asString()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }

    /**
     * All appointments linked to [planId] via plan lines — upcoming, past, and
     * cancelled. Includes per-visit charge totals and collected amounts using
     * the same allocation rules as Finance → By appointment.
     */
    @GetMapping("/{planId}/visits")
    @Transactional(readOnly = true)
    fun listPlanVisits(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
    ): List<PlanVisitDto> {
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        clinicAccess.assertPrincipalMayAccessClinic(principal, plan.clinic.id!!)
        clinicAccess.assertPatientVisible(principal, plan.patient.id!!)

        val lines = linesRepo.findLinkedAppointmentLinesForPlan(planId)
        if (lines.isEmpty()) return emptyList()

        val paymentsByPlan = mapOf(planId to paymentsRepo.findByPlan_IdOrderByRecordedAtAsc(planId))
        val now = Instant.now()

        val visits =
            lines
                .groupBy { it.linkedAppointment!!.id }
                .map { (apptId, apptLines) ->
                    val appt = apptLines.first().linkedAppointment!!
                    val finance =
                        clinicFinanceLedger.visitLedgerFinance(
                            apptId,
                            apptLines,
                            paymentsByPlan,
                        )
                    val timing =
                        when {
                            appt.status == Appointment.Status.CANCELLED -> "CANCELLED"
                            appt.startAt.isAfter(now) -> "UPCOMING"
                            else -> "PAST"
                        }
                    PlanVisitDto(
                        appointmentId = apptId,
                        startAt = appt.startAt.toString(),
                        endAt = appt.endAt.toString(),
                        status = appt.status.name,
                        doctorProfileId = appt.doctor.id!!,
                        doctorName = "${appt.doctor.firstName} ${appt.doctor.lastName}".trim(),
                        location = appt.location,
                        services = apptLines.map { it.title }.distinct(),
                        visitTotalMinor = finance.visitTotalMinor,
                        visitCollectedMinor = finance.visitCollectedMinor,
                        visitOwedMinor =
                            (finance.visitTotalMinor - finance.visitCollectedMinor).coerceAtLeast(0),
                        currency = apptLines.first().currency,
                        visitPaymentStatus = finance.paymentStatus,
                        timing = timing,
                    )
                }

        return visits.sortedWith(
            compareBy<PlanVisitDto> { v ->
                when (v.timing) {
                    "UPCOMING" -> 0
                    "PAST" -> 1
                    else -> 2
                }
            }.thenBy { v ->
                if (v.timing == "UPCOMING") v.startAt else ""
            }.thenByDescending { v ->
                if (v.timing != "UPCOMING") v.startAt else ""
            },
        )
    }

    @PatchMapping("/{planId}")
    @Transactional
    fun patchPlan(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
        @RequestBody body: PatchPlanRequest,
    ): TreatmentPlanSummaryDto {
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        clinicAccess.assertPrincipalMayAccessClinic(principal, plan.clinic.id!!)
        clinicAccess.assertPatientVisible(principal, plan.patient.id!!)
        body.title?.let { plan.title = it.trim().takeIf { s -> s.isNotEmpty() } }
        body.diagnosis?.let { plan.diagnosis = it.trim().takeIf { s -> s.isNotEmpty() } }
        body.notes?.let { plan.notes = it.trim().takeIf { s -> s.isNotEmpty() } }
        body.paymentReminderDays?.let { plan.paymentReminderDays = it }
        body.attendingDoctorId?.let { aid ->
            val d = doctors.findById(aid).orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND) }
            clinicAccess.assertCanViewDoctorCalendar(principal, d.id!!)
            plan.attendingDoctor = d
            // Ensure the primary is also part of the explicit doctor set.
            if (plan.attendingDoctors.none { it.id == d.id }) plan.attendingDoctors.add(d)
        }
        body.attendingDoctorIds?.let { ids ->
            val resolved = ids.distinct().map { docId ->
                val d = doctors.findById(docId).orElseThrow {
                    ResponseStatusException(HttpStatus.NOT_FOUND, "Doctor $docId not found")
                }
                clinicAccess.assertCanViewDoctorCalendar(principal, d.id!!)
                d
            }
            plan.attendingDoctors.clear()
            plan.attendingDoctors.addAll(resolved)
            // Keep primary in sync: prefer the previously-set primary if it's
            // still in the list, otherwise fall back to the first entry.
            val primaryStillPresent = plan.attendingDoctor?.let { current ->
                resolved.any { it.id == current.id }
            } ?: false
            if (!primaryStillPresent) plan.attendingDoctor = resolved.firstOrNull()
        }
        body.symptoms?.let { s ->
            plan.symptoms = s.takeIf { it.isNotEmpty() }?.let { objectMapper.writeValueAsString(it) }
        }
        body.dentalPlanDocumentation?.let { raw ->
            plan.dentalPlanDocumentation = raw.trim().takeIf { it.isNotEmpty() }
        }
        plan.updatedAt = OffsetDateTime.now()
        plans.save(plan)
        return toSummary(plan)
    }

    @PostMapping("/{planId}/link-appointments")
    @Transactional
    @Suppress("LoopWithTooManyJumpStatements") // the settlement skip is a second `continue` in the legacy loop
    fun linkAppointments(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
        @RequestBody body: List<LinkAppointmentReq>,
    ): TreatmentPlanDetailDto {
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        clinicAccess.assertPrincipalMayAccessClinic(principal, plan.clinic.id!!)
        clinicAccess.assertPatientVisible(principal, plan.patient.id!!)

        for (pair in body) {
            val line = linesRepo.findById(pair.lineId).orElseThrow {
                ResponseStatusException(HttpStatus.NOT_FOUND, "Line not found")
            }
            if (line.plan.id != planId) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Line not on this plan")
            if (line.isSettlement()) continue // a settlement line keeps its visit

            val oldAppt = line.linkedAppointment
            oldAppt?.let { a ->
                if (a.linkedTreatmentPlanLine?.id == line.id) {
                    a.linkedTreatmentPlanLine = null
                    appts.save(a)
                }
            }

            if (pair.appointmentId == null) {
                line.linkedAppointment = null
                linesRepo.save(line)
                continue
            }

            val appt = appts.findById(pair.appointmentId).orElseThrow {
                ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found")
            }
            if (appt.patient.id != plan.patient.id) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Appointment patient mismatch")
            }
            clinicAccess.assertCanViewDoctorCalendar(principal, appt.doctor.id!!)
            line.linkedAppointment = appt
            linesRepo.save(line)
            appt.linkedTreatmentPlanLine = line
            appts.save(appt)
        }

        plan.updatedAt = OffsetDateTime.now()
        plans.save(plan)
        notifyPatient(
            plan,
            Notification.Type.TREATMENT_PLAN_UPDATED,
            "Treatment plan updated",
            "Your clinic linked visits to your treatment plan.",
            afterCommit = true,
        )
        return toDetail(plans.findById(planId).orElseThrow())
    }

    @PostMapping("/{planId}/lines")
    @Transactional
    fun replaceLines(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
        @RequestBody @Valid body: List<LineReq>,
    ): TreatmentPlanSummaryDto {
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        clinicAccess.assertPrincipalMayAccessClinic(principal, plan.clinic.id!!)
        clinicAccess.assertPatientVisible(principal, plan.patient.id!!)

        linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(planId).forEach { line ->
            if (line.isSettlement()) return@forEach
            line.linkedAppointment?.let { a ->
                if (a.linkedTreatmentPlanLine?.id == line.id) {
                    a.linkedTreatmentPlanLine = null
                    appts.save(a)
                }
            }
            linesRepo.delete(line)
        }

        for (row in body) {
            saveLineFromReq(plan, row, principal)
        }
        plan.updatedAt = OffsetDateTime.now()
        plans.save(plan)
        financeService.recalculatePlanTotals(planId)
        notifyPatient(
            plan,
            Notification.Type.TREATMENT_PLAN_UPDATED,
            "Treatment plan updated",
            "Your clinic updated your treatment plan. Please review payment details in the app.",
            afterCommit = true,
        )
        return toSummary(plans.findById(planId).orElseThrow())
    }

    @GetMapping("/{planId}/fulfillment-candidates")
    fun fulfillmentCandidates(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
        @RequestParam(required = false) appointmentId: Long?,
    ): List<FulfillmentCandidateDto> {
        return fulfillmentService.fulfillmentCandidates(principal, planId, appointmentId).map { c ->
            FulfillmentCandidateDto(
                lineId = c.lineId,
                title = c.title,
                fdi = c.fdi,
                dentition = c.dentition,
                unitPriceMinor = c.unitPriceMinor,
                quantity = c.quantity,
                discountMinor = c.discountMinor,
                currency = c.currency,
                lineTotalMinor = c.lineTotalMinor,
                status = c.status,
                toothMatch = c.toothMatch,
            )
        }
    }

    @PostMapping("/{planId}/appointments/{appointmentId}/fulfill")
    @Transactional
    fun fulfillPlanLines(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
        @PathVariable appointmentId: Long,
        @RequestBody @Valid body: FulfillPlanRequest,
    ): TreatmentPlanDetailDto {
        val plan = fulfillmentService.fulfillLines(principal, planId, appointmentId, body.lineIds)
        return toDetail(plan)
    }

    @PostMapping("/{planId}/lines/append")
    @Transactional
    fun appendLines(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
        @RequestBody @Valid body: AppendLinesRequest,
    ): TreatmentPlanDetailDto {
        val specs = body.lines.map { row ->
            TreatmentPlanFulfillmentService.AppendLineSpec(
                catalogItemId = row.catalogItemId,
                title = row.title,
                quantity = row.quantity,
                unitPriceMinor = row.unitPriceMinor,
                discountMinor = row.discountMinor,
                currency = row.currency,
                specialtyMetadata = row.specialtyMetadata,
                assignedDoctorId = row.assignedDoctorId,
                notes = row.notes,
            )
        }
        val plan = fulfillmentService.appendLines(principal, planId, body.appointmentId, specs)
        notifyPatient(
            plan,
            Notification.Type.TREATMENT_PLAN_UPDATED,
            "Treatment plan updated",
            "Your clinic added procedures to your treatment plan.",
        )
        return toDetail(plan)
    }

    @PatchMapping("/{planId}/status")
    @Transactional
    fun patchStatus(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
        @RequestBody @Valid body: PatchPlanStatusRequest,
    ): TreatmentPlanSummaryDto {
        // Row lock, then a fresh read: the whole-row save below must not write back totals a payment committed meanwhile.
        val plan = plans.findByIdForUpdate(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        clinicAccess.assertPrincipalMayAccessClinic(principal, plan.clinic.id!!)
        clinicAccess.assertPatientVisible(principal, plan.patient.id!!)
        plan.status = body.status
        plan.updatedAt = OffsetDateTime.now()
        plans.save(plan)
        notifyPatient(plan, Notification.Type.TREATMENT_PLAN_UPDATED, "Treatment plan status", "Your treatment plan status is now ${body.status.name}.")
        return toSummary(plan)
    }

    // -- Free-slot lookup + multi-slot booking for the plan wizard -----------

    /**
     * Practice locations for [doctorId], for the treatment-plan wizard slot
     * picker. When a doctor has several locations the client must choose one
     * before loading free slots for that site.
     */
    @GetMapping("/doctor-locations")
    @Transactional(readOnly = true)
    fun doctorLocations(
        @AuthenticationPrincipal principal: Any,
        @RequestParam clinicId: Long,
        @RequestParam doctorId: Long,
    ): List<PlanDoctorLocationDto> {
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)
        clinicAccess.assertCanViewDoctorCalendar(principal, doctorId)
        val doctor = doctors.findById(doctorId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Doctor not found")
        }
        val structured = doctorLocations.findByDoctorIdOrderByIsPrimaryDescIdAsc(doctor.id!!)
        if (structured.isNotEmpty()) {
            return structured.map { loc ->
                PlanDoctorLocationDto(
                    id = loc.id!!,
                    label = loc.label,
                    clinic = loc.clinic,
                    address = loc.address,
                    isPrimary = loc.isPrimary,
                )
            }
        }
        val hasLegacy = !doctor.clinic.isNullOrBlank() ||
            !doctor.address.isNullOrBlank() ||
            doctor.latitude != null ||
            !doctor.locationCity.isNullOrBlank()
        if (!hasLegacy) return emptyList()
        return listOf(
            PlanDoctorLocationDto(
                id = -1L,
                label = doctor.clinic ?: "Main clinic",
                clinic = doctor.clinic,
                address = doctor.address,
                isPrimary = true,
            ),
        )
    }

    /**
     * Returns bookable free slots for [doctorId] on [day]. Wraps
     * [PatientDaySlotsService] but is exposed under the treatment-plan namespace
     * with a non-patient principal so the doctor app's plan wizard can browse
     * availability for any doctor in the clinic.
     */
    @GetMapping("/free-slots")
    @Transactional(readOnly = true)
    fun freeSlots(
        @AuthenticationPrincipal principal: Any,
        @RequestParam clinicId: Long,
        @RequestParam doctorId: Long,
        @RequestParam day: String,
        @RequestParam(required = false) locationId: Long?,
    ): List<PatientDaySlotsService.AvailableSlotDto> {
        clinicAccess.assertPrincipalMayAccessClinic(principal, clinicId)
        clinicAccess.assertCanViewDoctorCalendar(principal, doctorId)
        val doctor = doctors.findById(doctorId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Doctor not found")
        }
        val date = try {
            java.time.LocalDate.parse(day)
        } catch (e: Exception) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid day (expected YYYY-MM-DD)")
        }
        return patientDaySlots.availableSlotsForDay(doctor, date, locationId)
    }

    /**
     * Books a batch of free slots against this plan's patient atomically.
     *
     * Each entry creates a [Appointment] for `plan.patient` with the requested
     * doctor at the requested instant, status [Appointment.Status.CONFIRMED]
     * (the clinic is booking on the patient's behalf so there is no need for
     * a separate confirmation step). If [BookSlotReq.lineId] is supplied the
     * appointment is also linked to that plan line, and conflict detection
     * mirrors the patient self-booking endpoint so two patients can't end up
     * in the same slot.
     */
    @PostMapping("/{planId}/book-slots")
    @Transactional
    fun bookSlots(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
        @RequestBody @Valid body: List<BookSlotReq>,
    ): TreatmentPlanDetailDto {
        if (body.isEmpty()) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "No slots to book")
        }
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        clinicAccess.assertPrincipalMayAccessClinic(principal, plan.clinic.id!!)
        clinicAccess.assertPatientVisible(principal, plan.patient.id!!)
        bookSlotsOnPlan(principal, plan, body)

        plan.updatedAt = OffsetDateTime.now()
        plans.save(plan)
        notifyPatient(
            plan,
            Notification.Type.TREATMENT_PLAN_UPDATED,
            "Visits scheduled",
            "Your clinic scheduled new visits as part of your treatment plan.",
        )
        return toDetail(plans.findById(planId).orElseThrow())
    }

    /** Books each slot for the plan's patient and links it to its line (or a placeholder line); shared with compose. */
    @Suppress("CyclomaticComplexMethod", "ThrowsCount") // moved unchanged out of bookSlots (baselined there)
    private fun bookSlotsOnPlan(principal: Any, plan: TreatmentPlan, body: List<BookSlotReq>) {
        val planId = plan.id
        val uid = clinicAccess.resolveBookingActorUserId(principal)
        val bookedBy = users.findById(uid).orElse(null)

        for (slot in body) {
            val doctor = doctors.findById(slot.doctorId).orElseThrow {
                ResponseStatusException(HttpStatus.NOT_FOUND, "Doctor ${slot.doctorId} not found")
            }
            clinicAccess.assertCanViewDoctorCalendar(principal, doctor.id!!)

            val startInstant = try {
                java.time.Instant.parse(slot.startAt)
            } catch (e: Exception) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Bad startAt for slot")
            }
            val endInstant = startInstant.plusSeconds(slot.slotMinutes * 60L)

            if (appts.findOverlapping(doctor.id!!, startInstant, endInstant).isNotEmpty()) {
                throw ResponseStatusException(HttpStatus.CONFLICT, "Slot already taken for doctor ${doctor.id}")
            }
            if (appts.findOverlappingForPatient(plan.patient.id!!, startInstant, endInstant).isNotEmpty()) {
                throw ResponseStatusException(HttpStatus.CONFLICT, "Patient already has an appointment overlapping this slot")
            }

            // Pick the structured location either from the request or the
            // doctor's primary location, then resolve a human-readable label.
            val locationRef = slot.locationId?.let { lid ->
                doctorLocations.findById(lid).orElseThrow {
                    ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid locationId")
                }.also { dl ->
                    if (dl.doctor.id != doctor.id) {
                        throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Location does not belong to doctor")
                    }
                }
            } ?: doctorLocations.findByDoctorIdAndIsPrimaryTrue(doctor.id!!).orElse(null)
                ?: doctorLocations.findByDoctorIdOrderByIsPrimaryDescIdAsc(doctor.id!!).firstOrNull()

            val locationLabel = locationRef?.clinic?.takeIf { it.isNotBlank() }
                ?: locationRef?.label
                ?: (doctor.clinic ?: "Clinic")

            val appt = Appointment(
                doctor = doctor,
                patient = plan.patient,
                bookedByUser = bookedBy,
                startAt = startInstant,
                endAt = endInstant,
                location = locationLabel,
                locationRef = locationRef,
                reason = slot.notes?.trim()?.takeIf { it.isNotEmpty() }
                    ?: plan.title?.let { "Treatment plan: $it" }
                    ?: "Treatment plan",
                status = Appointment.Status.CONFIRMED,
            )
            val savedAppt = appts.save(appt)

            slot.lineId?.let { lineId ->
                val line = linesRepo.findById(lineId).orElseThrow {
                    ResponseStatusException(HttpStatus.NOT_FOUND, "Line $lineId not found")
                }
                if (line.plan.id != planId) {
                    throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Line does not belong to this plan")
                }
                if (line.isSettlement()) return@let
                line.linkedAppointment = savedAppt
                linesRepo.save(line)
                savedAppt.linkedTreatmentPlanLine = line
                appts.save(savedAppt)
            } ?: run {
                // Visits booked without a service line still belong to this plan.
                var order =
                    linesRepo.findByPlan_IdOrderBySortOrderAscIdAsc(planId).maxOfOrNull { it.sortOrder }
                        ?: -1
                order += 1
                val placeholder =
                    linesRepo.save(
                        TreatmentPlanLine(
                            plan = plan,
                            title =
                                slot.notes?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: plan.title?.let { "Visit: $it" }
                                    ?: "Scheduled visit",
                            quantity = 1,
                            unitPriceMinor = 0,
                            discountMinor = 0,
                            currency = "UZS",
                            sortOrder = order,
                            linkedAppointment = savedAppt,
                            status = TreatmentPlanLine.LineStatus.PLANNED,
                        ),
                    )
                savedAppt.linkedTreatmentPlanLine = placeholder
                appts.save(savedAppt)
            }

            // Ensure the slot's doctor is part of the plan's doctor set so the
            // plan-list UI surfaces every collaborator involved.
            if (plan.attendingDoctors.none { it.id == doctor.id }) {
                plan.attendingDoctors.add(doctor)
            }
        }
    }

    @PostMapping("/{planId}/payments")
    @io.swagger.v3.oas.annotations.Parameter(
        name = "Idempotency-Key",
        `in` = io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER,
        required = false,
        description = "Optional, 8-128 of [A-Za-z0-9_-] (a UUID). The first 2xx answer for the key is replayed for 24 h " +
            "(header Idempotent-Replayed: true); another path or body with the same key is 409 IDEMPOTENCY_KEY_REUSED, " +
            "a key still running is 409 IDEMPOTENCY_IN_PROGRESS, a malformed key is 400 IDEMPOTENCY_KEY_INVALID.",
    )
    @Transactional
    fun recordPayment(
        @AuthenticationPrincipal principal: Any,
        @PathVariable planId: Long,
        @RequestBody @Valid body: PaymentReq,
    ): TreatmentPlanSummaryDto {
        val plan = plans.findById(planId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found")
        }
        clinicAccess.assertPrincipalMayAccessClinic(principal, plan.clinic.id!!)
        clinicAccess.assertPatientVisible(principal, plan.patient.id!!)
        // Same access rule as always (no finance check, C4); the recorder repeats it under the plan lock.
        deskPayments.record(
            DeskPaymentCommand(
                principal = principal,
                access = DeskPaymentAccess.PLAN_ROUTE,
                planId = planId,
                amountMinor = body.amountMinor,
                currency = body.currency,
                method = body.method,
                memo = body.memo,
                allowOverpayment = body.allowOverpayment,
            ),
        )
        plan.updatedAt = OffsetDateTime.now()
        plans.save(plan)
        val refreshedPlan = plans.findById(planId).orElseThrow()
        val owed = refreshedPlan.remainingAmountMinor
        if (owed > 0) {
            notifyPatient(
                plan,
                Notification.Type.TREATMENT_PLAN_PAYMENT_REMINDER,
                "Payment pending",
                "You have an outstanding balance on your treatment plan. You can pay online in the app.",
                afterCommit = true,
            )
        }
        return toSummary(plan)
    }
}
