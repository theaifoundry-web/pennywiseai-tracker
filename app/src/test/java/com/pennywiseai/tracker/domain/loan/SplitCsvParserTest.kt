package com.pennywiseai.tracker.domain.loan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

class SplitCsvParserTest {

    // The layout of a shared-expenses sheet exported as CSV: a title block above the header, a
    // percentage column that is not a share, and a notes column with commas inside quotes.
    private val csv = """
        ,Trip expenses,,1000.00
        ,Card debits
        ,
        x,Date,Time,SMS merchant / payee,Likely category,Currency,Amount,Source,Alex's Split %,Alex Share,Notes
        ,02 Dec 2026,14:28,Sample Cafe,Cafe,AED,169.83,Bank A,50%,84.92,"Lunch, two people"
        ,02 Dec 2026,19:42,Sample Store,Shop,AED,172.00,Bank A,100%,172.00,
        ,03 Dec 2026,09:00,Not shared,Fuel,AED,"1,250.00",Bank B,0%,,
        ,,,,,,,,,,
        ,bad date,10:00,Broken row,Misc,AED,10.00,Bank A,50%,5.00,
    """.trimIndent()

    @Test
    fun `reads rows under the header and keeps only shared ones`() {
        val parsed = SplitCsvParser.parse(csv)

        assertEquals(listOf("Alex"), parsed.people)
        assertEquals(2, parsed.rows.size)
        val first = parsed.rows[0]
        assertEquals(LocalDate.of(2026, 12, 2), first.date)
        assertEquals(BigDecimal("169.83"), first.amount)
        assertEquals("AED", first.currency)
        assertEquals("Sample Cafe", first.merchant)
        assertEquals(mapOf("Alex" to BigDecimal("84.92")), first.shares)
        assertEquals(BigDecimal("172.00"), parsed.rows[1].shares["Alex"])
        assertEquals(1, parsed.skipped.size)
    }

    @Test
    fun `parses common date and amount spellings`() {
        assertEquals(LocalDate.of(2026, 12, 7), SplitCsvParser.parseDate("07 Dec 2026"))
        assertEquals(LocalDate.of(2026, 12, 7), SplitCsvParser.parseDate("2026-12-07"))
        assertEquals(LocalDate.of(2026, 12, 7), SplitCsvParser.parseDate("07/12/2026"))
        assertNull(SplitCsvParser.parseDate("someday"))
        assertEquals(BigDecimal("1250.00"), SplitCsvParser.parseAmount("AED 1,250.00"))
        assertNull(SplitCsvParser.parseAmount(""))
    }

    @Test
    fun `possessive share header names the person`() {
        val parsed = SplitCsvParser.parse("Date,Amount,Sam's share\n2026-12-01,40,20\n")
        assertEquals(listOf("Sam"), parsed.people)
        assertEquals(BigDecimal("20"), parsed.rows.single().shares["Sam"])
    }
}
