package com.shifa.shared.api

import com.shifa.shared.CodedStatusException
import com.shifa.shared.ErrorCode
import org.springframework.http.HttpStatus
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer

/**
 * The largest amount one clinic money request may carry (10^15 minor units): sums of many such amounts stay far below
 * `Long.MAX_VALUE`, so plan totals and aggregates cannot overflow. Used as `@field:Max(MAX_AMOUNT_MINOR)`.
 */
const val MAX_AMOUNT_MINOR = 1_000_000_000_000_000L

/**
 * The largest quantity on a priced line: quantity × [MAX_AMOUNT_MINOR] stays below `Long.MAX_VALUE`. The line total
 * (quantity × unit price) is held to [MAX_AMOUNT_MINOR] too where lines are written, so plan sums stay far below it.
 */
// ponytail: 9,224+ lines at the maximum in one plan could still overflow its sum; cap lines per plan if that ever matters.
const val MAX_LINE_QUANTITY = 1_000L

/** [value], or 400 `VALIDATION` when it is negative or above [max] (a bound bean validation does not check). */
fun requireWithin(value: Long, max: Long, field: String): Long =
    if (value in 0..max) value else throw CodedStatusException(HttpStatus.BAD_REQUEST, "Invalid value for '$field'", ErrorCode.VALIDATION)

/**
 * A money amount in minor units must be a whole number. Jackson turns `1.9` into `1` for a `Long` by default; this
 * accepts an integer, or a number with a zero fraction that fits a `Long` (`5000.0`, as an old client may write it),
 * and refuses anything else with the standard 400 `MALFORMED_BODY` ([ErrorHandler]).
 */
class WholeMinorUnits : ValueDeserializer<Long>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Long = when (p.currentToken()) {
        JsonToken.VALUE_NUMBER_INT -> p.longValue
        JsonToken.VALUE_NUMBER_FLOAT ->
            runCatching { p.decimalValue.longValueExact() }.getOrNull() ?: ctxt.reportInputMismatch(this, MESSAGE)
        else -> ctxt.reportInputMismatch(this, MESSAGE)
    }

    private companion object {
        const val MESSAGE = "amountMinor must be a whole number"
    }
}
