package com.shifa.notifications.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PatientRefundPushI18nTest {
    @Test
    fun `each of en, ru, uz, de has a title and both bodies`() {
        // BE-R7 "Text" table, word for word: title, body with a service, body without one.
        val expected = mapOf(
            "en" to Triple(
                "Refund issued",
                "Clinic refunded 10 UZS for X-ray. The clinic returned it to you directly.",
                "Clinic refunded 10 UZS. The clinic returned it to you directly.",
            ),
            "ru" to Triple(
                "Возврат оформлен",
                "Clinic: возврат 10 UZS за «X-ray». Клиника вернула деньги вам напрямую.",
                "Clinic: возврат 10 UZS. Клиника вернула деньги вам напрямую.",
            ),
            "uz" to Triple(
                "Pul qaytarildi",
                "Clinic «X-ray» uchun 10 UZS qaytardi. Klinika pulni sizga bevosita qaytardi.",
                "Clinic 10 UZS qaytardi. Klinika pulni sizga bevosita qaytardi.",
            ),
            "de" to Triple(
                "Rückerstattung veranlasst",
                "Clinic hat 10 UZS für X-ray erstattet. Die Klinik hat Ihnen den Betrag direkt zurückgegeben.",
                "Clinic hat 10 UZS erstattet. Die Klinik hat Ihnen den Betrag direkt zurückgegeben.",
            ),
        )
        for ((lang, texts) in expected) {
            assertEquals(texts.first, PatientPaymentPushI18n.refundIssuedTitle(lang), lang)
            assertEquals(texts.second, PatientPaymentPushI18n.refundIssuedClinicBody(lang, "Clinic", "10 UZS", "X-ray"), lang)
            assertEquals(texts.third, PatientPaymentPushI18n.refundIssuedClinicBody(lang, "Clinic", "10 UZS", null), lang)
            assertEquals(texts.third, PatientPaymentPushI18n.refundIssuedClinicBody(lang, "Clinic", "10 UZS", "  "), lang)
        }
    }

    @Test
    fun `an unknown or null language falls back to English`() {
        for (lang in listOf(null, "", "fr", "xx-YY")) {
            assertEquals("Refund issued", PatientPaymentPushI18n.refundIssuedTitle(lang))
            assertEquals(
                PatientPaymentPushI18n.refundIssuedClinicBody("en", "C", "1 UZS", "S"),
                PatientPaymentPushI18n.refundIssuedClinicBody(lang, "C", "1 UZS", "S"),
            )
        }
        assertEquals("Возврат оформлен", PatientPaymentPushI18n.refundIssuedTitle("ru-RU"))
    }

    @Test
    fun `the body contains payee, amount and service and no reason`() {
        for (lang in listOf("en", "ru", "uz", "de")) {
            val body = PatientPaymentPushI18n.refundIssuedClinicBody(lang, "Shifa Dev Clinic", "1 250 000.05 UZS", "Consultation")
            listOf("Shifa Dev Clinic", "1 250 000.05 UZS", "Consultation").forEach { assertTrue(it in body, "$lang: $body") }
            listOf("VISIT_CANCELLED", "OVERCHARGE", "SERVICE_NOT_PROVIDED", "PATIENT_COMPLAINT", "OTHER").forEach {
                assertFalse(it in body, "$lang: $body")
            }
        }
    }
}
