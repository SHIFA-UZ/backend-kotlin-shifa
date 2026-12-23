package com.shifa.clinics.application

import com.shifa.auth.application.Users
import com.shifa.auth.domain.User
import com.shifa.clinics.domain.Clinic
import com.shifa.clinics.domain.ClinicPaymentReceipt
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.clinics.infrastructure.ClinicPaymentReceiptRepository
import com.shifa.clinics.infrastructure.TreatmentPlanPaymentRepository
import com.shifa.patients.domain.PatientProfile
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.util.Optional

/** BE-W8: the database half of a receipt, without a database. Bytes round trip and second upload are in BE-W4 / BE-W13. */
class PaymentReceiptRecordServiceTest {

    private val clinic = Clinic(id = 3L, name = "Clinic")
    private val otherClinic = Clinic(id = 4L, name = "Other")
    private val actor = User(id = 5L, passwordHash = "x")
    private val patient = PatientProfile(id = 77L, fullName = "Patient")
    private val principal = "principal"

    private fun payment(id: Long = 100L, of: Clinic = clinic, online: Long? = null) = TreatmentPlanPayment(
        id = id, plan = TreatmentPlan(id = 1L, clinic = of, patient = patient), amountMinor = 100_000, method = TreatmentPlanPayment.PaymentMethod.CASH,
        onlinePaymentId = online, paymentNumber = 12L,
    )

    private var stored: TreatmentPlanPayment? = payment()
    private val numbersAsked = mutableListOf<Long>()
    private val savedRows = mutableListOf<ClinicPaymentReceipt>()
    private val audits = mutableListOf<List<Any?>>()

    private val clinicAccess = mock(ClinicAccessService::class.java)
    private val financeAccess = mock(ClinicFinanceAccessService::class.java)
    private val users = mock(Users::class.java) { inv -> if (inv.method.name == "findById") Optional.of(actor) else RETURNS_DEFAULTS.answer(inv) }
    private val actorNames = mock(ClinicActorNames::class.java) { inv -> if (inv.method.name == "displayName") "Desk Person" else RETURNS_DEFAULTS.answer(inv) }
    private val paymentsRepo = mock(TreatmentPlanPaymentRepository::class.java) { inv ->
        when (inv.method.name) {
            "findByPaymentNumber" -> stored.also { numbersAsked += inv.arguments[0] as Long }
            "findById" -> Optional.ofNullable(stored)
            else -> RETURNS_DEFAULTS.answer(inv)
        }
    }
    private val receiptsRepo = mock(ClinicPaymentReceiptRepository::class.java) { inv ->
        when (inv.method.name) {
            "save" -> (inv.arguments[0] as ClinicPaymentReceipt).let { row ->
                ClinicPaymentReceipt(900L + savedRows.size, row.payment, row.filePath, row.contentType, row.sizeBytes, row.uploadedByUser)
                    .also { savedRows += it }
            }
            "existsByPayment_IdAndFilePath" -> savedRows.any { it.payment.id == inv.arguments[0] && it.filePath == inv.arguments[1] }
            else -> RETURNS_DEFAULTS.answer(inv)
        }
    }
    private val receiptRows = mock(PaymentReceiptRows::class.java) { inv ->
        if (inv.method.name != "latest" || inv.arguments[0] !is Long) return@mock RETURNS_DEFAULTS.answer(inv)
        savedRows.lastOrNull()?.let {
            StoredReceipt(ReceiptInfo(it.id, it.payment.id, "receipt-PAY-12.pdf", it.contentType, it.sizeBytes, it.uploadedAt), it.filePath)
        }
    }
    private val audit = mock(ClinicFinanceAuditService::class.java) { inv ->
        if (inv.method.name == "record") audits += inv.arguments.toList()
        RETURNS_DEFAULTS.answer(inv)
    }

    private val service = PaymentReceiptRecordService(clinicAccess, financeAccess, users, actorNames, paymentsRepo, receiptsRepo, receiptRows, audit)

    private fun status(block: () -> Unit) = assertThrows<ResponseStatusException>(block).statusCode.value()

    @Test
    fun `PAY-12, pay-12, 12 and #PAY-12 name the same payment`() {
        listOf("PAY-12", "pay-12", "12", "#PAY-12", " PAY-12 ").forEach {
            assertEquals(ReceiptTarget(100L, 12L, "Desk Person"), service.resolve(principal, 3L, it))
        }
        assertEquals(List(5) { 12L }, numbersAsked)
    }

