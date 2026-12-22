// src/main/kotlin/com/shifa/appointments/api/CalendarController.kt
package com.shifa.appointments.api

import com.shifa.appointments.api.dto.EntryDto
import com.shifa.appointments.application.AppointmentPaymentFacts
import com.shifa.appointments.application.PaymentFacts
import com.shifa.appointments.domain.Appointment
import com.shifa.appointments.application.ScheduleValidityService
import com.shifa.clinics.application.ClinicAccessService
import com.shifa.patients.application.PatientProfileMapper
import com.shifa.shared.security.DoctorPrincipal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException


@RestController
@RequestMapping("/api/calendar")
class CalendarController(
    private val rulesRepo: com.shifa.appointments.application.WeeklyScheduleRules,
    private val dateSpecificRulesRepo: com.shifa.appointments.application.DateSpecificScheduleRules,
    private val appts: com.shifa.appointments.application.Appointments,
    private val blocksRepo: com.shifa.appointments.application.ScheduleBlocks,
    private val doctors: com.shifa.doctors.application.DoctorProfiles,
    private val profileMapper: PatientProfileMapper,
    private val scheduleValidityService: ScheduleValidityService,
    private val clinicAccess: ClinicAccessService,
    private val appointmentBriefingService: com.shifa.ai.application.AppointmentBriefingService,
    private val paymentFacts: AppointmentPaymentFacts,
) {
    private val logger = LoggerFactory.getLogger(CalendarController::class.java)

    // One transaction (one connection) for the day's seven reads. Not read-only: the validity check may move a
    // doctor's legacy validity dates into their own table on first use.
    @GetMapping
    @org.springframework.transaction.annotation.Transactional
    fun byDay(
        @AuthenticationPrincipal principal: Any,
        @RequestParam day: String,
        @RequestParam(required = false) locationId: Long?,
        @RequestParam(required = false) doctorId: Long?
    ): List<EntryDto> {

        clinicAccess.assertPracticeActor(principal)
        val targetDoctorId = doctorId ?: when (principal) {
            is DoctorPrincipal -> principal.profile.id
            else -> throw ResponseStatusException(HttpStatus.BAD_REQUEST, "doctorId is required")
        }
        clinicAccess.assertCanViewDoctorCalendar(principal, targetDoctorId)

        val doctor = doctors.findById(targetDoctorId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Doctor not found")
        }
        val doctorIdResolved = doctor.id!!
        // Defensive check: Ensure doctor ID is valid (should never be <= 0 for a real doctor)
        if (doctorIdResolved <= 0) {
            logger.error("Invalid doctor ID: $doctorIdResolved for user ${doctor.user.id}. Returning empty calendar.")
            return emptyList()
        }

        logger.debug("Calendar request: doctorId=$doctorIdResolved, day=$day")
        
        val localDate = LocalDate.parse(day)
        val weekday = localDate.dayOfWeek.value
        val zone = ZoneId.of(doctor.timeZone)

        val dayStart = localDate.atStartOfDay(zone).toInstant()
        val dayEnd = localDate.plusDays(1).atStartOfDay(zone).toInstant()

        // ---------- FREE SLOTS ----------
        // Calendar validity: date must fall within at least one validity period (multiple periods supported).
        val dateOutsideValidity = !scheduleValidityService.isDateWithinAnyPeriod(doctor, localDate)

        data class FreeSlot(
            val start: Instant,
            val end: Instant,
            val dto: EntryDto
        )

        // Maximum slots per day to prevent memory explosion
        // If slotMinutes is 1 minute and schedule is 24 hours, that's 1440 slots!
        // We limit to 200 slots per day (reasonable for a doctor's schedule)
        val MAX_SLOTS_PER_DAY = 200
        
        // Use a Set to track slot start times and prevent duplicates from overlapping rules
        val slotStarts = mutableSetOf<Instant>()
        
        // Helper data class to unify weekly and date-specific rules (carries location too).
        data class ScheduleRuleForDay(
            val startTime: LocalTime,
            val endTime: LocalTime,
            val slotMinutes: Int,
            val locationId: Long?,
            val locationLabel: String?
        )
        
        val freeSlots = buildList {
            // Extension is additive: combine weekly rules (for this weekday) and
            // date-specific rules (for this date). Optionally filter to one location.
            // The validity periods bound the weekly template only: extra hours added for a date outside them still
            // count (the user's report, 2026-11-11: such hours never showed on the calendar).
            val weeklyForDay = rulesRepo.findByDoctorId(doctor.id)
                .filter { !dateOutsideValidity && it.weekday == weekday }
                .filter { locationId == null || it.location?.id == locationId }
                .map { rule ->
                    ScheduleRuleForDay(
                        startTime = rule.startTime,
                        endTime = rule.endTime,
                        slotMinutes = rule.slotMinutes,
                        locationId = rule.location?.id,
                        locationLabel = rule.location?.label
                    )
                }
            val dateSpecificRules = dateSpecificRulesRepo.findByDoctorIdAndDate(doctor.id, localDate)
            val dateSpecificForDay = dateSpecificRules
                .filter { locationId == null || it.location?.id == locationId }
                .map { rule ->
                    ScheduleRuleForDay(
                        startTime = rule.startTime,
                        endTime = rule.endTime,
                        slotMinutes = rule.slotMinutes,
                        locationId = rule.location?.id,
                        locationLabel = rule.location?.label
                    )
                }
            val rulesForDay = (weeklyForDay + dateSpecificForDay)
            
            // Sort rules by start time to process them in order
            val sortedRules = rulesForDay.sortedBy { it.startTime }
            
            var totalSlots = 0
            for (r in sortedRules) {
                // Validate slotMinutes to prevent extremely small slots (minimum 5 minutes)
                val step = maxOf(r.slotMinutes.toLong(), 5)
                
                // Calculate how many slots this rule would generate
                val durationMinutes = java.time.Duration.between(r.startTime, r.endTime).toMinutes()
                val slotsForThisRule = (durationMinutes / step).toInt()
                
                // Skip if this would exceed the limit
                if (totalSlots + slotsForThisRule > MAX_SLOTS_PER_DAY) {
                    // Generate only remaining slots up to limit
                    val remainingSlots = MAX_SLOTS_PER_DAY - totalSlots
                    if (remainingSlots <= 0) break
                    
                    var t = r.startTime
                    var generated = 0
                    while (com.shifa.appointments.domain.slotEnd(t, step, r.endTime) != null && generated < remainingSlots) {
                        val e = t.plusMinutes(step)
                        val startLdt = LocalDateTime.of(localDate, t)
                        val endLdt = LocalDateTime.of(localDate, e)
                        val startInstant = startLdt.atZone(zone).toInstant()
                        
                        // Skip if this slot overlaps with a previously generated slot
                        if (slotStarts.add(startInstant)) {
                            add(
                                FreeSlot(
                                    start = startInstant,
                                    end = endLdt.atZone(zone).toInstant(),
                                    dto = EntryDto(
                                        type = "FREE_SLOT",
                                        startAt = startInstant.toString(),
                                        endAt = endLdt.atZone(zone).toInstant().toString(),
                                        locationId = r.locationId,
                                        locationLabel = r.locationLabel
                                    )
                                )
                            )
                            generated++
                            totalSlots++
                        }
                        t = e
                    }
                    break
                }
                
                // Generate all slots for this rule
                var t = r.startTime
                while (com.shifa.appointments.domain.slotEnd(t, step, r.endTime) != null) {
                    val e = t.plusMinutes(step)
                    val startLdt = LocalDateTime.of(localDate, t)
                    val endLdt = LocalDateTime.of(localDate, e)
                    val startInstant = startLdt.atZone(zone).toInstant()
                    
                    // Skip if this slot overlaps with a previously generated slot (from another rule)
                    if (slotStarts.add(startInstant)) {
                        add(
                            FreeSlot(
                                start = startInstant,
                                end = endLdt.atZone(zone).toInstant(),
                                dto = EntryDto(
                                    type = "FREE_SLOT",
                                    startAt = startInstant.toString(),
                                    endAt = endLdt.atZone(zone).toInstant().toString(),
                                    locationId = r.locationId,
                                    locationLabel = r.locationLabel
                                )
                            )
                        )
                        totalSlots++
                    }
                    t = e
                }
            }
        }

        // ---------- APPOINTMENTS ----------
        // CRITICAL: Only return appointments that belong to this specific doctor
        // Add defensive filtering to ensure no cross-doctor data leakage
        val filteredAppts = appts
            .findOverlapping(doctorIdResolved, dayStart, dayEnd)
            .filter { appointment ->
                // Defensive check: Ensure appointment belongs to this doctor
                val belongsToDoctor = appointment.doctor.id == doctorIdResolved
                if (!belongsToDoctor) {
                    logger.error(
                        "SECURITY: Appointment ${appointment.id} belongs to doctor ${appointment.doctor.id} " +
                            "but was returned for doctor $doctorIdResolved. Filtering out."
                    )
                }
                // Additional check: Ensure status is valid (not CANCELLED)
                val isValidStatus = !appointment.releasesSlot()
                if (!isValidStatus) {
                    logger.warn("Appointment ${appointment.id} has status ${appointment.status}, filtering out")
                }
                val matchesLocation = when {
                    locationId == null -> true
                    // Include video appointments (no locationRef) when filtering by a physical location? No: keep strict.
                    else -> appointment.locationRef?.id == locationId
                }
                belongsToDoctor && isValidStatus && matchesLocation
            }
        val briefingSummaries = appointmentBriefingService.summariesForAppointments(
            filteredAppts.map { it.id }
        )
        val factsById = paymentFacts.factsFor(filteredAppts, principal)
        val apptsForDay = filteredAppts
            .map { ap ->
                val (briefStatus, attachmentCount) = briefingSummaries[ap.id] ?: (null to 0)
                FreeSlot(
                    start = ap.startAt,
                    end = ap.endAt,
                    dto = EntryDto(
                        type = "APPOINTMENT",
                        startAt = ap.startAt.toString(),
                        endAt = ap.endAt.toString(),
                        appointmentId = ap.id,
                        patientId = ap.patient?.id,
                        patientName = ap.patient?.fullName,
                        patientPhotoUrl = profileMapper.normalizePhotoUrl(ap.patient?.photoUrl, ap.patient?.id),
                        location = ap.location,
                        reason = ap.reason,
                        status = ap.status.name,
                        paymentStatus = ap.paymentStatus.name,
                        signatureRequested = ap.signatureRequested,
                        patientSignedAt = ap.patientSignedAt?.toString(),
                        locationId = ap.locationRef?.id,
                        locationLabel = ap.locationRef?.label,
                        briefingStatus = briefStatus,
                        attachmentCount = attachmentCount,
                        isVideo = ap.isVideoConsultation,
                        refundRequired = ap.refundRequired,
                    ).withPayment(ap, factsById[ap.id])
                )
            }
        
        logger.debug("Found ${apptsForDay.size} appointments for doctor $doctorIdResolved on $day")

        fun overlaps(a: Instant, b: Instant, c: Instant, d: Instant) =
            a < d && c < b

        // Optimize filtering: sort appointments by start time for faster lookup
        val sortedAppts = apptsForDay.sortedBy { it.start }
        
        // Use binary search-like approach for better performance
        val blocksForDay = blocksRepo.findOverlapping(doctorIdResolved, dayStart, dayEnd)

        val filteredFreeSlots = freeSlots.filter { fs ->
            sortedAppts.none { ap -> overlaps(fs.start, fs.end, ap.start, ap.end) } &&
                blocksForDay.none { block -> overlaps(fs.start, fs.end, block.startAt, block.endAt) }
        }

        val blockedEntries = blocksForDay.map { block ->
            val clippedStart = if (block.startAt.isBefore(dayStart)) dayStart else block.startAt
            val clippedEnd = if (block.endAt.isAfter(dayEnd)) dayEnd else block.endAt
            EntryDto(
                type = "BLOCKED",
                startAt = clippedStart.toString(),
                endAt = clippedEnd.toString(),
                blockId = block.id,
                blockReason = block.reason
            )
        }

        val result = (apptsForDay.map { it.dto } + blockedEntries + filteredFreeSlots.map { it.dto })
            .sortedBy { Instant.parse(it.startAt) }
        
        logger.debug("Returning ${result.size} entries (${apptsForDay.size} appointments, ${blockedEntries.size} blocks, ${filteredFreeSlots.size} free slots) for doctor $doctorIdResolved on $day")
        
        return result
    }

    private fun EntryDto.withPayment(ap: Appointment, facts: PaymentFacts?) = copy(
        paymentType = ap.paymentType?.name,
        serviceId = ap.serviceId,
        serviceTitle = ap.serviceTitle,
        paymentAmountMinor = ap.paymentAmountMinor,
        paymentCurrency = ap.paymentCurrency,
        clinicId = facts?.clinicId,
        paymentChannel = facts?.paymentChannel,
        paymentRef = facts?.paymentRef,
        paymentNumber = facts?.paymentNumber,
        paidAt = facts?.paidAt?.toString(),
        paymentNotCollected = facts?.paymentNotCollected == true,
        canConfirmPayment = facts?.canConfirmPayment == true,
    )
}
