package com.shifa.payments.application

/** What the apps show for an online payment provider (D17): the backend sends code and name, no app hard-codes them. */
data class PaymentProviderInfo(
    val code: String,
    val displayName: String,
)

object PaymentProviders {
    // PAYME is in the gateway enum; no Payme connection exists.
    private val KNOWN = listOf(
        PaymentProviderInfo("CLICK", "Click"),
        PaymentProviderInfo("STRIPE", "Stripe"),
        PaymentProviderInfo("PAYME", "Payme"),
    ).associateBy { it.code }

    /** Never fails: a provider that was switched off or is unknown stays readable on old payments. */
    fun of(code: String): PaymentProviderInfo =
        KNOWN[code] ?: PaymentProviderInfo(code, code.lowercase().replaceFirstChar { it.uppercase() })
}
