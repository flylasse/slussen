package slussen.core.status

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.BankAccountType
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import slussen.testing.ExampleData.EUR
import slussen.testing.ExampleData.USD
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@DisplayName("UC-015: Copy Balances for Reconciling")
class UC015CopyBalancesForReconcilingTest {
    private val copiedAt = Instant.parse("2027-01-15T08:20:00Z")
    private val checkedAt = Instant.parse("2027-01-15T08:03:00Z")

    private fun balance(
        thousandths: Long,
        on: String = "2027-01-15",
        outdated: Boolean = false,
        currency: CurrencyCode = USD,
        mismatch: Boolean = false,
    ) = AccountBalanceShown(Amount(thousandths), currency, Instant.parse("${on}T07:00:00Z"), LocalDate.parse(on), outdated, mismatch)

    private fun account(budgetAccount: String, balance: AccountBalanceShown?, eligible: Int = 0, waiting: Int = 0, checked: Instant? = checkedAt) = BankAccountStatus(
        bankAccountId = 1, name = "Kestrel Bank 0042", type = BankAccountType.Checking, health = SourceHealth.NoneYet, freshness = null,
        notYetUploaded = NotYetUploaded(eligible, waiting), balance = BalanceComparison.NotKnown(false, false, null, null), blocked = emptyList(),
        dataProviderId = 1, budgetAccountName = budgetAccount, accountBalance = balance, checkedAt = checked,
    )

    private fun copy(vararg budgets: BudgetBalances) = requireNotNull(BalancesText.of(budgets.toList(), copiedAt, ZoneOffset.UTC))

    @Test
    @UseCase(id = "UC-015", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("Steps 1, 3, BR-001: the text is the example of the specification, and says how many Bank Accounts it holds and how many have no current balance")
    fun theExampleOfTheSpecification() {
        val copied = copy(
            BudgetBalances(
                "Household", USD, checkedAt,
                listOf(account("Checking", balance(4_210_550)), account("Credit Card", balance(-318_200, on = "2027-01-14"), eligible = 1, waiting = 1)),
            ),
            BudgetBalances(
                "Summer House", EUR, Instant.parse("2027-01-15T08:05:00Z"),
                listOf(account("Everyday", balance(1_930_000), checked = Instant.parse("2027-01-15T08:05:00Z")), account("Savings", null, eligible = 3, checked = null)),
            ),
        )

        assertEquals(
            """
            Slussen balances, copied 2027-01-15 08:20

            Household (USD), checked 2027-01-15 08:03
            Checking: 4210.55, as of 2027-01-15, 0 not uploaded
            Credit Card: -318.20, as of 2027-01-14, 2 not uploaded

            Summer House (EUR), checked 2027-01-15 08:05
            Everyday: 1930.00, as of 2027-01-15, 0 not uploaded
            Savings: no balance from the bank
            """.trimIndent(),
            copied.text,
        )
        assertEquals(4, copied.bankAccounts)
        assertEquals(1, copied.notKnownOrOutdated)
        assertFalse(copied.text.contains("0042"))
    }

    @Test
    @UseCase(id = "UC-015", scenario = "A2: Account Balance Outdated", businessRules = ["BR-001"])
    @DisplayName("A2: an outdated Account Balance keeps its amount and date, is marked outdated and counted")
    fun anOutdatedBalanceStays() {
        val copied = copy(BudgetBalances("Household", USD, checkedAt, listOf(account("Checking", balance(100_000, on = "2027-01-10", outdated = true)))))

        assertEquals("Checking: 100.00, as of 2027-01-10, outdated, 0 not uploaded", copied.text.lines().last())
        assertEquals(1, copied.notKnownOrOutdated)
    }

    @Test
    @UseCase(id = "UC-015", scenario = "A3: Currency Mismatch", businessRules = ["BR-001"])
    @DisplayName("A3: a currency mismatch keeps the amount in the Bank Account's own currency, unconverted")
    fun aCurrencyMismatchNamesItsCurrency() {
        val copied = copy(BudgetBalances("Summer House", EUR, checkedAt, listOf(account("Savings", balance(50_000, currency = USD, mismatch = true)))))

        assertEquals("Savings: 50.00 USD, as of 2027-01-15, currency mismatch, 0 not uploaded", copied.text.lines().last())
    }

    @Test
    @UseCase(id = "UC-015", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("BR-001: a Bank Account checked at another time has its own time on its line; a name never breaks its line")
    fun anotherCheckTimeStandsOnTheLine() {
        val copied = copy(
            BudgetBalances("House\nhold", USD, checkedAt, listOf(account("Reserve\nSavings", balance(1_234_567_890), checked = Instant.parse("2027-01-14T18:40:00Z")))),
        )

        assertEquals("Household (USD), checked 2027-01-15 08:03".replace("Household", "House hold"), copied.text.lines()[2])
        assertEquals("Reserve Savings: 1234567.89, as of 2027-01-15, checked 2027-01-14 18:40, 0 not uploaded", copied.text.lines()[3])
    }

    @Test
    @UseCase(id = "UC-015", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("Preconditions: without a mapped Bank Account there is no text")
    fun nothingMappedGivesNoText() {
        assertNull(BalancesText.of(emptyList(), copiedAt, ZoneOffset.UTC))
    }
}
