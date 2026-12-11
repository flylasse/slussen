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
import slussen.core.comparison.BudgetProgress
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
 * First Upload Matching completed (UC-008 A9 with BR-009; UC-006 BR-017; ADR-002 §3 O-12, §6 step 5; UC-003 BR-016,
 * BR-019), through the core's entry functions on the fakes of `:testing`: the action "Start First Upload Matching" compares
 * every Budget the Budget App lists, shows per Budget what the Budget App already holds, what would be uploaded and what
 * needs a decision, and the Operator's confirmation closes every open First Upload Matching once that Comparison ran.
 * The causes, each from its start, are in `UC008FirstUploadMatchingCausesTest` of `:persistence`. Nothing is written to
 * the Budget App (phase C5b). Every name, amount and identifier is invented (C-005).
 */
@DisplayName("UC-008: Check Import Status, A9 Operator Confirms First Upload Matching")
class UC008FirstUploadMatchingTest : FirstUploadMatchingFixture() {
    // ---- UC-006 BR-017, BR-009: nothing is confirmed before the Comparison ------------------------------------------------

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9, BR-009, UC-006 BR-017: an open First Upload Matching awaits its Comparison; the confirmation is refused before it, nothing is stored or recorded, and Uploads wait")
    fun nothingIsConfirmedBeforeTheComparison() = runTest {
        ready()
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)

        val step = assertInstanceOf(FirstUploadMatchingStep.AwaitsComparison::class.java, start.step())
        assertEquals(listOf(FirstUploadMatchingCause.NewInstallation), step.notice.causes)
        assertEquals(ConfirmOutcome.NotCompared, start.confirm())

        assertNull(slice.firstUploadMatchingStore.checks.single().confirmedAt)
        assertTrue(slice.firstUploadMatching.uploadsWait())
        assertTrue(slice.journalRecorder.entries.none { "First Upload Matching" in it.details })
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9: without an open First Upload Matching there is nothing to start or confirm, and Uploads do not wait for one")
    fun noneOpen() = runTest {
        ready()
        assertEquals(FirstUploadMatchingStep.NoneOpen, start.step())
        assertEquals(ConfirmOutcome.NoneOpen, start.confirm())
        assertFalse(slice.firstUploadMatching.uploadsWait())
    }

    // ---- A9 steps 1-2 ---------------------------------------------------------------------------------------------------

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 steps 1-2, UC-003 BR-019: Start First Upload Matching reads every Budget the Budget App lists, served or not, and shows for each served Budget its read, what the Budget App already holds, what would be uploaded and what needs a decision")
    fun theComparisonReadsEveryListedBudgetAndShowsTheResult() = runTest {
        ready()
        val checking = checking()
        val already = stored(checking, "TX-1", oct12, amount(-20))
        val new = stored(checking, "TX-2", oct12, amount(-35))
        val typed = stored(checking, "TX-3", oct13, amount(-48))
        answers["budget-household"] = listOf(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier(checking, "TX-1")),
            read("ynab-typed", oct13, amount(-48)),
        )
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(ExampleData.budgetsRead() + elsewhereBudget())
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        slice.clock.advance(Duration.ofMinutes(5))

