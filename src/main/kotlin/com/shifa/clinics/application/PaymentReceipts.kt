package com.shifa.clinics.application

import com.shifa.shared.storage.FileStorage
import org.slf4j.LoggerFactory
import org.springframework.core.io.Resource
import org.springframework.stereotype.Service
import java.io.ByteArrayInputStream
import java.util.UUID

/**
 * The door to desk-payment receipt files (D18), keyed by the ledger payment id. It checks no access: the caller does.
 * No transaction here on purpose: the file store is a network call on the bucket, so [open], [storeFile] and
 * [discardFile] must be called outside any transaction. Files live under [PREFIX], which no route serves.
 */
@Service
class PaymentReceipts(
    private val rows: PaymentReceiptRows,
    private val storage: FileStorage,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun latestFor(paymentId: Long): ReceiptInfo? = rows.latest(paymentId)?.info

    /** The ids among [paymentIds] that have a receipt. */
    fun withReceipt(paymentIds: Collection<Long>): Set<Long> = rows.withReceipt(paymentIds)

    /** The newest receipt's bytes; null when there is no receipt or its file is gone. */
    fun open(paymentId: Long): Pair<ReceiptInfo, Resource>? {
        val stored = rows.latest(paymentId) ?: return null
        return storage.open(stored.storageKey)?.let { stored.info to it }
    }

    /** Stores the bytes under a random key and returns the key. No patient id, payment number or uploaded name in it. */
    fun storeFile(clinicId: Long, bytes: ByteArray, extension: String, contentType: String): String {
        val key = "$PREFIX/$clinicId/receipt-${UUID.randomUUID()}.$extension"
        storage.put(key, ByteArrayInputStream(bytes), bytes.size.toLong(), contentType)
        return key
    }

    /** Best effort, never throws (a file whose row was not written). */
    fun discardFile(storageKey: String) {
        runCatching { storage.delete(storageKey) }
            .onFailure { log.warn("Receipt file not deleted: {}", it.javaClass.simpleName) }
    }

    companion object {
        const val PREFIX = "clinic-receipts"
    }
}
