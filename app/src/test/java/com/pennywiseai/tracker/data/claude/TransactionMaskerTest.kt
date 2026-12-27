package com.pennywiseai.tracker.data.claude

import org.junit.Assert.assertEquals
import org.junit.Test

class TransactionMaskerTest {
    @Test
    fun `masks card and account numbers`() {
        assertEquals("CARREFOUR [number]", TransactionMasker.maskMerchant("CARREFOUR 4321"))
        assertEquals("Card [number] NOON", TransactionMasker.maskMerchant("Card XXXX1234 NOON"))
        assertEquals("To [number]", TransactionMasker.maskMerchant("To 1234-5678-9012"))
    }

    @Test
    fun `masks handles, emails and links`() {
        assertEquals("Pay [id]", TransactionMasker.maskMerchant("Pay someone@bank"))
        assertEquals("[link] shop", TransactionMasker.maskMerchant("https://example.com/x shop"))
    }

    @Test
    fun `keeps short numbers and plain names`() {
        assertEquals("7 ELEVEN", TransactionMasker.maskMerchant("7 ELEVEN"))
        assertEquals("Talabat", TransactionMasker.maskMerchant("  Talabat  "))
        assertEquals("ENOC 123", TransactionMasker.maskMerchant("ENOC 123"))
    }
}
