package com.shifa.payments.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PaymentProvidersTest {

    @Test
    fun `known codes have brand names`() {
        assertEquals("Click", PaymentProviders.of("CLICK").displayName)
        assertEquals("Stripe", PaymentProviders.of("STRIPE").displayName)
        assertEquals("Payme", PaymentProviders.of("PAYME").displayName)
    }

    @Test
    fun `an unknown code gets a readable name`() {
        val info = PaymentProviders.of("UZCARD")
        assertEquals("UZCARD", info.code)
        assertEquals("Uzcard", info.displayName)
    }
}
