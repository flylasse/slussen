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
import slussen.core.upload.Confirmation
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
 * The Upload screens (UC-006; `upload-plan.html`, `upload-outcome.html`) on the fakes of `:testing`: the read before the
 * plan, the plan as the Operator confirms it, leaving and cancelling, the one confirmation that a second tap cannot repeat, the
 * writing that leaving does not cancel, the outcome in words that are true, and the outcome read back. Every action shows
 * its state at its own control before it sends anything, and a failure is an answer, never a crash (NFR-023). Invented
 * data only (C-005).
 */
@ExtendWith(MainDispatcherExtension::class)
@DisplayName("UC-006: Upload to the Budget App, the Upload screens")
class UC006UploadToTheBudgetAppViewModelTest : UploadScreensFixture() {
    // ---- Step 2, A13 to A15: the read before the plan ---------------------------------------------------------------

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-018"])
    @DisplayName("Step 2 (#reading): Review Upload Plan shows at once that it reads the Budget App, compares and then prepares, before the read is answered")
    fun theReadIsShownBeforeThePlan() {
        grocer()
        val viewModel = screen()
        var seen: UploadStage? = null
        val answer = slice.budgetApp.reader.changesAnswer
        slice.budgetApp.reader.changesAnswer = { asked ->
            if (seen == null) seen = viewModel.state.value?.stage
            answer(asked)
        }

        viewModel.opened()

        assertEquals(UploadStage.Reading(listOf("Reading $app", "Compare", "Upload Plan")), seen)
        assertTrue(viewModel.stage() is UploadStage.Awaiting)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A15: Budget App Cannot Be Read Before the Plan")
    @DisplayName("A15 (#read-failed): a read that fails prepares no plan, says nothing was written and offers to ask again; refused credentials offer to enter them again")
    fun aFailedReadPreparesNoPlan() {
        grocer()
        failing += "budget-household"

        val failed = screen().opened().stage() as UploadStage.NoPlan

        assertEquals("No Upload Plan · $app could not be read", failed.headline)
        assertTrue(failed.detail!!.contains("Nothing was written."))
        assertEquals(listOf(UploadAction.TryAgain), failed.actions)
        assertNull(openPlan())

        failing.clear()
        refusesCredentials = true
        val refused = screen().opened().stage() as UploadStage.NoPlan
        assertEquals("No Upload Plan · credentials refused", refused.headline)
        assertEquals(listOf(UploadAction.EnterCredentials), refused.actions)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A13: First Upload Matching Open", businessRules = ["BR-017"])
    @DisplayName("A13 (#recovery): while First Upload Matching is open no plan is prepared; the explanation and reason line are shown with Start First Upload Matching")
    fun firstUploadMatchingHoldsThePlanBack() {
        grocer()
        runBlocking { slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.RestoredBackup, slice.clock.instant().minus(Duration.ofHours(1))) }

        val held = screen().opened().stage() as UploadStage.NoPlan

        assertEquals("No Upload Plan · Uploads wait for First Upload Matching", held.headline)
        assertNotNull(held.firstUploadMatching)
        assertEquals(listOf(UploadAction.StartFirstUploadMatching), held.actions)
        assertTrue(slice.budgetApp.reader.changeReads.isEmpty())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A1: Nothing to Upload")
    @DisplayName("A1 (#nothing-to-upload): nothing eligible prepares no plan and says so, with what waits for a decision")
    fun nothingToUpload() {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        stored(checking, null, -12_000, payee = "Card purchase")

        val nothing = screen().opened().stage() as UploadStage.NoPlan

        assertEquals("Nothing to upload", nothing.headline)
        assertEquals("1 transaction waits for your decision; it stays out of every Upload Plan until you decide.", nothing.detail)
        assertNull(openPlan())
    }

    // ---- Step 3: the plan as the Operator confirms it --------------------------------------------------------------

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002", "BR-016"])
    @DisplayName("Step 3 (#awaiting): money first, the counts, the Budget and its Budget Accounts, whether they arrive Cleared, the expiry, and each entry under its Budget Account")
    fun thePlanShowsMoneyFirst() {
        grocer()

        val plan = screen().opened().awaiting().plan

        assertEquals("Household", plan.title)
        assertEquals("0.00", plan.inflow)
        assertEquals("−42.50", plan.outflow)
        assertEquals(listOf("1" to "Transactions", "1" to "New", "0" to "Match a Typed Entry"), plan.counts)
        assertEquals("Household · Checking", plan.scope)
        assertEquals("Arrive Cleared", plan.cleared)
        assertEquals("Expiry 14:10", plan.expiry)
        assertEquals(listOf(PlanGroupUi("Checking", 1, "−42.50", listOf(PlanLineUi("10-14", "Corner Grocer", null, "−42.50", "New")))), plan.groups)
        assertNull(plan.rebuilt)
        assertTrue(plan.notes.any { it.contains("waiting for your approval") }, plan.notes.toString())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002"])
    @DisplayName("BR-002 (#awaiting): a plan covers the whole Budget and names it with every Budget Account it writes to")
    fun aPlanOfTheWholeBudget() {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        stored(checking, "grocer-1", -42_500)
        stored(bankAccount("Kestrel Savings", "Reserve Savings"), "deposit-1", 10_000, payee = "Deposit")

        val plan = screen().opened().awaiting().plan

        assertEquals("Household", plan.title)
        assertEquals("Household · Checking, Reserve Savings", plan.scope)
        assertEquals(listOf("Checking", "Reserve Savings"), plan.groups.map { it.name })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-016"])
    @DisplayName("BR-016 (#cleared-off): with Upload as Cleared off when the plan was prepared, they arrive uncleared and no counterpart is cleared")
    fun clearedOff() {
        grocer()
        slice.settings.settings = slice.settings.settings.copy(uploadAsCleared = false)

        val plan = screen().opened().awaiting().plan

        assertEquals("Arrive uncleared", plan.cleared)
        assertEquals("Counterparts Cleared: none", plan.counterparts)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-015"])
    @DisplayName("BR-015: a payee longer than the Budget App accepts is shown as sent, shortened, and the entry says so")
    fun aShortenedPayeeIsShownAsSent() {
        fixture = UiFixture(budgetAppProfile = FakeBudgetApp.PROFILE.copy(payeeMaxLength = 8))
        grocer()

        val entry = screen().opened().awaiting().plan.groups.single().transactions.single()

        assertEquals("Corner G", entry.payee)
        assertEquals("payee shortened to 8 characters", entry.detail)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-019"])
    @DisplayName("A3 (#rebuilt): a decision taken while the plan is shown replaces it; the screen follows the new plan with its new expiry, and leaving then discards the new one")
    fun theScreenFollowsTheReplacingPlan() {
        val grocer = grocer()
        val doubt = stored(grocer.bankAccountId, null, -2_500, payee = "Card purchase")
        val viewModel = screen().opened()
        val first = viewModel.awaiting().plan
        assertEquals(listOf("Card purchase"), first.waiting.map { it.payee })
        assertEquals("Needs Review", first.waiting.single().status)
        slice.clock.advance(Duration.ofMinutes(3))

        runBlocking { slice.review.decide(doubt.id, ReviewChoice.ImportAnyway) }

        val rebuilt = viewModel.awaiting().plan
        assertTrue(rebuilt.planId != first.planId)
        assertEquals("Rebuilt · expires 14:13", rebuilt.rebuilt)
        assertEquals(2, rebuilt.groups.single().transactions.size)
        viewModel.left()
        assertNull(openPlan())
    }

    // ---- A2, A4, BR-019: cancelling, leaving, expiring -------------------------------------------------------------

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-005"])
    @DisplayName("A2 (#cancelled): Cancel shows its state at once, discards the plan, writes nothing and ends the pause")
    fun cancelWritesNothing() {
        grocer()
        val viewModel = screen().opened()

        viewModel.cancel()

        assertEquals(UploadStage.Ended("Cancelled · nothing written", null, listOf(UploadAction.ReviewAgain)), viewModel.stage())
        assertNull(openPlan())
        assertEquals(0, slice.budgetApp.writer.calls)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-019"])
    @DisplayName("BR-019 (#leave): leaving the plan discards it like Cancel, and the Budget tab says so")
    fun leavingDiscards() {
        grocer()
        val viewModel = screen().opened()

        viewModel.left()

        assertNull(openPlan())
        assertEquals(budgetId("Household") to "Upload Plan discarded · nothing written", viewModel.leftNotice.value)
        assertNull(viewModel.state.value)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-019"])
    @DisplayName("BR-019: leaving while the Budget App is read leaves no plan behind: the plan prepared afterwards is discarded at once")
    fun leavingWhileReadingLeavesNoPlan() {
        grocer()
        val viewModel = screen()
        val answer = slice.budgetApp.reader.changesAnswer
        slice.budgetApp.reader.changesAnswer = { asked ->
            viewModel.left()
            answer(asked)
        }

        viewModel.opened()

        assertNull(openPlan())
        assertNull(viewModel.state.value)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A4: Plan Expires Before Confirmation", businessRules = ["BR-003"])
    @DisplayName("A4 (#expired): at its expiry the plan shown is discarded, nothing written, with Review Upload Plan again")
    fun theShownPlanExpires() {
        grocer()
        val viewModel = screen().opened()
        slice.clock.advance(Duration.ofMinutes(11))

        viewModel.checkExpiry()

        assertEquals(UploadStage.Ended("Expired 14:10 · nothing written", null, listOf(UploadAction.ReviewAgain)), viewModel.stage())
        assertNull(openPlan())
    }

    // ---- Steps 4 to 13: the confirmation, the writing and the outcome ----------------------------------------------

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("Step 4 (#awaiting): one Confirm Upload Plan beside Cancel confirms the plan as shown; a second tap, during the writing or after it, writes nothing again, and the core answers that the plan is no longer open")
    fun oneConfirmBesideCancelWritesOnce() {
        grocer()
        val viewModel = screen().opened()
        val awaiting = viewModel.awaiting()
        assertEquals(UploadButtonUi("Confirm Upload Plan", enabled = true), awaiting.confirm)
        assertEquals(UploadButtonUi("Cancel", enabled = true), awaiting.cancel)
        var during: UploadStage? = null
        slice.budgetApp.writer.beforeWrite = {
            during = viewModel.stage()
            viewModel.confirm()
        }

        viewModel.confirm()
        viewModel.confirm()

        assertEquals(listOf("Checked", "Writing 1 transaction to $app", "Counterparts Cleared", "Compare"), (during as UploadStage.Writing).steps)
        assertEquals(1, slice.budgetApp.writer.written.size)
        assertEquals(Confirmation.NotOpen, runBlocking { slice.uploads.confirm(awaiting.plan.planId) })
        assertEquals(1, slice.budgetApp.writer.written.size)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("Steps 5-13 (#writing, #written): while it writes the screen says so and that leaving changes nothing; leaving then cancels nothing, and the outcome shows Written only for what the Budget App created")
    fun writingSurvivesLeavingAndShowsTheOutcome() {
        grocer()
        val viewModel = screen().opened()
        var during: UploadStage? = null
        slice.budgetApp.writer.beforeWrite = {
            during = viewModel.stage()
            viewModel.left()
        }

        viewModel.confirm()

        val writing = during as UploadStage.Writing
        assertEquals("You can leave this screen; the Upload finishes and its outcome is shown when you come back.", writing.note)
        assertEquals(1, slice.budgetApp.writer.written.size)
        val outcome = (viewModel.stage() as UploadStage.Outcome).outcome
        assertEquals(listOf(OutcomeGroupUi("Checking", listOf("Written 1"), emptyList(), net = "−42.50")), outcome.groups)
        assertEquals("−42.50", outcome.writtenOut)
        assertFalse(outcome.readBack)
        assertNull(openPlan())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-012"])
    @DisplayName("A8 (#outcome-unknown): an unanswered send is Outcome Unknown, never written and never not sent; the note says it is checked at the next read and sent nowhere else")
    fun anUnknownOutcomeIsNeverShownAsWrittenOrNotSent() {
        grocer()
        slice.budgetApp.writer.script = { ScriptedBudgetAppWriter.Script.Answers(ItemOutcome.Unknown) }
        val viewModel = screen().opened()

        viewModel.confirm()

        val outcome = (viewModel.stage() as UploadStage.Outcome).outcome
        val checking = outcome.groups.single()
        assertEquals(listOf("Outcome Unknown 1"), checking.tallies)
        assertEquals(OutcomeItemUi("Corner Grocer", "−42.50", "Outcome Unknown", null), checking.items.single())
        assertNull(outcome.writtenOut)
        assertTrue(outcome.notes.any { it.startsWith("Not confirmed: whether it reached $app is not known.") }, outcome.notes.toString())
        assertFalse(outcome.notes.any { it.contains("not sent") }, outcome.notes.toString())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A6: Budget App Cannot Be Read or Refuses Slussen's Credentials")
    @DisplayName("UC-014 BR-005: credentials refused while writing: what no request left for is shown as not sent, never as one that may have arrived, with Enter credentials")
    fun whatNeverLeftIsNotShownAsMayHaveArrived() {
        grocer()
        val viewModel = screen().opened()
        slice.budgetApp.writer.callRefusal = ScriptedBudgetAppWriter.CallRefusal.CredentialsRefused

        viewModel.confirm()

        val outcome = (viewModel.stage() as UploadStage.Outcome).outcome
        val item = outcome.groups.single().items.single()
        assertEquals(OutcomeItemUi("Corner Grocer", "−42.50", "Not sent", "It was in no request; it is available for Upload again."), item)
        assertEquals(listOf("Not sent 1"), outcome.groups.single().tallies)
        assertFalse(outcome.notes.any { it.contains("reached") }, outcome.notes.toString())
        assertTrue(UploadAction.EnterCredentials in outcome.actions)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A9: Budget App Rejects Transactions", businessRules = ["BR-020"])
    @DisplayName("A9 (#rejected): a rejection is Not written, with the Budget App's reason, bounded, shown only by this process")
    fun aRejectionShowsItsReasonInThisProcessOnly() {
        grocer()
        slice.budgetApp.writer.script = { ScriptedBudgetAppWriter.Script.Answers(ItemOutcome.Rejected("the Budget Account is closed " + "x".repeat(400), null)) }
        val viewModel = screen().opened()

        viewModel.confirm()

        val item = (viewModel.stage() as UploadStage.Outcome).outcome.groups.single().items.single()
        assertEquals("Not written", item.result)
        assertTrue(item.reason!!.startsWith("$app: \"the Budget Account is closed"))
        assertTrue(item.reason!!.length <= 200, item.reason)

        val readBack = screen().also { it.showOutcome(budgetId("Household"), "Household") }
        val back = (readBack.stage() as UploadStage.Outcome).outcome
        assertTrue(back.readBack)
        assertEquals(OutcomeItemUi("Corner Grocer", "−42.50", "Not written", "$app refused it; its reason was shown right after the Upload only."), back.groups.single().items.single())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A5: Plan Expired or Something Changed")
    @DisplayName("A5 (#changed): a change since the plan was prepared writes nothing, says why and returns the Operator to the review of the Budget")
    fun aChangeWritesNothing() {
        grocer()
        val viewModel = screen().opened()
        slice.stateVersion.raise()

        viewModel.confirm()

        val ended = viewModel.stage() as UploadStage.Ended
        assertTrue(ended.headline.startsWith("Not written · "), ended.headline)
        assertEquals(listOf(UploadAction.ReviewBudget), ended.actions)
        assertEquals(0, slice.budgetApp.writer.calls)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A6: Budget App Cannot Be Read or Refuses Slussen's Credentials")
    @DisplayName("A6 (#budget-app-unreadable): refused credentials at the check write nothing and show the Blocked Reason with Enter credentials")
    fun refusedCredentialsAtTheCheckWriteNothing() {
        grocer()
        val viewModel = screen().opened()
        refusesCredentials = true

        viewModel.confirm()

        assertEquals(UploadStage.Ended("Not written · credentials refused", "Nothing was written. Enter the credentials of $app again, then review the Upload Plan again.", listOf(UploadAction.EnterCredentials)), viewModel.stage())
        assertEquals(0, slice.budgetApp.writer.calls)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("BR-019 (#read-back): the outcome is read back from what is stored when the Operator comes back, also by a new process, without the Budget App's reasons, with the time it was confirmed")
    fun theOutcomeIsReadBack() {
        grocer()
        val viewModel = screen().opened()
        slice.clock.advance(Duration.ofMinutes(2))
        viewModel.confirm()

        val readBack = screen().also { it.showOutcome(budgetId("Household"), "Household") }

        val outcome = (readBack.stage() as UploadStage.Outcome).outcome
        assertTrue(outcome.readBack)
        assertEquals("confirmed 14:02", outcome.subtitle)
        assertEquals(listOf(OutcomeGroupUi("Checking", listOf("Written 1"), emptyList(), net = "−42.50")), outcome.groups)
    }

    // ---- Step 13 more: Unknown read back, a resend in the plan -----------------------------------------------------

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-019"])
    @DisplayName("A8 read back (#read-back): an unknown send read back is Outcome Unknown, with the note that it may not have been sent, never Written")
    fun anUnknownOutcomeReadBack() {
        grocer()
        slice.budgetApp.writer.script = { ScriptedBudgetAppWriter.Script.NotReceived }
        screen().opened().confirm()

        val outcome = (screen().also { it.showOutcome(budgetId("Household"), "Household") }.stage() as UploadStage.Outcome).outcome

        assertEquals(listOf("Outcome Unknown 1"), outcome.groups.single().tallies)
        assertNull(outcome.writtenOut)
        assertEquals(
            listOf(
                "Not confirmed: whether each reached $app is not known. Slussen checks at its next read of $app and " +
                    "sends it nowhere before. If it can then be sent again as it was sent, a later Upload Plan resends it only to the same " +
                    "Budget Account; if not, its Bank Transaction asks you whether it is in $app.",
            ),
            outcome.notes,
        )
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-007"])
    @DisplayName("BR-007 (#awaiting, Resend): a send whose outcome is not known is planned again as its own resend, to the same Budget Account, and the plan says so")
    fun aResendIsShownAsOne() {
        val grocer = grocer()
        sent(grocer, "Checking", SentRecordOutcome.Unknown)

        val plan = screen().opened().awaiting().plan

        val entry = plan.groups.single().transactions.single()
        assertEquals("Outcome Unknown", entry.chip)
        assertEquals("Resend", entry.detail)
        assertTrue(plan.notes.any { it.startsWith("Resend: ") }, plan.notes.toString())
    }

    // ---- Step 1: the entry points, and the lines of the version without Uploads gone ---------------------------------

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002", "BR-019"], requirements = ["NFR-025"])
    @DisplayName("Step 1, BR-002, BR-019 (budget.html#household, #in-sync): the Budget tab offers Upload only with its Eligible Transactions; once all of it is confirmed it has quiet words and only a quiet link to the outcome")
    fun theBudgetTabLeadsToThePlanAndTheOutcome() {
        grocer()
        compare()

        val before = budgetTab()
        assertEquals("Upload 1…", before.upload?.text)
        assertNull(before.nothingToUpload)
        assertNull(before.lastUpload)

        screen().opened().confirm()

        val after = budgetTab()
        assertEquals("Last Upload · 2026-10-15 ›", after.lastUpload)
        assertNull(after.uploadProblem)
        assertNull(after.upload)
        assertEquals("Nothing to upload", after.nothingToUpload)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-019"])
    @DisplayName("BR-019: while the latest Upload holds an Outcome Unknown item, the Budget tab has a banner that says so and leads to the outcome")
    fun anUnknownOutcomeStaysAtTheTopOfTheBudgetTab() {
        grocer()
        slice.budgetApp.writer.script = { ScriptedBudgetAppWriter.Script.NotReceived }
        screen().opened().confirm()

        assertEquals("Last Upload · 1 Outcome Unknown ›", budgetTab().uploadProblem)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002", "BR-016"])
    @DisplayName("BR-002: with no Eligible Transaction but a Transfer Counterpart to mark Cleared, the Budget tab still offers the Upload and says what it does")
    fun aCounterpartToClearIsOffered() {
        assertEquals("Mark 1 Transfer Counterpart Cleared…", UploadTexts.entry(eligible = 0, counterparts = 1))
        assertEquals("Upload 2…", UploadTexts.entry(eligible = 2, counterparts = 1))
        assertNull(UploadTexts.entry(eligible = 0, counterparts = 0))
    }
}
