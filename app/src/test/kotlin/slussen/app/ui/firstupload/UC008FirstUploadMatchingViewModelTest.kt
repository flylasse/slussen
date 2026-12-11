package slussen.app.ui.firstupload

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import slussen.app.ui.MainDispatcherExtension
import slussen.app.ui.UiFixture
import slussen.app.ui.overview.OverviewViewModel
import slussen.core.connection.PairOutcome
import slussen.core.firstupload.FirstUploadMatchingTone
import slussen.core.port.BankAccountType
import slussen.core.port.BankChoice
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.FirstUploadMatchingCause
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import java.time.Duration

/**
 * The First Upload Matching screen (UC-008 A9, `first-upload-matching.html`) on the fakes of `:testing`: each state of
 * the mockup, every action's state at its own control before it sends anything and its answer in the same place, a
 * failure as an answer, never a crash (NFR-023). Invented data only (C-005).
 */
@ExtendWith(MainDispatcherExtension::class)
@DisplayName("UC-008: Check Import Status, the First Upload Matching screen")
class UC008FirstUploadMatchingViewModelTest {
    private val fixture = UiFixture()
    private val slice = fixture.slice
    private val app = ExampleData.BUDGET_APP_NAME
    private val failing = mutableSetOf<String>()

    /** Household and Summer House served, Kestrel Checking added into Household; every read answers nothing new, or fails for [failing]. */
    private fun household(): Long = runBlocking {
        slice.enterCredentials()
        val listed = ExampleData.budgetsRead().map { budget ->
            BudgetToServe(budget.reference, budget.name, budget.currency, budget.budgetAccounts.map { BudgetAccountToStore(it.reference, it.name, it.balance) })
        }
        slice.connectionStore.serveBudgets(listed, setOf("budget-household", "budget-summer"), slice.clock.instant())
        val bank = slice.connectionStore.bankNamed("Kestrel Bank").id
        slice.offeredStore.replaceOffered(slice.feedsId, null, listOf(ExampleData.offered("acct-4410", "CHK", "checking", USD, "4410", null, bank, slice.clock.instant())))
        val checking = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == "Checking" }.id
        val added = slice.connect.add(slice.offeredStore.offered().single().id, checking, "Kestrel Checking", BankAccountType.Checking, BankChoice.Known(bank), null) as PairOutcome.Added
        slice.budgetApp.reader.changesAnswer = { asked ->
            if (asked.budgetReference in failing) ReadResult.TransientFailure(FailureKind.ServiceUnavailable) else ReadResult.Answered(ChangeSet(emptyList(), ChangeCursor("c")))
        }
        added.bankAccountId
    }

    private fun opened(vararg causes: FirstUploadMatchingCause) = runBlocking {
        causes.forEach { slice.firstUploadMatchingStore.openCheck(it, slice.clock.instant().minus(Duration.ofHours(1))) }
    }

    private fun screen() = FirstUploadMatchingViewModel(fixture.services).also { it.load() }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9, BR-009 (first-upload-matching.html, the open states): the screen names the cause, shows the explanation and reason line in the tone of the cause, offers Compare now as step 1, and says that the confirmation is available after it")
    fun theOpenScreenOffersTheComparisonFirst() {
        household()
        opened(FirstUploadMatchingCause.RestoredBackup)

        val ui = screen().state.value!!

        assertEquals("Restored from a backup", ui.subtitle)
        val notice = ui.notice!!
        assertEquals(FirstUploadMatchingTone.Caution, notice.tone)
        assertEquals(
            listOf("Slussen was restored from a backup. It may have uploaded transactions after the backup was made that its records no longer show."),
            notice.reasons,
        )
        assertTrue(notice.explanation.endsWith("A transaction you deleted in $app after Slussen had uploaded it may come back there once, waiting for your approval; delete it again."))
        assertEquals("Not done since First Upload Matching started.", ui.compareLine)
        assertEquals(StepButtonUi("Compare now", enabled = true, running = false), ui.compareButton)
        assertEquals(emptyList<BudgetComparedUi>(), ui.budgets)
        assertNull(ui.statement)
        assertEquals(StepButtonUi("Confirm First Upload Matching", enabled = false, running = false), ui.confirmButton)
        assertEquals("Available after step 1.", ui.confirmLine)
        assertNull(ui.closed)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 (first-upload-matching.html, each cause): a new installation is plain information, a last good copy a caution, and several causes are each named once")
    fun eachCauseIsNamed() {
        household()
        opened(FirstUploadMatchingCause.NewInstallation)
        assertEquals("New installation", screen().state.value!!.subtitle)
        assertEquals(FirstUploadMatchingTone.Information, screen().state.value!!.notice!!.tone)

        opened(FirstUploadMatchingCause.LastGoodCopy)

        assertEquals("New installation · Started from the last good copy", screen().state.value!!.subtitle)
        assertEquals(FirstUploadMatchingTone.Caution, screen().state.value!!.notice!!.tone)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 steps 1-2 (first-upload-matching.html, comparing and confirming): Compare now shows that it compares every Budget at its control before anything is read, then each Budget's read with what the Budget App already holds, what would be uploaded and what needs a decision, and makes the confirmation available")
    fun compareShowsItsStateThenTheResult() {
        household()
        opened(FirstUploadMatchingCause.NewInstallation)
        val viewModel = screen()
        var seen: FirstUploadMatchingScreenUi? = null
        slice.budgetApp.reader.changesAnswer = { _ ->
            if (seen == null) seen = viewModel.state.value
            ReadResult.Answered(ChangeSet(emptyList(), ChangeCursor("c")))
        }

        viewModel.compare()

        assertEquals(StepButtonUi("Comparing…", enabled = false, running = true), seen!!.compareButton)
        assertEquals("Comparing every Budget with $app…", seen!!.compareLine)
        assertFalse(seen!!.confirmButton.enabled)
        val ui = viewModel.state.value!!
        val time = fixture.services.formats.time(slice.clock.instant())
        assertEquals("Compared with every Budget $app lists at $time.", ui.compareLine)
        assertEquals(
            listOf("Household" to "Read $time · already in $app 0 · Eligible 0 · waiting for a decision 0", "Summer House" to "Read $time · already in $app 0 · Eligible 0 · waiting for a decision 0"),
            ui.budgets.map { it.name to it.line },
        )
        assertEquals("I have looked at the result and checked $app.", ui.statement)
        assertFalse(ui.acknowledged)
        assertEquals(StepButtonUi("Confirm First Upload Matching", enabled = false, running = false), ui.confirmButton, "enabled once the acknowledgement is ticked")
        assertNull(ui.confirmLine)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 1 (first-upload-matching.html, a Budget could not be read): the answer names the Budget, says that First Upload Matching stays open and to try again later, at the Compare control; the confirmation stays unavailable")
    fun aBudgetThatCannotBeReadIsAnsweredAtTheControl() {
        household()
        opened(FirstUploadMatchingCause.RestoredBackup)
        failing += "budget-summer"
        val viewModel = screen()

        viewModel.compare()

        val ui = viewModel.state.value!!
        assertEquals("$app could not be read for Summer House · First Upload Matching stays open · try again later", ui.compareLine)
        assertEquals(StepButtonUi("Compare now", enabled = true, running = false), ui.compareButton)
        assertFalse(ui.confirmButton.enabled)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"], requirements = ["NFR-023"])
    @DisplayName("A9 step 1, NFR-023: a Comparison whose conclusions cannot be stored is answered at the Compare control, never a crash; First Upload Matching stays open")
    fun aComparisonThatCannotBeStoredIsAnswered() {
        household()
        opened(FirstUploadMatchingCause.NewInstallation)
        slice.copyStore.failsToConclude = true
        val viewModel = screen()

        viewModel.compare()

        assertEquals(
            "Not compared: Slussen could not use the data stored on this device; First Upload Matching stays open. Try again.",
            viewModel.state.value!!.compareLine,
        )
        assertTrue(runBlocking { slice.firstUploadMatching.uploadsWait() })
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 steps 3-5 (first-upload-matching.html, closed): Confirm First Upload Matching shows that it confirms at its control, then that it is confirmed and Uploads are available again; the Overview no longer shows it")
    fun confirmClosesIt() {
        household()
        opened(FirstUploadMatchingCause.NewInstallation)
        val viewModel = screen()
        viewModel.compare()
        viewModel.acknowledge(true)
        var seen: StepButtonUi? = null
        slice.firstUploadMatchingStore.beforeConfirm = { seen = viewModel.state.value!!.confirmButton }

        viewModel.confirm()

        assertEquals(StepButtonUi("Confirming…", enabled = false, running = true), seen)
        val ui = viewModel.state.value!!
        assertEquals("First Upload Matching confirmed · Uploads available again", ui.closed)
        assertNull(ui.notice)
        assertFalse(runBlocking { slice.firstUploadMatching.uploadsWait() })
        assertNull(OverviewViewModel(fixture.services).also { it.load() }.state.value!!.firstUploadMatching)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"], requirements = ["NFR-023"])
    @DisplayName("A9 step 4, NFR-023: a confirmation that cannot be stored is answered at the Confirm control; First Upload Matching stays open and can be confirmed again")
    fun aConfirmationThatCannotBeStoredIsAnswered() {
        household()
        opened(FirstUploadMatchingCause.NewInstallation)
        val viewModel = screen()
        viewModel.compare()
        viewModel.acknowledge(true)
        slice.firstUploadMatchingStore.failsToConfirm = true

        viewModel.confirm()

        val ui = viewModel.state.value!!
        assertEquals("Not confirmed: the confirmation could not be stored; First Upload Matching stays open. Try again.", ui.confirmLine)
        assertEquals(StepButtonUi("Confirm First Upload Matching", enabled = true, running = false), ui.confirmButton)
        assertNull(ui.closed)
        assertTrue(runBlocking { slice.firstUploadMatching.uploadsWait() })
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 (first-upload-matching.html, closed): with none open the screen says that Uploads do not wait for First Upload Matching, and offers nothing to compare or confirm")
    fun noneOpen() {
        household()

        val ui = screen().state.value!!

        assertEquals("No First Upload Matching is open · Uploads do not wait for it", ui.closed)
        assertFalse(ui.compareButton.enabled)
        assertFalse(ui.confirmButton.enabled)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"], requirements = ["NFR-023"])
    @DisplayName("A9, NFR-023: a screen whose stored data cannot be read says so, with Try again, never a crash")
    fun aScreenThatCannotBeReadSaysSo() {
        household()
        opened(FirstUploadMatchingCause.NewInstallation)
        slice.firstUploadMatchingStore.failsToRead = true

        val viewModel = screen()

        assertNull(viewModel.state.value)
        assertEquals(
            "First Upload Matching could not be shown: the data stored on this device could not be read, and nothing was changed. Tap Try again.",
            viewModel.notOpened.value,
        )
    }

    // ---- The review of phase C4 -------------------------------------------------------------------------------------

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 3 (review C4 item 5, first-upload-matching.html#confirming): the acknowledgement is a control the Operator ticks; until it is ticked the confirmation is not enabled and a tap confirms nothing; unticked again, it is disabled again")
    fun theAcknowledgementIsTickedBeforeTheConfirmation() {
        household()
        opened(FirstUploadMatchingCause.NewInstallation)
        val viewModel = screen()
        viewModel.compare()

        viewModel.confirm()
        assertTrue(runBlocking { slice.firstUploadMatching.uploadsWait() }, "a tap without the tick confirms nothing")

        viewModel.acknowledge(true)
        assertTrue(viewModel.state.value!!.acknowledged)
        assertTrue(viewModel.state.value!!.confirmButton.enabled)
        viewModel.acknowledge(false)
        assertFalse(viewModel.state.value!!.confirmButton.enabled)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 1 (review C4 item 5, first-upload-matching.html#comparing): while it compares, each Budget is shown as read, being read or waiting, at the Compare control")
    fun eachBudgetIsShownAsItIsRead() {
        household()
        opened(FirstUploadMatchingCause.NewInstallation)
        val viewModel = screen()
        var seen: List<String>? = null
        slice.budgetApp.reader.changesAnswer = { asked ->
            if (asked.budgetReference == "budget-summer") seen = viewModel.state.value!!.progress
            ReadResult.Answered(ChangeSet(emptyList(), ChangeCursor("c")))
        }

        viewModel.compare()

        assertEquals(listOf("Household read", "Summer House reading", "Care Fund waiting"), seen)
        assertEquals(emptyList<String>(), viewModel.state.value!!.progress)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 steps 1-3 (review C4 item 1): Compare again that fails is answered at its control also after a complete Comparison, the time shown stays that of the last complete one, each Budget counts what is not compared yet, and the confirmation is not enabled while any is")
    fun aTransactionNotComparedYetIsCountedAndStopsTheConfirmation() {
        val checking = household()
        opened(FirstUploadMatchingCause.RestoredBackup)
        val viewModel = screen()
        viewModel.compare()
        val time = fixture.services.formats.time(slice.clock.instant())
        slice.importStatusStore.bankTransactions += slussen.core.port.StoredBankTransaction(
            id = 9001, bankAccountId = checking, stableReference = "TX-LATER", referenceKind = slussen.core.port.StableReferenceKind.Supplied,
            occurrenceNumber = 1, importIdentifier = "SLS2-${"b".repeat(26)}", bookedDate = java.time.LocalDate.of(2026, 10, 14), amount = ExampleData.amount(-42),
            currency = USD, payee = "PLANTED-PAYEE", memo = null, firstSeenAt = slice.clock.instant(), status = null, transferId = null,
        )
        failing += "budget-household"
        slice.clock.advance(Duration.ofMinutes(10))
        viewModel.acknowledge(true)

        viewModel.compare()

        val ui = viewModel.state.value!!
        assertEquals("$app could not be read for Household · First Upload Matching stays open · try again later", ui.compareLine)
        assertEquals("Compared with every Budget $app lists at $time.", ui.comparedLine)
        assertTrue(ui.budgets.single { it.name == "Household" }.line.endsWith(" · not compared yet 1"))
        assertFalse(ui.confirmButton.enabled)
        assertEquals("1 transaction is not compared yet · compare again before you confirm", ui.confirmLine)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 1 (review C4 item 4): when only a Budget Slussen does not serve cannot be read, the answer names it as one Slussen does not serve")
    fun aBudgetNotServedThatCannotBeReadIsNamedAsSuch() {
        household()
        opened(FirstUploadMatchingCause.NewInstallation)
        failing += "budget-care"
        val viewModel = screen()

        viewModel.compare()

        assertEquals(
            "$app could not be read for Care Fund, a Budget Slussen does not serve · First Upload Matching stays open · try again later",
            viewModel.state.value!!.compareLine,
        )
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"], requirements = ["NFR-023"])
    @DisplayName("A9 step 4, NFR-023 (review C4 item 2): a confirmation whose storage fails before the operation is admitted is answered at the Confirm control, never a crash")
    fun aConfirmationThatFailsBeforeItIsAdmittedIsAnswered() {
        household()
        opened(FirstUploadMatchingCause.NewInstallation)
        val viewModel = screen()
        viewModel.compare()
        viewModel.acknowledge(true)
        slice.coordinatorStore.failsToRead = true

        viewModel.confirm()

        assertEquals("Not confirmed: the confirmation could not be stored; First Upload Matching stays open. Try again.", viewModel.state.value!!.confirmLine)
        slice.coordinatorStore.failsToRead = false
        assertTrue(runBlocking { slice.firstUploadMatching.uploadsWait() })
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A8: First Upload Matching Open", businessRules = ["BR-009"])
    @DisplayName("A8, BR-009 (S-B-104): a First Upload Matching a longer read period opened names its cause and its reason line, as plain information, on its screen and on the Overview")
    fun aLongerReadPeriodIsNamedAsTheCause() {
        household()
        opened(FirstUploadMatchingCause.ReadPeriodLengthened)
        val line = "The period Slussen reads from $app became longer. The days added may hold transactions uploaded before that " +
            "Slussen's records do not show."

        val ui = screen().state.value!!

        assertEquals("Read period lengthened", ui.subtitle)
        assertEquals(listOf(line), ui.notice!!.reasons)
        assertEquals(FirstUploadMatchingTone.Information, ui.notice!!.tone)
        assertEquals(listOf(line), OverviewViewModel(fixture.services).also { it.load() }.state.value!!.firstUploadMatching!!.reasons)
    }
}
