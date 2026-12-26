package com.pennywiseai.tracker.data.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DiagnosticsTest {
    @Test
    fun `where names the first app frame and never the message`() {
        val e = IllegalStateException("Dear customer, AED 120.00 at SOME SHOP")
        e.stackTrace = arrayOf(
            StackTraceElement("android.database.sqlite.SQLiteConnection", "nativeExecute", "SQLiteConnection.java", 10),
            StackTraceElement("com.pennywiseai.tracker.data.Thing", "load", "Thing.kt", 42),
        )
        val where = Diagnostics.where(e)
        assertEquals("Thing.load:42", where)
        assertFalse(where.contains("AED"))
    }

    @Test
    fun `where falls back to the top frame`() {
        val e = RuntimeException("x")
        e.stackTrace = arrayOf(StackTraceElement("java.io.File", "open", "File.java", 7))
        assertEquals("File.open:7", Diagnostics.where(e))
    }
}
