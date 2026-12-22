package com.shifa.clinics.application

import com.shifa.auth.domain.User
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.clinics.infrastructure.TreatmentPlanLineRepository
import com.shifa.clinics.infrastructure.TreatmentPlanRepository
import com.shifa.doctors.domain.DoctorProfile
import com.shifa.patients.domain.PatientProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails

/** `VisitChargeService.visitPlanFor`: one VISIT plan per patient, clinic and currency (second review, findings 4, 5, 7). */
class VisitPlanSelectionTest {

    private val clinic = Clinic(id = 1L, name = "Clinic")
    private val patient = PatientProfile(id = 2L, fullName = "P")
    private val doctor = DoctorProfile(id = 3L, user = User(id = 4L, passwordHash = "x"), firstName = "D", lastName = "D")

    // What the repositories and the finance service answer; the tests set these.
    private var candidates = listOf<TreatmentPlan>()
    private var linkedLines = listOf<TreatmentPlanLine>()
    private val currencies = mutableMapOf<Long, String?>()

    private val plans = mock(TreatmentPlanRepository::class.java) { inv ->
        when (inv.method.name) {
            "findActiveVisitPlansForPatient" -> candidates
            "save" -> inv.arguments[0]
            else -> RETURNS_DEFAULTS.answer(inv)
        }
    }
    private val linesRepo = mock(TreatmentPlanLineRepository::class.java) { inv ->
        if (inv.method.name == "findByLinkedAppointment_Id") linkedLines else RETURNS_DEFAULTS.answer(inv)
    }
    private val financeService = mock(TreatmentPlanFinanceService::class.java) { inv ->
        if (inv.method.name == "planCurrency") currencies[inv.arguments[0] as Long] else RETURNS_DEFAULTS.answer(inv)
    }
    private val service = VisitChargeService(
        mock(com.shifa.appointments.application.Appointments::class.java), plans, linesRepo,
        mock(com.shifa.clinics.infrastructure.TreatmentPlanCatalogItemRepository::class.java),
        mock(com.shifa.clinics.infrastructure.ClinicRepository::class.java),
        mock(com.shifa.doctors.application.DoctorProfiles::class.java),
        mock(ClinicAccessService::class.java), financeService, mock(tools.jackson.databind.ObjectMapper::class.java),
    )

    private fun plan(
        id: Long,
        currency: String?,
        status: TreatmentPlan.Status = TreatmentPlan.Status.ACTIVE,
        kind: TreatmentPlan.PlanKind = TreatmentPlan.PlanKind.VISIT,
        planClinic: Clinic = clinic,
    ) = TreatmentPlan(id = id, clinic = planClinic, patient = patient, status = status, planKind = kind).also { currencies[id] = currency }

    private fun lineIn(plan: TreatmentPlan) = TreatmentPlanLine(plan = plan, title = "Charge", unitPriceMinor = 100)

    private fun choose(currency: String = "UZS", appointmentId: Long? = null, forSettlement: Boolean = false) =
        service.visitPlanFor(clinic, patient, doctor, currency, appointmentId, forSettlement)

    private fun saves() = mockingDetails(plans).invocations.count { it.method.name == "save" }

    @Test
    fun `the newest fitting visit plan is used`() {
        candidates = listOf(plan(10, "UZS"), plan(9, "UZS"))
        assertSame(candidates[0], choose())
        assertEquals(0, saves())
    }

    @Test
    fun `a new visit plan is made when there is none`() {
        val made = choose()
        assertEquals(1, saves())
        assertEquals("Visit charges", made.title)
        assertEquals(TreatmentPlan.PlanKind.VISIT, made.planKind)
        assertEquals(TreatmentPlan.Status.ACTIVE, made.status)
        assertSame(doctor, made.attendingDoctor)
        assertSame(clinic, made.clinic)
        assertSame(patient, made.patient)
    }

    @Test
    fun `with one currency the choice is today's`() {
        candidates = listOf(plan(10, "UZS"), plan(9, "UZS"), plan(8, null))
        assertSame(candidates[0], choose("UZS"))
        assertSame(candidates[0], choose("UZS", appointmentId = 77L)) // as both callers ask: the visit has no charges yet
    }

    @Test
    fun `a plan in another currency is passed over and a new one is made`() {
        candidates = listOf(plan(10, "USD"))
        val made = choose("UZS")
        assertEquals(1, saves())
        assertEquals(0L, made.id)
    }

    @Test
    fun `an empty plan fits every currency`() {
        candidates = listOf(plan(10, null))
        assertSame(candidates[0], choose("EUR"))
    }

    @Test
    fun `an older plan in the right currency is reused`() {
        candidates = listOf(plan(10, "USD"), plan(9, "UZS"))
        assertSame(candidates[1], choose(" uzs "))
        assertEquals(0, saves())
    }

    @Test
    fun `the plan that holds the visit's charges wins`() {
        val older = plan(9, "UZS")
        candidates = listOf(plan(10, "UZS"), older)
        linkedLines = listOf(lineIn(older), lineIn(older))
        assertSame(older, choose(appointmentId = 77L))
    }

    @Test
    fun `charges in a treatment plan or another clinic do not count`() {
        candidates = listOf(plan(10, "UZS"))
        linkedLines = listOf(
            lineIn(plan(5, "UZS", kind = TreatmentPlan.PlanKind.COMPREHENSIVE)),
            lineIn(plan(6, "UZS", planClinic = Clinic(id = 99L, name = "Other"))),
            lineIn(plan(7, "UZS", status = TreatmentPlan.Status.CANCELLED)),
        )
        assertSame(candidates[0], choose(appointmentId = 77L))
    }

    @Test
    fun `a settlement skips draft and on-hold plans`() {
        candidates = listOf(plan(10, "UZS", status = TreatmentPlan.Status.DRAFT), plan(9, "UZS", status = TreatmentPlan.Status.ON_HOLD))
        val made = choose(forSettlement = true)
        assertEquals(1, saves())
        assertEquals(TreatmentPlan.Status.ACTIVE, made.status)
        assertSame(candidates[0], choose(forSettlement = false))
    }
}
