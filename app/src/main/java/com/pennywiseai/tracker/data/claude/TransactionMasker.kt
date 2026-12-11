package com.pennywiseai.tracker.data.claude

/**
 * Strips what Claude doesn't need from a merchant name before it leaves the phone.
 *
 * Bank SMS merchant fields often carry card or account numbers, reference numbers, phone numbers,
 * email or UPI handles. Categorising needs none of them, so they are replaced with a mask. Only
 * this masked name, the amount, currency, date and transaction kind are ever sent; the SMS text,
 * account numbers, balances and notes never are.
 */
object TransactionMasker {
    private val EMAIL_OR_HANDLE = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+""")
    private val URL = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    // Any run of 4+ digits, allowing the spaces, dashes and X/* masks banks put inside card numbers.
    private val LONG_NUMBER = Regex("""(?<![A-Za-z])[0-9Xx*•][0-9Xx*•\s-]{2,}[0-9]""")
    private val WHITESPACE = Regex("""\s+""")

    fun maskMerchant(raw: String): String {
        var s = raw
        s = URL.replace(s, "[link]")
        s = EMAIL_OR_HANDLE.replace(s, "[id]")
        s = LONG_NUMBER.replace(s) { m -> if (m.value.count { it.isDigit() } >= 4) "[number]" else m.value }
        s = WHITESPACE.replace(s, " ").trim()
        return s.take(MAX_LENGTH)
    }

    private const val MAX_LENGTH = 80
}
