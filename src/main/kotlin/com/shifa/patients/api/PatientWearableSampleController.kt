package com.shifa.patients.api

import com.shifa.patients.api.dto.WearableSampleRequest
import com.shifa.patients.api.dto.WearableSampleSyncResponse
import com.shifa.patients.application.PatientWearableSampleService
import com.shifa.shared.security.PatientPrincipal
import jakarta.validation.Valid
import jakarta.validation.constraints.Size
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** The signed-in patient posts wearable samples. The patient routes require role PATIENT. */
@RestController
@RequestMapping("/api/patients/me/wearable-samples")
class PatientWearableSampleController(
    private val samples: PatientWearableSampleService,
) {

    @PostMapping
    fun storeWearableSamples(
        @AuthenticationPrincipal principal: PatientPrincipal,
        @RequestBody @Valid @Size(max = WearableSampleRequest.MAX_BATCH) samples: List<@Valid WearableSampleRequest>,
    ): WearableSampleSyncResponse = this.samples.store(principal, samples)
}