        val step = toConfirm()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(already))
        assertEquals(TransactionStatus.New, status(new))
        // UC-003 BR-006: while a First Upload Matching is open, a match for a Typed Entry waits for the Operator.
        assertEquals(TransactionStatus.NeedsReview, status(typed))
        assertEquals(listOf("budget-care", "budget-household", "budget-old", "budget-summer"), slice.budgetApp.reader.changeReads.map { it.budgetReference }.distinct().sorted())
        assertEquals(slice.clock.instant(), step.comparedAt)
        assertEquals(listOf("Household", "Summer House", "Care Fund"), step.budgets.map { it.name })
        val household = step.budgets.single { it.name == "Household" }
        assertEquals(BudgetCompared(household.budgetId, "Household", slice.clock.instant(), alreadyInBudgetApp = 1, eligible = 1, waitingForDecision = 1), household)
        assertTrue(slice.firstUploadMatching.uploadsWait(), "Uploads wait until the Operator confirms")
        assertEquals(step, start.step(), "the result is shown again from stored data, without reading again")
        assertEquals(0, slice.budgetApp.writer.calls)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 1, UC-003 BR-019: when a Budget cannot be read, First Upload Matching stays open, the answer names that Budget, and the confirmation is refused; a later Comparison that reads every Budget makes it possible")
    fun aBudgetThatCannotBeReadKeepsItOpen() = runTest {
        ready()
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.RestoredBackup, now)
        failing += "budget-summer"

        val outcome = assertInstanceOf(CompareOutcome.NotEveryBudgetRead::class.java, start.compare())

        assertEquals(listOf("Summer House"), outcome.notRead)
        assertNull(slice.firstUploadMatchingStore.checks.single().comparedAt)
        assertInstanceOf(FirstUploadMatchingStep.AwaitsComparison::class.java, start.step())
        assertEquals(ConfirmOutcome.NotCompared, start.confirm())

        failing.clear()
        toConfirm()
        assertInstanceOf(ConfirmOutcome.Confirmed::class.java, start.confirm())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 1, UC-014 BR-005: without the Budget App's credentials nothing is read, First Upload Matching stays open, and the answer says the credentials are missing")
    fun withoutCredentialsNothingIsRead() = runTest {
        ready(served = setOf("budget-household"), credentials = false)
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        val reads = slice.budgetApp.reader.budgetReads

        assertEquals(CompareOutcome.CredentialsMissing, start.compare())
        assertEquals(reads, slice.budgetApp.reader.budgetReads)
        assertNull(slice.firstUploadMatchingStore.checks.single().comparedAt)
    }

    // ---- A9 steps 3-4 ---------------------------------------------------------------------------------------------------

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 steps 3-4, BR-009, ADR-002 §3 O-12: one confirmation closes every open First Upload Matching once the Comparison ran, records it in the Decision Journal, and Uploads no longer wait; nothing is written to the Budget App")
    fun oneConfirmationClosesEveryOpenOne() = runTest {
        ready()
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.RestoredBackup, now)
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        toConfirm()
        slice.clock.advance(Duration.ofMinutes(2))

        val confirmed = assertInstanceOf(ConfirmOutcome.Confirmed::class.java, start.confirm())

        assertEquals(listOf(FirstUploadMatchingCause.RestoredBackup, FirstUploadMatchingCause.NewInstallation), confirmed.causes)
        assertTrue(slice.firstUploadMatchingStore.checks.all { it.confirmedAt == slice.clock.instant() })
        assertFalse(slice.firstUploadMatching.uploadsWait())
        assertNull(slice.firstUploadMatching.notice())
        assertEquals(FirstUploadMatchingStep.NoneOpen, start.step())
        val entry = slice.journalRecorder.entries.single { "First Upload Matching" in it.details }
        assertEquals(JournalEventKind.OperatorDecision, entry.eventKind)
        assertEquals(0, slice.budgetApp.writer.calls)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 4, ADR-002 §3 O-12: a First Upload Matching opened after the Comparison ran has no compared_at, so the confirmation is refused and none is closed: all or nothing")
    fun oneOpenedAfterTheComparisonStopsTheConfirmation() = runTest {
        ready()
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        toConfirm()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.LastGoodCopy, now.plusSeconds(60))

        assertEquals(ConfirmOutcome.NotCompared, start.confirm())
        assertTrue(slice.firstUploadMatchingStore.checks.all { it.confirmedAt == null })
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 4, NFR-023: a confirmation that cannot be stored closes none and says so; nothing is recorded")
    fun aConfirmationThatCannotBeStoredClosesNone() = runTest {
        ready()
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        toConfirm()
        slice.firstUploadMatchingStore.failsToConfirm = true

        assertEquals(ConfirmOutcome.NotStored, start.confirm())
        assertTrue(slice.firstUploadMatching.uploadsWait())
        assertTrue(slice.journalRecorder.entries.none { "First Upload Matching confirmed" in it.details })
    }

    // ---- The review of phase C4 -------------------------------------------------------------------------------------

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 steps 1-3, BR-009 (review C4 item 1): after a complete Comparison, a Bank Transaction stored later whose read failed stays not compared yet; Compare again answers its failure, the result counts it for its Budget, and the confirmation is refused until a Comparison gives it a status")
    fun aBankTransactionNotComparedYetStopsTheConfirmation() = runTest {
        ready()
        val checking = checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.RestoredBackup, now)
        toConfirm()
        val firstComparedAt = slice.firstUploadMatchingStore.checks.single().comparedAt
        val later = stored(checking, "TX-LATER", oct13, amount(-42))
        failing += "budget-household"
        slice.clock.advance(Duration.ofMinutes(5))

        val outcome = assertInstanceOf(CompareOutcome.NotEveryBudgetRead::class.java, start.compare())

        assertEquals(listOf("Household"), outcome.notRead)
        assertNull(status(later))
        val step = assertInstanceOf(FirstUploadMatchingStep.ToConfirm::class.java, start.step())
        assertEquals(firstComparedAt, step.comparedAt, "the time of the last complete Comparison")
        assertEquals(1, step.budgets.single { it.name == "Household" }.notComparedYet)
        assertEquals(ConfirmOutcome.NotEveryTransactionCompared(1), start.confirm())
        assertTrue(slice.firstUploadMatching.uploadsWait())

        failing.clear()
        slice.clock.advance(Duration.ofMinutes(5))
        val compared = toConfirm()
        assertEquals(slice.clock.instant(), compared.comparedAt, "a later complete Comparison gives its time")
        assertEquals(0, compared.budgets.single { it.name == "Household" }.notComparedYet)
        assertInstanceOf(ConfirmOutcome.Confirmed::class.java, start.confirm())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 1 (review C4 item 4): when only a Budget Slussen does not serve cannot be read, the answer names it as a Budget not served, and First Upload Matching stays open")
    fun aBudgetNotServedThatCannotBeReadIsNamed() = runTest {
        ready(served = setOf("budget-household"))
        checking()
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(ExampleData.budgetsRead() + elsewhereBudget())
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        failing += "budget-old"

        val outcome = assertInstanceOf(CompareOutcome.NotEveryBudgetRead::class.java, start.compare())

        assertEquals(emptyList<String>(), outcome.notRead)
        assertEquals(listOf("Old Household"), outcome.notServed)
        assertNull(slice.firstUploadMatchingStore.checks.single().comparedAt)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"], requirements = ["NFR-023"])
    @DisplayName("A9 step 4, NFR-023 (review C4 item 2): a confirmation whose storage fails before the operation is admitted is answered as not stored, never thrown")
    fun aStorageThatFailsBeforeTheConfirmationIsAnswered() = runTest {
        ready()
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        toConfirm()
        slice.coordinatorStore.failsToRead = true

        assertEquals(ConfirmOutcome.NotStored, start.confirm())
        assertEquals(CompareOutcome.NotStored, start.compare())
        slice.coordinatorStore.failsToRead = false
        assertTrue(slice.firstUploadMatching.uploadsWait())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 1 (review C4 item 5, first-upload-matching.html#comparing): while it compares, each Budget is shown as read, being read or waiting")
    fun eachBudgetIsShownAsItIsRead() = runTest {
        ready()
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        val seen = mutableListOf<List<BudgetProgress>>()
        slice.budgetApp.reader.changesAnswer = { _ ->
            seen += slice.comparison.progress.value
            ReadResult.Answered(ChangeSet(emptyList(), ChangeCursor("c-${cursor++}")))
        }

        toConfirm()

        assertEquals(
            listOf(BudgetProgress("Household", BudgetProgress.State.Reading), BudgetProgress("Summer House", BudgetProgress.State.Waiting), BudgetProgress("Care Fund", BudgetProgress.State.Waiting)),
            seen.first(),
        )
        assertEquals(
            listOf(BudgetProgress("Household", BudgetProgress.State.Read), BudgetProgress("Summer House", BudgetProgress.State.Read), BudgetProgress("Care Fund", BudgetProgress.State.Reading)),
            seen.last(),
        )
        assertEquals(emptyList<BudgetProgress>(), slice.comparison.progress.value, "nothing is shown once it has ended")
    }
}
