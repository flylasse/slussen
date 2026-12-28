package slussen.provider.simplefin

import slussen.pluginapi.value.Amount

/**
 * A dividend that Fidelity puts back into the fund that is the cash position of the Bank Account (ADR-001 §4.1, UC-003
 * BR-022): the feed lists the dividend, which came in, and then this line with the same amount going out, although the
 * cash did not go down. The HSA CSV export has the same line, and leaves it out by its cash balance (ADR-001 §4.3.1);
 * SimpleFIN gives no balance per line, so the fund's symbol stands in for it. A line that meets not every condition is no
 * such line, and is shown and offered like any other transaction.
 */
internal object CashFundReinvestment {
    // UC-003 BR-022: The part recognises only lines of a Bank it knows.
    private val BANK = Regex("""\bfidelity\b""", RegexOption.IGNORE_CASE)

    /** How the line begins, as in the CSV export (ADR-001 §4.3.1). */
    private const val BEGINNING = "REINVESTMENT "

    /**
     * Fidelity Government Cash Reserves. A reinvestment into any other fund takes money out of the cash position, so it
     * stays an ordinary transaction.
     */
    private const val CASH_FUND = "(FDRXX)"

    fun isOne(bankName: String?, payee: String?, amount: Amount): Boolean =
        bankName != null && BANK.containsMatchIn(bankName) &&
            payee != null && payee.startsWith(BEGINNING, ignoreCase = true) && payee.contains(CASH_FUND, ignoreCase = true) &&
            amount.thousandths < 0
}
