package com.shifa.shared.api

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
