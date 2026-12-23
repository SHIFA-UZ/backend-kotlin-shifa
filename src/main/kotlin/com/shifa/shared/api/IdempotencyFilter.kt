package com.shifa.shared.api

import com.shifa.shared.ErrorBodies
import com.shifa.shared.ErrorCode
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.userdetails.UserDetails
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.web.context.request.RequestAttributes
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.ContentCachingResponseWrapper
import org.springframework.web.util.UriUtils
import tools.jackson.databind.ObjectMapper
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.Collections
import java.util.Enumeration

/**
 * `Idempotency-Key` on the POSTs that record money (BE-13): the first 2xx answer for a key is stored per account for
 * 24 h and replayed byte for byte to a retry (with `Idempotent-Replayed: true`), so a retry after a timeout never
 * records a payment or a charge twice. Without the header nothing changes. Non-2xx answers are not stored: the retry
 * runs again, unless a read-write transaction committed during the call (the key then stays claimed, and the retry gets
 * 409 `IDEMPOTENCY_IN_PROGRESS` instead of recording the money twice). Same key with another path or body: 409
 * `IDEMPOTENCY_KEY_REUSED`; while the first call still runs: 409 `IDEMPOTENCY_IN_PROGRESS`; a malformed key: 400
 * `IDEMPOTENCY_KEY_INVALID`.
 *
 * Runs after the security chain (order 0 > -100), so only authenticated, authorised calls reach it. A replay skips the
 * controller's clinic and patient checks: it only hands the same account the answer it already got, within 24 h.
 */
