package com.shifa.payments.application

/** What the apps show for an online payment provider (D17): the backend sends code and name, no app hard-codes them. */
data class PaymentProviderInfo(
    val code: String,
    val displayName: String,
)

object PaymentProviders {
    /**
     * Never fails: a provider that was switched off or is unknown stays readable on old payments. The name is the code
     * in title case (Click, Stripe, Payme); add a table here when a brand's name is not that.
     */
    fun of(code: String) = PaymentProviderInfo(code, code.lowercase().replaceFirstChar { it.uppercase() })
}
