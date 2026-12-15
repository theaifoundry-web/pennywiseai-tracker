package com.pennywiseai.tracker.domain.loan

import com.pennywiseai.tracker.data.claude.ClaudeClient
import com.pennywiseai.tracker.data.claude.ClaudeSettingsStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigDecimal

class SplitSheetImportTest {
    private val result = SplitCsvImporter.Result(1, 0, emptyList(), mapOf("Alex" to mapOf("AED" to BigDecimal("10"))))
    private val importer = mockk<SplitCsvImporter>()
    private val claude = mockk<ClaudeClient>()
    private val settings = mockk<ClaudeSettingsStore>()

    private fun subject(claudeOn: Boolean) = SplitSheetImport(importer, claude, settings).also {
        every { settings.enabled } returns MutableStateFlow(claudeOn)
        every { settings.apiKey() } returns if (claudeOn) "test-key" else null
    }

    @Test
    fun `a sheet in the share layout is read on the phone`() = runBlocking {
        coEvery { importer.import(any()) } returns result
        val outcome = subject(claudeOn = true).import("Date,Amount,Alex Share\n2026-12-01,20,10\n")
        assertFalse(outcome.readByClaude)
        coVerify(exactly = 0) { claude.complete(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `another layout is rewritten by Claude and then imported`() = runBlocking {
        val sent = slot<String>()
        coEvery { claude.complete(any(), any(), capture(sent), any(), any()) } returns
            "```csv\nDate,Amount,Currency,Merchant,Alex Share\n2026-12-01,20,AED,Cafe,10\n```"
        val imported = slot<String>()
        coEvery { importer.import(capture(imported)) } returns result
        val outcome = subject(claudeOn = true).import("When,Paid,Alex %\n1 Dec,20,50%\n")
        assertTrue(outcome.readByClaude)
        assertTrue(sent.captured.contains("Alex %"))
        assertTrue(imported.captured.startsWith("Date,Amount,Currency,Merchant,Alex Share"))
    }

    @Test
    fun `another layout without Claude asks for it`() = runBlocking {
        try {
            subject(claudeOn = false).import("When,Paid,Alex %\n1 Dec,20,50%\n")
            fail("expected a problem")
        } catch (e: SplitSheetImport.ImportProblem) {
            assertEquals(SplitSheetImport.Problem.NEEDS_CLAUDE, e.problem)
        }
    }

    @Test
    fun `a sheet with nothing shared says so`() = runBlocking {
        coEvery { claude.complete(any(), any(), any(), any(), any()) } returns "NO_SPLITS"
        try {
            subject(claudeOn = true).import("Item,Cost\nTea,5\n")
            fail("expected a problem")
        } catch (e: SplitSheetImport.ImportProblem) {
            assertEquals(SplitSheetImport.Problem.NOT_A_SPLIT_SHEET, e.problem)
        }
    }
}
