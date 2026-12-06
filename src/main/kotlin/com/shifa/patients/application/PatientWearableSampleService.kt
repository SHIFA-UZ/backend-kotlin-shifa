package com.shifa.patients.application

import com.shifa.patients.api.dto.WearableSampleRequest
import com.shifa.patients.api.dto.WearableSampleSyncResponse
import com.shifa.patients.domain.WearableSampleDraft
import com.shifa.patients.domain.WearableSampleSource
import com.shifa.patients.infrastructure.PatientWearableSampleStore
import com.shifa.shared.security.PatientPrincipal
import java.math.BigDecimal
import java.math.RoundingMode
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
class PatientWearableSampleService(
    private val currentPatient: CurrentPatientResolver,
    private val samples: PatientWearableSampleStore,
) {

    @Transactional
    fun store(principal: PatientPrincipal, requests: List<WearableSampleRequest>): WearableSampleSyncResponse {
        require(requests.size <= WearableSampleRequest.MAX_BATCH) {
            "At most ${WearableSampleRequest.MAX_BATCH} samples per request"
        }
        val patientId = currentPatient.resolve(principal).id
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Patient ID not found")
        val drafts = requests.map { it.toDraft() }
        val deduped = LinkedHashMap<SampleKey, WearableSampleDraft>()
        for (draft in drafts) {
            deduped[SampleKey(draft.type.name, draft.startTime, draft.source)] = draft
        }
        val counts = samples.upsertAll(patientId, deduped.values.toList())
        return WearableSampleSyncResponse(
            received = requests.size,
            inserted = counts.inserted,
            updated = counts.updated,
        )
    }

    private fun WearableSampleRequest.toDraft(): WearableSampleDraft {
        val start = requireNotNull(startTime) { "startTime is required" }
        val end = requireNotNull(endTime) { "endTime is required" }
        require(!end.isBefore(start)) { "endTime must not be before startTime" }
        val amount = requireNotNull(value) { "value is required" }.setScale(4, RoundingMode.HALF_UP)
        require(amount.signum() >= 0) { "value must not be negative" }
        require(amount.precision() - amount.scale() <= 10) { "value is too large" }
        val unitText = unit?.trim().orEmpty()
        require(unitText.isNotEmpty()) { "unit is required" }
        require(unitText.length <= 32) { "unit is too long" }
        return WearableSampleDraft(
            type = requireNotNull(type) { "type is required" },
            value = amount,
            unit = unitText,
            startTime = start,
            endTime = end,
            source = WearableSampleSource.fromWire(requireNotNull(source) { "source is required" }),
        )
    }

    private data class SampleKey(val type: String, val startTime: java.time.Instant, val source: WearableSampleSource)
}
