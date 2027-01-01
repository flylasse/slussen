package slussen.provider.simplefin

import slussen.pluginapi.value.Amount

/**
 * The lines by which Fidelity only moves money within the cash position of a Bank Account (ADR-001 §4.1, UC-003 BR-022).
 * The feed lists what came in or went out, a dividend, a contribution or a payment, and then such a line with the opposite
 * amount, although the cash did not change by it. A line of neither kind is shown and offered like any other transaction.
 */
internal object FidelityCashPosition {
    // UC-003 BR-022: The part recognises only lines of a Bank it knows.
    private val BANK = Regex("""\bfidelity\b""", RegexOption.IGNORE_CASE)

    /** How the line of a dividend put back begins, as in the CSV export (ADR-001 §4.3.1). */
    private const val REINVESTMENT = "REINVESTMENT "

    /**
     * Fidelity Government Cash Reserves. A reinvestment into any other fund takes money out of the cash position, so it
     * stays an ordinary transaction. It stands in for the cash balance the CSV export gives per line, and SimpleFIN does not.
     */
    private const val CASH_FUND = "(FDRXX)"

    /** Money put into or taken from the core account, which is the cash position itself: any fund, either sign. */
    private val CORE_ACCOUNT = Regex("""^(purchase into|redemption from) core account\b""", RegexOption.IGNORE_CASE)

    private val SPACES = Regex("""\s+""")

    fun onlyMovedBy(bankName: String?, payee: String?, amount: Amount): Boolean {
        if (bankName == null || payee == null || !BANK.containsMatchIn(bankName)) return false
        // The payee is the feed's text as delivered, so its spaces are not to be relied on.
        val text = payee.trim().replace(SPACES, " ")
        return isDividendPutBack(text, amount) || CORE_ACCOUNT.containsMatchIn(text)
    }

    private fun isDividendPutBack(text: String, amount: Amount): Boolean =
        text.startsWith(REINVESTMENT, ignoreCase = true) && text.contains(CASH_FUND, ignoreCase = true) && amount.thousandths < 0
}
