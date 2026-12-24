package com.shifa.clinics.application

import com.shifa.clinics.api.dto.ClinicPaymentReceiptUploadResponse
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockMultipartFile
import org.springframework.web.server.ResponseStatusException
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** BE-W8: the file half of a receipt; the record service and the receipts door are mocked. */
class PaymentReceiptUploadServiceTest {

    private val principal = "principal"
    private val target = ReceiptTarget(paymentId = 100L, paymentNumber = 12L, actorName = "Desk Person")
    private val uploadedAt = OffsetDateTime.of(2026, 12, 22, 10, 0, 0, 0, ZoneOffset.UTC)

    private val calls = mutableListOf<String>()
    private var attachArgs: List<Any?>? = null
    private var resolveError: RuntimeException? = null
    private var attachError: RuntimeException? = null
    private var opened: Pair<ReceiptInfo, org.springframework.core.io.Resource>? = null
    private val discarded = mutableListOf<String>()
    private var unrecorded: () -> Boolean = { true }

    private val records = mock(PaymentReceiptRecordService::class.java) { inv ->
        when (inv.method.name) {
            "resolve" -> { calls += "resolve"; resolveError?.let { throw it }; target }
            "fileUnrecorded" -> unrecorded()
            "attach" -> {
                calls += "attach"
                attachArgs = inv.arguments.toList()
                attachError?.let { throw it }
                val key = inv.arguments[3] as String
                ReceiptInfo(900L, 100L, "receipt-PAY-12.${key.substringAfterLast('.')}", inv.arguments[4] as String, inv.arguments[5] as Long, uploadedAt)
            }
            else -> RETURNS_DEFAULTS.answer(inv)
        }
    }
    private val receipts = mock(PaymentReceipts::class.java) { inv ->
        when (inv.method.name) {
            "storeFile" -> { calls += "storeFile"; "clinic-receipts/3/receipt-random.${inv.arguments[2]}" }
            "discardFile" -> { discarded += inv.arguments[0] as String; null }
            "open" -> { calls += "open:${inv.arguments[0]}"; opened }
            else -> RETURNS_DEFAULTS.answer(inv)
        }
    }

    private val service = PaymentReceiptUploadService(records, receipts)