class IdempotencyFilter(
    private val store: IdempotencyStore,
    private val objectMapper: ObjectMapper,
) : OncePerRequestFilter() {

    override fun shouldNotFilter(request: HttpServletRequest): Boolean =
        request.method != "POST" || request.getHeader(HEADER) == null || !covers(request.requestURI)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val key = request.getHeader(HEADER).trim()
        val account = (SecurityContextHolder.getContext().authentication?.principal as? UserDetails)?.username
        if (account == null) {
            chain.doFilter(request, response)
            return
        }
        if (!WELL_FORMED.matches(key)) {
            writeError(response, "Idempotency-Key must be 8 to 128 letters, digits, '-' or '_'", ErrorCode.IDEMPOTENCY_KEY_INVALID, 400)
            return
        }
        // Refused before the key is claimed: an answer that cannot be written after the money is committed would
        // release the key, and the retry would record the money twice. What passes is answered as plain JSON
        // (CachedBodyRequest), so Spring's negotiation cannot fail after the write either.
        if (!acceptsJson(request.getHeaders(HttpHeaders.ACCEPT).toList().joinToString(","))) {
            writeError(response, "Not acceptable", ErrorCode.BAD_REQUEST, 406)
            return
        }
        val body = request.inputStream.readAllBytes()
        val hash = sha256(request.method.toByteArray() + request.requestURI.toByteArray() + 0 + body)
        if (!store.claim(account, key, hash)) {
            answerExisting(store.find(account, key), hash, response)
            return
        }
        val wrapped = ContentCachingResponseWrapper(response)
        // A 2xx answer, or any commit during the call (marked by [CommitMarker]), means a write may be stored: the key
        // is never released then, even if storing the answer fails, so a retry gets IDEMPOTENCY_IN_PROGRESS instead of
        // recording the money twice. A mark from before this filter does not count.
        request.removeAttribute(COMMITTED_ATTRIBUTE)
        var succeeded = false
        try {
            chain.doFilter(CachedBodyRequest(request, body), wrapped)
            succeeded = wrapped.status in 200..299
            if (succeeded) store.complete(account, key, wrapped.status, wrapped.contentType, wrapped.contentAsByteArray)
        } finally {
            if (!succeeded && request.getAttribute(COMMITTED_ATTRIBUTE) != true) store.release(account, key)
            wrapped.copyBodyToResponse()
        }
    }

    private fun answerExisting(row: IdempotencyStore.Row?, hash: String, response: HttpServletResponse) {
        when {
            row != null && row.requestHash != hash ->
                writeError(response, "This Idempotency-Key was used for another request", ErrorCode.IDEMPOTENCY_KEY_REUSED, 409)
            row?.status == null ->
                writeError(response, "A request with this Idempotency-Key is still running", ErrorCode.IDEMPOTENCY_IN_PROGRESS, 409)
            else -> {
                response.status = row.status
                row.contentType?.let { response.contentType = it }
                response.setHeader(REPLAYED_HEADER, "true")
                response.outputStream.write(row.body ?: ByteArray(0))
            }
        }
    }

    private fun writeError(response: HttpServletResponse, message: String, code: ErrorCode, status: Int) {
        response.status = status
        response.contentType = "application/json"
        response.characterEncoding = "UTF-8"
        response.writer.write(objectMapper.writeValueAsString(ErrorBodies.body(status, message, code)))
    }

    /** The request with its body already read, so the controller can read it again, and asking for plain JSON. */
    private class CachedBodyRequest(request: HttpServletRequest, private val body: ByteArray) : HttpServletRequestWrapper(request) {
        override fun getHeader(name: String): String? =
            if (name.equals(HttpHeaders.ACCEPT, ignoreCase = true)) MediaType.APPLICATION_JSON_VALUE else super.getHeader(name)

        override fun getHeaders(name: String): Enumeration<String> =
            if (name.equals(HttpHeaders.ACCEPT, ignoreCase = true)) Collections.enumeration(listOf(MediaType.APPLICATION_JSON_VALUE))
            else super.getHeaders(name)

        override fun getInputStream(): ServletInputStream {
            val input = ByteArrayInputStream(body)
            return object : ServletInputStream() {
                override fun read(): Int = input.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, len)
                override fun isFinished(): Boolean = input.available() == 0
                override fun isReady(): Boolean = true
                override fun setReadListener(listener: ReadListener?) = Unit
            }
        }

        override fun getReader(): BufferedReader = BufferedReader(InputStreamReader(inputStream, characterEncoding ?: "UTF-8"))
    }

    companion object {
        const val HEADER = "Idempotency-Key"
        const val REPLAYED_HEADER = "Idempotent-Replayed"
        const val COMMITTED_ATTRIBUTE = "com.shifa.idempotency.committed"
        private val WELL_FORMED = Regex("[A-Za-z0-9_-]{8,128}")

        /**
         * The POSTs that record a payment or a charge, plus the plan compose that may record one. A path variable is
         * any segment, not only digits: Spring binds `+8` (or `%2B8`) to 8, so a narrower pattern would let it pass.
         * The path is matched decoded, as Spring matches it (`%70ayments` is `payments`).
         */
        private val COVERED = listOf(
            Regex("/api/treatment-plans/[^/]+/payments"),
            Regex("/api/treatment-plans/compose"),
            Regex("/api/clinics/[^/]+/finance/payments"),
            Regex("/api/clinics/[^/]+/finance/installment-items/[^/]+/mark-paid"),
            Regex("/api/clinics/[^/]+/appointments/[^/]+/visit-charges"),
            Regex("/api/clinics/[^/]+/finance/appointments/[^/]+/confirm-payment"),
            Regex("/api/clinics/[^/]+/finance/appointments/[^/]+/not-collected"),
            Regex("/api/clinics/[^/]+/finance/payment-history/[^/]+/refunds"),
        )

        fun covers(path: String): Boolean {
            val decoded = runCatching { UriUtils.decode(path, Charsets.UTF_8) }.getOrDefault(path)
            return COVERED.any { it.matches(decoded) }
        }

        /** What Spring's JSON converter writes. */
        private val JSON_TYPES = listOf(MediaType.APPLICATION_JSON, MediaType("application", "*+json"))

        /** No header, or one that admits JSON. An unreadable header is refused too, as Spring would refuse it. */
        private fun acceptsJson(accept: String): Boolean =
            accept.isBlank() ||
                runCatching { MediaType.parseMediaTypes(accept).any { range -> JSON_TYPES.any(range::isCompatibleWith) } }.getOrDefault(false)

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

/** Rows of `idempotency_keys` (V129). A row without a status is a request still running. */
@Component
class IdempotencyStore(private val jdbc: JdbcTemplate) {
    data class Row(val requestHash: String, val status: Int?, val contentType: String?, val body: ByteArray?)

    /** True when this call owns the key now: no row younger than 24 h existed (expired rows are dropped first). */
    fun claim(account: String, key: String, requestHash: String): Boolean {
        // ponytail: a running row is never taken over (the instance may have committed, then died before complete());
        // that key answers IDEMPOTENCY_IN_PROGRESS until it expires and the doctor's next tap sends a new key.
        // Upgrade: write the row inside the business transaction.
        jdbc.update(
            "DELETE FROM idempotency_keys WHERE account_id = ? AND idem_key = ? AND created_at < now() - interval '24 hours'",
            account, key,
        )
        return jdbc.update(
            "INSERT INTO idempotency_keys (account_id, idem_key, request_hash) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            account, key, requestHash,
        ) == 1
    }

    fun find(account: String, key: String): Row? =
        jdbc.query(
            "SELECT request_hash, response_status, response_type, response_body FROM idempotency_keys WHERE account_id = ? AND idem_key = ?",
            { rs, _ -> Row(rs.getString(1), rs.getObject(2) as Int?, rs.getString(3), rs.getBytes(4)) },
            account, key,
        ).firstOrNull()

    fun complete(account: String, key: String, status: Int, contentType: String?, body: ByteArray) {
        jdbc.update(
            "UPDATE idempotency_keys SET response_status = ?, response_type = ?, response_body = ? WHERE account_id = ? AND idem_key = ?",
            status, contentType, body, account, key,
        )
    }

    fun release(account: String, key: String) {
        jdbc.update("DELETE FROM idempotency_keys WHERE account_id = ? AND idem_key = ? AND response_status IS NULL", account, key)
    }

    @Scheduled(fixedRate = 3_600_000)
    @SchedulerLock(name = "idempotency-key-cleanup", lockAtLeastFor = "PT20S")
    fun cleanupExpired() {
        jdbc.update("DELETE FROM idempotency_keys WHERE created_at < now() - interval '24 hours'")
    }
}

/**
 * Marks the current request once a read-write transaction committed on its thread. Boot adds every
 * [TransactionExecutionListener] bean to its JPA transaction manager. A failed commit marks too: its outcome may be
 * unknown, and a kept key costs only a 409 on the retry.
 */
@Component
class CommitMarker : TransactionExecutionListener {
    override fun afterCommit(transaction: TransactionExecution, commitFailure: Throwable?) {
        if (transaction.isReadOnly) return
        RequestContextHolder.getRequestAttributes()
            ?.setAttribute(IdempotencyFilter.COMMITTED_ATTRIBUTE, true, RequestAttributes.SCOPE_REQUEST)
    }
}

@Configuration
class IdempotencyConfig {
    /** After the security chain (Spring Security's filter is at -100), on the API paths only. */
    @Bean
    fun idempotencyFilterRegistration(store: IdempotencyStore, objectMapper: ObjectMapper): FilterRegistrationBean<IdempotencyFilter> =
        FilterRegistrationBean(IdempotencyFilter(store, objectMapper)).apply {
            addUrlPatterns("/api/*")
            order = 0
        }
}
