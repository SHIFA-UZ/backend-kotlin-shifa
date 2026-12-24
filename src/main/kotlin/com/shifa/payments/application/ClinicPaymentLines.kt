package com.shifa.payments.application

import com.shifa.payments.domain.PaymentLine
import com.shifa.payments.domain.PaymentLineStatus
import com.shifa.payments.infrastructure.LineFilter
import com.shifa.payments.infrastructure.LineOrder
import com.shifa.payments.infrastructure.PaymentLedgerJdbc
import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.springframework.http.HttpStatus

// What History, Insights and the refund route share.

/** The lines that hold (or held) money; failed attempts are never shown to a clinic or refundable. */
internal val CLINIC_LINE_STATUSES = listOf(PaymentLineStatus.PAID, PaymentLineStatus.PARTIALLY_REFUNDED, PaymentLineStatus.REFUNDED)

/** The clinic's line with this payment number; null for another clinic's payment, a failed attempt or an unknown number. */
internal fun PaymentLedgerJdbc.clinicLine(clinicId: Long, number: Long): PaymentLine? =
    lines(LineFilter().clinic(clinicId).statuses(CLINIC_LINE_STATUSES).number(number), LineOrder.PAID_AT, true, 1, 0).firstOrNull()

internal fun invalidParameter(parameter: String): Nothing =
    throw CodedStatusException(HttpStatus.BAD_REQUEST, "Invalid value for parameter '$parameter'", ErrorCode.VALIDATION)

internal fun clinicPaymentNotFound(): Nothing = throw CodedStatusException(HttpStatus.NOT_FOUND, "Payment not found", ErrorCode.NOT_FOUND)