    private val pdf = "%PDF-1.7\n".toByteArray()
    private val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)

    private fun file(name: String?, bytes: ByteArray, type: String? = "application/octet-stream") = MockMultipartFile("file", name, type, bytes)

    private fun upload(f: MockMultipartFile) = service.upload(principal, 3L, "PAY-12", f)

    private fun refusal(f: MockMultipartFile): Any? {
        val e = assertThrows<CodedStatusException> { upload(f) }
        assertEquals(HttpStatus.BAD_REQUEST, e.statusCode)
        assertEquals(ErrorCode.RECEIPT_FILE_INVALID, e.code)
        assertTrue("storeFile" !in calls)
        return e.extra["reason"]
    }

    @Test
    fun `a pdf is stored, then recorded`() {
        val result = upload(file("scan of patient.pdf", pdf))

        assertEquals(listOf("resolve", "storeFile", "attach"), calls)
        assertEquals(listOf(principal, target, 3L, "clinic-receipts/3/receipt-random.pdf", "application/pdf", pdf.size.toLong()), attachArgs)
        assertEquals("receipt-PAY-12.pdf", result.receipt.fileName)
        assertEquals("PAY-12", result.paymentRef)
        assertEquals("Desk Person", result.uploadedByName)
    }

    @Test
    fun `the answer never contains a storage path or link`() {
        val json = jacksonObjectMapper().writeValueAsString(ClinicPaymentReceiptUploadResponse.of(upload(file("a.pdf", pdf))))
        listOf("url", "path", "key", "filePath", "clinic-receipts", "receipt-random").forEach {
            assertTrue(!json.contains(it, ignoreCase = true), "$it in $json")
        }
        assertTrue(json.contains("\"uploadedAt\":\"2026-12-22T10:00:00Z\""), json)
    }

    @Test
    fun `jpg and png are accepted`() {
        assertEquals("image/jpeg", upload(file("a.jpg", jpg)).receipt.contentType)
        assertEquals("image/jpeg", upload(file("a.JPEG", jpg)).receipt.contentType)
        assertEquals("image/png", upload(file("a.png", png)).receipt.contentType)
    }

    @Test
    fun `a renamed file is refused`() {
        assertEquals("TYPE", refusal(file("invoice.pdf", "MZ\u0090\u0000".toByteArray())))
        assertEquals("TYPE", refusal(file("a.png", jpg)))
    }

    @Test
    fun `heic, docx and files without extension are refused`() {
        assertEquals("TYPE", refusal(file("a.heic", jpg)))
        assertEquals("TYPE", refusal(file("a.docx", "PK".toByteArray())))
        assertEquals("TYPE", refusal(file("receipt", pdf)))
        assertEquals("TYPE", refusal(file(null, pdf)))
    }

    @Test
    fun `an empty file and a file over 10 MB are refused`() {
        assertEquals("EMPTY", refusal(file("a.pdf", ByteArray(0))))
        val big = ByteArray((PaymentReceiptUploadService.MAX_BYTES + 1).toInt()).also { pdf.copyInto(it) }
        assertEquals("TOO_LARGE", refusal(file("a.pdf", big)))
    }

    @Test
    fun `the role is checked before the file`() {
        resolveError = ResponseStatusException(HttpStatus.FORBIDDEN)
        assertThrows<ResponseStatusException> { upload(file("a.exe", ByteArray(0))) }
        assertEquals(listOf("resolve"), calls)
        assertTrue(mockingDetails(receipts).invocations.isEmpty())
    }

    @Test
    fun `a failed row write removes the stored file`() {
        attachError = IllegalStateException("insert failed")
        val e = assertThrows<IllegalStateException> { upload(file("a.pdf", pdf)) }
        assertEquals("insert failed", e.message)
        assertEquals(listOf("clinic-receipts/3/receipt-random.pdf"), discarded)
    }

    @Test
    fun `a file whose row may have been written is kept`() {
        attachError = IllegalStateException("commit answer lost")
        unrecorded = { false }
        assertThrows<IllegalStateException> { upload(file("a.pdf", pdf)) }
        unrecorded = { throw IllegalStateException("database down") }
        assertThrows<IllegalStateException> { upload(file("a.pdf", pdf)) }
        assertTrue(discarded.isEmpty())
    }

    @Test
    fun `the client's content type is ignored`() {
        upload(file("a.png", png, type = "application/pdf"))
        assertEquals("image/png", attachArgs?.get(4))
        assertTrue(mockingDetails(receipts).invocations.any { it.method.name == "storeFile" && it.arguments[3] == "image/png" })
    }

    @Test
    fun `download opens the newest receipt of the payment`() {
        val resource = ByteArrayResource(pdf)
        opened = ReceiptInfo(900L, 100L, "receipt-PAY-12.pdf", "application/pdf", pdf.size.toLong(), uploadedAt) to resource
        assertSame(resource, service.download(principal, 3L, "PAY-12").second)
        assertEquals(listOf("resolve", "open:100"), calls)

        opened = null
        assertEquals(HttpStatus.NOT_FOUND, assertThrows<ResponseStatusException> { service.download(principal, 3L, "PAY-12") }.statusCode)
    }

    @Test
    fun `a role taken away between the two steps stops the attach`() {
        attachError = CodedStatusException(HttpStatus.FORBIDDEN, "Your clinic role cannot confirm payments", ErrorCode.FORBIDDEN)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<CodedStatusException> { upload(file("a.pdf", pdf)) }.statusCode)
        assertEquals(listOf("resolve", "storeFile", "attach"), calls)
        assertEquals(listOf("clinic-receipts/3/receipt-random.pdf"), discarded)
    }
}
