package slussen.core.status

import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One Budget of the copied balances (UC-015 step 1): its mapped Bank Accounts under the time they were last checked (UC-008 BR-013). */
data class BudgetBalances(val name: String, val currency: CurrencyCode, val checkedAt: Instant?, val bankAccounts: List<BankAccountStatus>)

/** The text of UC-015, with what step 3 says of it: its Bank Accounts, and those whose Account Balance is not known or outdated. */
data class BalancesCopy(val text: String, val bankAccounts: Int, val notKnownOrOutdated: Int)

/**
 * Copy Balances for Reconciling (UC-015): the Account Balances of every Budget as plain text, for pasting where the
 * Operator reconciles. Pure: it reads nothing and sends nothing (BR-002 to BR-004).
 */
object BalancesText {
    private val dateTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

    // UC-015 BR-001: The first line says that these are Slussen's balances and when they were copied; each Budget follows with its name, its currency and the time its Bank Accounts were last checked.
    /** The text of [budgets] copied at [now], with times in [zone], the device's (NFR-018); null when no Bank Account is mapped. */
    fun of(budgets: List<BudgetBalances>, now: Instant, zone: ZoneId): BalancesCopy? {
        val accounts = budgets.flatMap { it.bankAccounts }
        if (accounts.isEmpty()) return null
        fun shown(at: Instant) = dateTime.format(at.atZone(zone))
        val blocks = budgets.filter { it.bankAccounts.isNotEmpty() }.map { budget ->
            val checked = budget.checkedAt?.let(::shown)
            val header = "${oneLine(budget.name)} (${budget.currency.code}), " + (checked?.let { "checked $it" } ?: "not checked yet")
            (listOf(header) + budget.bankAccounts.map { line(it, checked, zone, ::shown) }).joinToString("\n")
        }
        return BalancesCopy(
            text = (listOf("Slussen balances, copied ${shown(now)}") + blocks).joinToString("\n\n"),
            bankAccounts = accounts.size,
            notKnownOrOutdated = accounts.count { it.accountBalance?.outdated != false },
        )
    }

    // UC-015 BR-001: The line of each Bank Account holds the name of its Budget Account, never a Bank Account number, its Account Balance, the date it is given for and the number of its Bank Transactions not yet uploaded, also when it is 0.
    private fun line(account: BankAccountStatus, checked: String?, zone: ZoneId, shown: (Instant) -> String): String {
        val name = oneLine(account.budgetAccountName)
        // A1 of UC-015: a balance that is not known is never written as 0.
        val balance = account.accountBalance ?: return "$name: no balance from the bank"
        val asOf = balance.reportedOn ?: balance.reportedAt.atZone(zone).toLocalDate()
        val notUploaded = account.notYetUploaded.eligible + account.notYetUploaded.waitingForDecision
        return "$name: " + listOfNotNull(
            // A3 of UC-015: the Bank Account's own currency after the amount; no amount is converted.
            plain(balance.amount) + if (balance.currencyMismatch) " ${balance.currency.code}" else "",
            "as of $asOf",
            // A2 of UC-015: the amount and its date stay, marked outdated.
            "outdated".takeIf { balance.outdated },
            "currency mismatch".takeIf { balance.currencyMismatch },
            account.checkedAt?.let(shown)?.takeIf { it != checked }?.let { "checked $it" },
            "$notUploaded not uploaded",
        ).joinToString(", ")
    }

    /** A debt as a negative amount with the sign a program reads, a point before the decimals and no thousands separator. */
    private fun plain(amount: Amount): String = BigDecimal.valueOf(amount.thousandths, 3).setScale(2, RoundingMode.HALF_EVEN).toPlainString()

    /** A name never breaks the one line its Bank Account or Budget has. */
    private fun oneLine(name: String): String = name.replace(Regex("\\s+"), " ").trim()
}
