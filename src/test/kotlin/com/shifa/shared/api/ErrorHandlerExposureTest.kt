package com.shifa.shared.api


import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.MethodParameter
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

class ErrorHandlerExposureTest {
    private fun handler(expose: Boolean) = ErrorHandler(exposeErrorDetails = expose)

    @Test
    fun `deployed profiles return the exception class only - production body unchanged`() {
        val body = handler(expose = false).handleException(IllegalStateException("select * from users where phone='+998'"))!!.body!!
        assertEquals(500, body["error"])
        assertEquals("Internal server error: IllegalStateException", body["message"])
        assertEquals("IllegalStateException", body["exceptionClass"])
        assertEquals(500, body["status"])
        assertEquals("INTERNAL", body["code"])
    }

    @Test
    fun `request id from the MDC is added when present and the legacy keys stay first`() {
        org.slf4j.MDC.put("requestId", "req-12345678")
        try {
            val notFound = org.springframework.web.servlet.resource.NoResourceFoundException(org.springframework.http.HttpMethod.GET, "/x", "/x")
            val body = handler(expose = false).handleNoResourceFound(notFound).body!!
            assertEquals(listOf("error", "message", "status", "code", "requestId"), body.keys.toList())
            assertEquals("req-12345678", body["requestId"])
            assertEquals("NOT_FOUND", body["code"])
        } finally {
            org.slf4j.MDC.clear()
        }
        assertEquals(
            """{"error":"Session invalid","code":"SESSION_INVALID"}""",
            com.shifa.shared.ErrorBodies.filterJson("Session invalid", com.shifa.shared.ErrorCode.SESSION_INVALID),
        )
    }

    @Test
    fun `local profile exposes the message`() {
        val body = handler(expose = true).handleException(IllegalStateException("boom"))!!.body!!
        assertEquals("boom", body["message"])
        assertEquals("IllegalStateException", body["exceptionClass"])
    }

    @Test
    fun `wrong method, content type and missing part are client errors`() {
        val method = handler(false).handleMethodNotSupported()
        assertEquals(405, method.statusCode.value())
        val type = handler(false).handleMediaTypeNotSupported()
        assertEquals(415, type.statusCode.value())
        val part = handler(false).handleMissingPart(org.springframework.web.multipart.support.MissingServletRequestPartException("file"))
        assertEquals(400, part.statusCode.value())
        assertEquals("Missing required part 'file'", part.body!!["message"])
    }

    @Test
    fun `missing and unconvertible parameters are 400 with the parameter name`() {
        val missing = handler(false).handleMissingParameter(MissingServletRequestParameterException("day", "String"))
        assertEquals(400, missing.statusCode.value())
        assertEquals("Missing required parameter 'day'", missing.body!!["message"])
        assertEquals("VALIDATION", missing.body!!["code"])

        val mismatch = handler(false).handleTypeMismatch(
            MethodArgumentTypeMismatchException("abc", Long::class.java, "id", idParameter(), IllegalArgumentException("abc")),
        )
        assertEquals(400, mismatch.statusCode.value())
        assertEquals("Invalid value for parameter 'id'", mismatch.body!!["message"])
    }

    @org.springframework.web.bind.annotation.RestController
    class UploadController {
        @org.springframework.web.bind.annotation.PostMapping("/upload")
        fun upload(): Nothing = throw org.springframework.web.multipart.MaxUploadSizeExceededException(
            25L * 1024 * 1024, IllegalStateException("The file scan-of-passport.pdf exceeds its maximum permitted size"),
        )
    }

    @Test
    fun `an upload above the limit is 413 without the file name`() {
        val mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(UploadController())
            .setControllerAdvice(handler(false)).build()
        val response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/upload"))
            .andReturn().response
        assertEquals(413, response.status)
        assertTrue(response.contentAsString.contains("\"code\":\"BAD_REQUEST\""), response.contentAsString)
        assertTrue(response.contentAsString.contains("Upload is too large"), response.contentAsString)
        assertFalse(response.contentAsString.contains("passport"), response.contentAsString)
    }

    @Suppress("UNUSED_PARAMETER")
    fun sample(id: String) = Unit

    private fun idParameter() = MethodParameter(ErrorHandlerExposureTest::class.java.getMethod("sample", String::class.java), 0)
}
