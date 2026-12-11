package slussen.app.ui.upload

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import slussen.app.ui.MainDispatcherExtension
import slussen.app.ui.bankaccount.BankAccountViewModel
import slussen.app.ui.bankaccount.DetailLine
import slussen.app.ui.bankaccount.UnknownOutcomeUi
import slussen.app.ui.budget.BudgetViewModel
import slussen.core.status.TransactionKey
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadState
import slussen.app.ui.UiFixture
import slussen.core.identity.IdentifierKeys
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StableReferenceKind
import slussen.core.port.StoredAccountMapping
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredSentRecord
import slussen.core.port.TransactionStatus
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.ItemOutcome
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import slussen.testing.FakeBudgetApp
import slussen.testing.ScriptedBudgetAppWriter
import java.time.Duration
import java.time.LocalDate

/**
 * UC-008 BR-006 (G-45, the C5a review): a Bank Account mapped into a Budget Account the Budget App no longer lists shows
 * that Blocked Reason with its remedy on the Budget tab and on its own screen. Invented data only (C-005).
 */
@ExtendWith(MainDispatcherExtension::class)
@DisplayName("UC-008: Check Import Status, the Blocked Reason of a Budget Account no longer listed")
class UC008UploadBlockedReasonViewModelTest : UploadScreensFixture() {
    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("UC-008 BR-006 (G-45): a Bank Account mapped into a Budget Account the Budget App no longer lists shows that Blocked Reason with Move the Account Mapping")
    fun aBudgetAccountNoLongerListedIsABlockedReason() {
        val grocer = grocer()
        fixture.notListed += budgetAccountId("Checking")
        val text = "Blocked: Kestrel Checking, Budget Account no longer in $app · nothing of it is uploaded until you move its Account Mapping"

        val onTab = budgetTab().bankAccounts.single().blocked.single()
        val onScreen = bankAccountScreen(grocer.bankAccountId).state.value.ui!!.blocked.single()

        listOf(onTab, onScreen).forEach { line ->
            assertEquals(text, line.text)
            assertEquals("Move the Account Mapping", line.action?.title)
            assertTrue(line.action!!.accountMappings)
        }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("UC-008 step 1, BR-006 (G-45): the Overview counts a Bank Account whose Budget Account the Budget App no longer lists as blocked, in its Budget's line only")
    fun theOverviewShowsTheBudgetAccountNoLongerListed() {
        grocer()
        fixture.notListed += budgetAccountId("Checking")

        val budgets = slussen.app.ui.overview.OverviewViewModel(fixture.services).also { it.load() }.state.value!!.budgets

        assertTrue("Blocked: Kestrel Checking, Budget Account no longer in $app" in budgets.single { it.name == "Household" }.blocked, budgets.toString())
        budgets.filter { it.name != "Household" }.forEach { assertTrue(it.blocked.none { line -> "no longer in" in line }, it.toString()) }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005", "NFR-023"])
    @DisplayName("A1 (ADR-002 §8 step 4): stored data found unreadable while the Overview reads which Budget Accounts are no longer listed is never answered as none; it reaches the process's handler")
    fun unreadableDataOnTheOverviewIsNotSwallowed() {
        grocer()
        fixture.notListed += budgetAccountId("Checking")
        fixture.notListedFailure = slussen.persistence.UnreadableStoredData(slussen.core.port.StoredPart.TransactionsDecisionsAndSettings)

        val escaped = runCatching { kotlinx.coroutines.test.runTest { slussen.app.ui.overview.OverviewViewModel(fixture.services).load() } }.exceptionOrNull()

        assertTrue(escaped is slussen.persistence.UnreadableStoredData, "$escaped")
    }
}