    @Test
    fun `a reference that is no number is not found`() {
        listOf("PAY-abc", "PAY-", "", "12a", "#12").forEach { assertEquals(404, status { service.resolve(principal, 3L, it) }) }
        assertTrue(numbersAsked.isEmpty())
    }

    @Test
    fun `a payment of another clinic is not found`() {
        stored = payment(of = otherClinic)
        assertEquals(404, status { service.resolve(principal, 3L, "PAY-12") })
    }

    @Test
    fun `a mirror row takes no receipt`() {
        stored = payment(online = 55L)
        assertEquals(404, status { service.resolve(principal, 3L, "PAY-12") })
    }

    @Test
    fun `a doctor may not attach or read`() {
        doThrow(forbidden()).`when`(financeAccess).assertCanConfirmPayments(principal, 3L)
        assertEquals(403, status { service.resolve(principal, 3L, "PAY-12") })
        assertEquals(403, status { service.attach(principal, target(), 3L, "clinic-receipts/3/k.pdf", "application/pdf", 10) })
        assertTrue(numbersAsked.isEmpty())
        assertTrue(mockingDetails(paymentsRepo).invocations.isEmpty())
        assertTrue(savedRows.isEmpty())
        assertTrue(audits.isEmpty())
    }

    @Test
    fun `a non-member may not attach or read`() {
        doThrow(ResponseStatusException(HttpStatus.FORBIDDEN)).`when`(clinicAccess).assertPrincipalMayAccessClinic(principal, 3L)
        assertEquals(403, status { service.resolve(principal, 3L, "PAY-12") })
        assertEquals(403, status { service.attach(principal, target(), 3L, "clinic-receipts/3/k.pdf", "application/pdf", 10) })
        assertTrue(mockingDetails(financeAccess).invocations.isEmpty())
        assertTrue(mockingDetails(paymentsRepo).invocations.isEmpty())
        assertTrue(savedRows.isEmpty())
    }

    @Test
    fun `a file is unrecorded only when no row of the payment names it`() {
        assertTrue(service.fileUnrecorded(100L, "clinic-receipts/3/first.pdf"))
        service.attach(principal, target(), 3L, "clinic-receipts/3/first.pdf", "application/pdf", 10)
        service.attach(principal, target(), 3L, "clinic-receipts/3/second.pdf", "application/pdf", 10)
        assertTrue(!service.fileUnrecorded(100L, "clinic-receipts/3/first.pdf"))
        assertTrue(!service.fileUnrecorded(100L, "clinic-receipts/3/second.pdf"))
        assertTrue(service.fileUnrecorded(100L, "clinic-receipts/3/other.pdf"))
        assertTrue(service.fileUnrecorded(101L, "clinic-receipts/3/first.pdf"))
    }

    @Test
    fun `attach writes one row and one audit row`() {
        val info = service.attach(principal, target(), 3L, "clinic-receipts/3/receipt-k.pdf", "application/pdf", 2048)

        val row = savedRows.single()
        assertEquals("clinic-receipts/3/receipt-k.pdf", row.filePath)
        assertEquals("application/pdf", row.contentType)
        assertEquals(2048L, row.sizeBytes)
        assertEquals(actor, row.uploadedByUser)
        assertEquals(100L, row.payment.id)
        assertEquals(
            listOf(
                3L, 5L, "RECEIPT_UPLOADED", "TREATMENT_PLAN_PAYMENT", 100L,
                mapOf("paymentNumber" to 12L, "receiptId" to 900L, "sizeBytes" to 2048L, "contentType" to "application/pdf"),
            ),
            audits.single(),
        )
        assertEquals(900L, info.receiptId)
        assertEquals("receipt-PAY-12.pdf", info.fileName)
    }

    @Test
    fun `attach checks the payment again`() {
        stored = payment(online = 55L)
        assertEquals(404, status { service.attach(principal, target(), 3L, "clinic-receipts/3/k.pdf", "application/pdf", 10) })
        assertTrue(savedRows.isEmpty())
        assertTrue(audits.isEmpty())
    }

    @Test
    fun `attach creates no patient document`() {
        val types = PaymentReceiptRecordService::class.java.constructors.single().parameterTypes
        assertTrue(types.none { it.packageName.startsWith("com.shifa.documents") }, types.joinToString())
    }

    private fun target() = ReceiptTarget(100L, 12L, "Desk Person")

    private fun forbidden() = CodedStatusException(HttpStatus.FORBIDDEN, "Your clinic role cannot confirm payments", ErrorCode.FORBIDDEN)
}
