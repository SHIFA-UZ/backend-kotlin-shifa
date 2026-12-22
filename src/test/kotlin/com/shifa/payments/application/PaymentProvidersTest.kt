package com.shifa.payments.application

import com.shifa.payments.domain.PaymentGatewayCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class PaymentProvidersTest {

    @Test
    fun `known codes have brand names`() {
        assertEquals("Click", PaymentProviders.of("CLICK").displayName)
        assertEquals("Stripe", PaymentProviders.of("STRIPE").displayName)
        assertEquals("Payme", PaymentProviders.of("PAYME").displayName)
        assertEquals("click", PaymentProviders.of("CLICK").logoKey)
    }

    @Test
    fun `an unknown code gets a readable name and the generic logo key`() {
        val info = PaymentProviders.of("UZCARD")
        assertEquals("UZCARD", info.code)
        assertEquals("Uzcard", info.displayName)
        assertEquals("card", info.logoKey)
    }

    @Test
    fun `no provider claims a card refund in this version`() {
        (PaymentGatewayCode.entries.map { it.name } + "UZCARD").forEach { assertFalse(PaymentProviders.of(it).refundToCard, it) }
    }
}
