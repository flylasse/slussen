package slussen.core.firstupload

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.connection.BudgetsRead
import slussen.core.identity.IdentifierKeys
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.BudgetAppTransactionState
import slussen.core.port.JournalEventKind
import slussen.core.port.NumberSetting
import slussen.core.port.StableReferenceKind
import slussen.core.port.StoredAccountMapping
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.TransactionStatus
import slussen.pluginapi.budgetapp.BudgetAccountRead
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.BudgetRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import slussen.testing.ExampleData.amount
import slussen.testing.TestSlice
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
/**
 * Compare With the Budget App (UC-003) around a First Upload Matching (BR-016, BR-019; ADR-002 §6 step 5, §3 O-12, O-13):
 * a start that opens one leaves no stored cursor, so the next read is a first read over the read period and a deletion it
 * misses holds the Bank Transaction back; and, from the review of phase C3, a Budget stored as not served during it owes
 * no read of its read period once it is confirmed, and served again brings its Budget Accounts as not kept by hand and
 * owes that read. Invented data only (C-005).
 */
@DisplayName("UC-003: Compare With the Budget App, the reads around a First Upload Matching")
class UC003FirstUploadMatchingReadsTest : FirstUploadMatchingFixture() {
    // ---- ADR-002 §6 step 5, UC-003 BR-016: no stored cursor after a start that opens one -------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016", "BR-004"])
    @DisplayName("BR-016, BR-004, ADR-002 §6 step 5, O-4 (review C4): a start that opens a First Upload Matching leaves no stored cursor, so the next read of every Budget is a first read over the read period; a transaction of the copy within that period that the complete first read no longer returns is taken as deleted, so its Bank Transaction is Deleted In Budget App, never New; one dated before the period stays as last reported")
    fun theNextReadIsAFirstReadAndPrunesWhatItNoLongerReturns() = runTest {
        ready(served = setOf("budget-household"))
        val checking = checking()
        val uploaded = stored(checking, "TX-1", oct12, amount(-20))
        slice.comparison.readAgain()
        val firstFrom = readsOf("budget-household").single().from
        val older = firstFrom.minusDays(3)
        answers["budget-household"] = listOf(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier(checking, "TX-1")),
            read("ynab-old", older, amount(-7), importIdentifier = identifier(checking, "TX-OLD")),
        )
        slice.comparison.readAgain()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(uploaded))
        assertNotNull(slice.copyStore.changeCursorOf(budget("Household").id))

        // The Operator deleted it in the Budget App since; a first read reports nothing of a deletion, and returns nothing before its period.
        firstReadAnswers["budget-household"] = emptyList()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.RestoredBackup, now)

        assertTrue(slice.copyStore.cursors.isEmpty(), "every stored cursor removed with the opening (O-12)")
        toConfirm()

        val next = readsOf("budget-household").last()
        assertNull(next.since, "a first read, from no cursor")
        assertEquals(firstFrom, next.from, "over the read period")
        assertEquals(BudgetAppTransactionState.Deleted, slice.copyStore.copy.single { it.budgetAppReference == "ynab-1" }.state)
        assertEquals(BudgetAppTransactionState.Present, slice.copyStore.copy.single { it.budgetAppReference == "ynab-old" }.state)
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(uploaded))
        assertEquals(0, slice.importStatusStore.transactionCounts().single { it.bankAccountId == checking }.eligible)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A1: Budget App Cannot Be Read", businessRules = ["BR-004", "BR-016"])
    @DisplayName("BR-004, A1 (review C4): a first read that fails takes nothing as deleted, and a later read from a cursor takes nothing as deleted that it does not return: the copy stays as last reported")
    fun onlyACompleteFirstReadPrunes() = runTest {
        ready(served = setOf("budget-household"))
        val checking = checking()
        val uploaded = stored(checking, "TX-1", oct12, amount(-20))
        answers["budget-household"] = listOf(read("ynab-1", oct12, amount(-20), importIdentifier = identifier(checking, "TX-1")))
        slice.comparison.readAgain()

        answers["budget-household"] = emptyList()
        slice.comparison.readAgain()
        assertEquals(BudgetAppTransactionState.Present, slice.copyStore.copy.single { it.budgetAppReference == "ynab-1" }.state, "a read from a cursor returns only changes")

        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.RestoredBackup, now)
        failing += "budget-household"
        slice.comparison.readAgain()

        assertEquals(BudgetAppTransactionState.Present, slice.copyStore.copy.single { it.budgetAppReference == "ynab-1" }.state)
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(uploaded))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016", "BR-019"])
    @DisplayName("BR-016, BR-019, UC-013 step 4 (review C4 item 1): while a First Upload Matching is open, a served Budget that gains a Budget Account owes the read of its read period and undoes the Comparison, which must run again before the confirmation")
    fun aReadOwedDuringTheMatchingUndoesItsComparison() = runTest {
        slice.enterCredentials()
        slice.connect.chooseBudgets((slice.connect.readBudgets() as BudgetsRead.Listed).budgets, setOf("budget-household"))
        slice.budgetApp.reader.changesAnswer = { ReadResult.Answered(ChangeSet(emptyList(), ChangeCursor("c-${cursor++}"))) }
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        toConfirm()
        val gained = ExampleData.budgetsRead().map { budget ->
            if (budget.reference == "budget-household") budget.copy(budgetAccounts = budget.budgetAccounts + BudgetAccountRead("ba-new", "New Checking", amount(0))) else budget
        }
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(gained)

        slice.connect.chooseBudgets((slice.connect.readBudgets() as BudgetsRead.Listed).budgets, setOf("budget-household"))

        assertTrue(slice.copyStore.periodReadOwed(budget("Household").id))
        assertNull(slice.firstUploadMatchingStore.checks.single().comparedAt)
        assertEquals(ConfirmOutcome.NotCompared, start.confirm())
    }

    // ---- The review of phase C3: Budgets stored as not served during a First Upload Matching -----------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016", "BR-019"])
    @DisplayName("BR-016, BR-019 (review C3): while a First Upload Matching is open, a longer read period owes the read of every Budget read, served or not, and its Comparison must run again; once confirmed, a Budget stored as not served owes no read of its read period, and a longer period opens a First Upload Matching of its own (S-B-104)")
    fun aBudgetStoredAsNotServedOwesNoPeriodReadAfterwards() = runTest {
        ready(served = setOf("budget-household"))
        checking()
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(ExampleData.budgetsRead() + elsewhereBudget())
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        toConfirm()
        val old = budget("Old Household")
        assertFalse(old.served)

        slice.generalSettings.change(NumberSetting.FileUploadWindow, 120)

        assertTrue(slice.copyStore.periodReadOwed(old.id))
        assertTrue(slice.copyStore.periodReadOwed(budget("Household").id))
        assertNull(slice.firstUploadMatchingStore.checks.single().comparedAt, "the Comparison read a shorter period")
        assertEquals(ConfirmOutcome.NotCompared, start.confirm())
        toConfirm()
        assertFalse(slice.copyStore.periodReadOwed(old.id))
        assertInstanceOf(ConfirmOutcome.Confirmed::class.java, start.confirm())

        slice.generalSettings.change(NumberSetting.FileUploadWindow, 150)

        // S-B-104: once confirmed, a longer read period opens a First Upload Matching of its own, every cursor removed; nothing is owed by a Budget not served.
        assertFalse(slice.copyStore.periodReadOwed(old.id))
        assertEquals(listOf(FirstUploadMatchingCause.ReadPeriodLengthened), slice.firstUploadMatchingStore.openChecks().map { it.cause })
        assertTrue(slice.copyStore.cursors.isEmpty())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016", "BR-019"])
    @DisplayName("BR-019 (review C3): a Budget not served that still owes a read of its read period when First Upload Matching is confirmed owes none afterwards")
    fun theConfirmationLeavesNoReadOwedByABudgetNotServed() = runTest {
        ready(served = setOf("budget-household"))
        checking()
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(ExampleData.budgetsRead() + elsewhereBudget())
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        toConfirm()
        val old = budget("Old Household")
        // Owed and not read, as a Budget the Budget App no longer lists is (UC-008 BR-006); planted, since owing it now would undo the Comparison.
        slice.copyStore.periodOwed += old.id

        assertInstanceOf(ConfirmOutcome.Confirmed::class.java, start.confirm())

        assertFalse(slice.copyStore.periodReadOwed(old.id))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016", "BR-019"])
    @DisplayName("UC-013, UC-003 BR-016 (review C3): a Budget stored as not served during a First Upload Matching, served again, brings its Budget Accounts as not kept by hand, and owes the read of its read period, so that its next read brings every earlier transaction of the period")
    fun aBudgetServedAgainBringsItsBudgetAccountsNotKeptByHand() = runTest {
        ready(served = setOf("budget-household"))
        checking()
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(ExampleData.budgetsRead() + elsewhereBudget())
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        toConfirm()
        assertInstanceOf(ConfirmOutcome.Confirmed::class.java, start.confirm())
        val old = budget("Old Household")
        assertNotNull(slice.copyStore.changeCursorOf(old.id))

        val listed = (slice.connect.readBudgets() as BudgetsRead.Listed).budgets
        slice.connect.chooseBudgets(listed, setOf("budget-household", "budget-old"))

        val served = budget("Old Household")
        assertTrue(served.served)
        assertEquals(listOf("Old Checking"), served.budgetAccounts.map { it.name })
        assertTrue(served.budgetAccounts.none { it.manuallyKept })
        assertTrue(slice.copyStore.periodReadOwed(old.id))
        assertNotEquals(true, slice.copyStore.periodReadOwed(budget("Summer House").id))
    }
}
