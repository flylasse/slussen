package slussen.app.ui.upload

import kotlinx.coroutines.CompletableDeferred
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
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredTransferCounterpart
import slussen.core.port.TransferCounterpartState
import slussen.core.transfer.TransferChoice
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ItemOutcome
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.budgetapp.TransferLink
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.testing.FakeBudgetApp
import slussen.testing.ScriptedBudgetAppWriter
import java.time.Duration

/**
 * The Upload screens after the review of C6 (UC-006): an outcome this process received stays shown until it is seen and
 * is never replaced by its read back; going forward, or turning the device, keeps what the screen showed; a plan
 * replaced while it was shown is confirmed or cancelled as the plan that replaced it; and the texts are true in each
 * configuration of the Budget App. Invented data only (C-005).
 */
@ExtendWith(MainDispatcherExtension::class)
@DisplayName("UC-006: Upload to the Budget App, the outcome kept and a plan replaced")
class UC006UploadOutcomeKeptViewModelTest : UploadScreensFixture() {
    /**
     * A decision that replaces the plan shown, while the screen's following of it waits in its read of the plan's
     * Bank Accounts; [during] runs then, as the Operator's tap would; the following ends afterwards.
     */
    private fun replacedWhileShown(viewModel: UploadViewModel, decided: Long, during: () -> Unit) {
        val gate = CompletableDeferred<Unit>()
        var holding = true
        slice.connectionStore.beforeBanksRead = {
            if (holding) {
                holding = false
                gate.await()
            }
        }
        runBlocking { slice.review.decide(decided, ReviewChoice.ImportAnyway) }
        assertFalse(holding, "the screen follows the replacing plan")
        during()
        gate.complete(Unit)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-004"])
    @DisplayName("A3: Confirm on a plan replaced meanwhile writes nothing and shows the new plan to be confirmed anew; following the replacement afterwards does not overwrite that answer")
    fun aConfirmationAfterAReplacementShowsTheNewPlan() {
        val grocer = grocer()
        val doubt = stored(grocer.bankAccountId, null, -2_500, payee = "Card purchase")
        val viewModel = screen().opened()
        val first = viewModel.awaiting().plan

        replacedWhileShown(viewModel, doubt.id) { viewModel.confirm() }

        val shown = viewModel.awaiting()
        assertTrue(shown.plan.planId != first.planId)
        assertEquals("Not confirmed: the plan was rebuilt; review it and confirm again", shown.answer)
        assertEquals(shown.plan.planId, openPlan()?.plan?.id)
        assertEquals(0, slice.budgetApp.writer.calls)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-019"])
    @DisplayName("A2, A3: Cancel on a plan replaced meanwhile cancels the plan that replaced it, so that no plan is left open unseen")
    fun cancelAfterAReplacementEndsTheReplacingPlan() {
        val grocer = grocer()
        val doubt = stored(grocer.bankAccountId, null, -2_500, payee = "Card purchase")
        val viewModel = screen().opened()

        replacedWhileShown(viewModel, doubt.id) { viewModel.cancel() }

        assertEquals(UploadStage.Ended("Cancelled · nothing written", null, listOf(UploadAction.ReviewAgain)), viewModel.stage())
        assertNull(openPlan())
        assertEquals(0, slice.budgetApp.writer.calls)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A9: Budget App Rejects Transactions", businessRules = ["BR-019"])
    @DisplayName("BR-019: an Upload written while the Operator was elsewhere is led to until seen, and its outcome keeps the Budget App's reasons when opened from the Budget tab")
    fun anOutcomeWrittenWhileAwayKeepsItsReasons() {
        grocer()
        slice.budgetApp.writer.script = { ScriptedBudgetAppWriter.Script.Answers(ItemOutcome.Rejected("the Budget Account is closed", null)) }
        val viewModel = screen().opened()
        viewModel.screenShown(true)
        slice.budgetApp.writer.beforeWrite = {
            viewModel.left()
            viewModel.screenShown(false)
        }

        viewModel.confirm()

        assertTrue(viewModel.outcomeUnseen.value)
        viewModel.showOutcome(budgetId("Household"), "Household")
        val outcome = (viewModel.stage() as UploadStage.Outcome).outcome
        assertFalse(outcome.readBack)
        assertEquals(OutcomeItemUi("Corner Grocer", "−42.50", "Not written", "$app: \"the Budget Account is closed\""), outcome.groups.single().items.single())
        viewModel.screenShown(true)
        assertFalse(viewModel.outcomeUnseen.value)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A6: Budget App Cannot Be Read or Refuses Slussen's Credentials", businessRules = ["BR-019"])
    @DisplayName("BR-019: going forward from the outcome (Enter credentials) keeps it for Back; Back or a tab clears it")
    fun goingForwardKeepsTheOutcome() {
        grocer()
        val viewModel = screen().opened()
        slice.budgetApp.writer.callRefusal = ScriptedBudgetAppWriter.CallRefusal.CredentialsRefused
        viewModel.confirm()
        val outcome = viewModel.stage()
        assertTrue(UploadAction.EnterCredentials in (outcome as UploadStage.Outcome).outcome.actions)

        viewModel.left(forward = true)

        assertEquals(outcome, viewModel.stage())
        viewModel.left()
        assertNull(viewModel.state.value)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A1: Nothing to Upload", businessRules = ["BR-019"])
    @DisplayName("BR-019: turning the device shows the Upload screen again with what it showed: an outcome, a plan ended, no plan; not when another screen was shown")
    fun aTurnOfTheDeviceShowsWhatTheScreenShowed() {
        grocer()
        val viewModel = screen().opened()
        viewModel.screenShown(true)
        viewModel.confirm()
        assertTrue(viewModel.stage() is UploadStage.Outcome)
        assertTrue(viewModel.restoresScreen())

        viewModel.open(budgetId("Household"), "Household")
        assertTrue(viewModel.stage() is UploadStage.NoPlan)
        assertTrue(viewModel.restoresScreen())

        stored(slice.connectionStore.bankAccountList.single { it.name == "Kestrel Checking" }.id, "grocer-2", -1_000)
        viewModel.open(budgetId("Household"), "Household")
        viewModel.cancel()
        assertTrue(viewModel.stage() is UploadStage.Ended)
        assertTrue(viewModel.restoresScreen())

        viewModel.screenShown(false)
        assertFalse(viewModel.restoresScreen())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Step 13: a transaction the Budget App wrote whose outcome Slussen could not store is listed, saying it counts as Outcome Unknown until the next Comparison")
    fun aWrittenSendNotStoredIsListed() {
        grocer()
        val viewModel = screen().opened()
        slice.uploadStore.failsToRecordOutcomes = true

        viewModel.confirm()

        val checking = (viewModel.stage() as UploadStage.Outcome).outcome.groups.single()
        assertEquals(
            OutcomeItemUi("Corner Grocer", "−42.50", "Written · not stored", "$app wrote it, but Slussen could not store that; it counts as Outcome Unknown until the next Comparison."),
            checking.items.single(),
        )
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("BR-007: with a Budget App that does not refuse a reused Import Identifier, an unknown send waits for a decision; no resend to the same Budget Account is promised")
    fun withoutTheRefusalAnUnknownSendWaitsForADecision() {
        fixture = UiFixture(budgetAppProfile = FakeBudgetApp.PROFILE.copy(refusesReusedImportIdentifier = false))
        grocer()
        slice.budgetApp.writer.script = { ScriptedBudgetAppWriter.Script.Answers(ItemOutcome.Unknown) }

        val notes = screen().opened().also { it.confirm() }.let { (it.stage() as UploadStage.Outcome).outcome.notes }

        assertTrue(notes.any { it.contains("$app does not refuse an Import Identifier sent again, so nothing is sent again before your decision") }, notes.toString())
        assertFalse(notes.any { it.contains("resends it only") }, notes.toString())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A14: Read of the Read Period Owed")
    @DisplayName("A14: no plan while a read of the read period is owed; the screen offers the read and its Comparison, and then prepares the plan")
    fun aReadOwedOffersTheRead() {
        grocer()
        compare()
        runBlocking { slice.copyStore.owePeriodRead(budgetId("Household")) }
        val viewModel = screen().opened()
        assertEquals(listOf(UploadAction.ReadAndCompare), (viewModel.stage() as UploadStage.NoPlan).actions)

        viewModel.readAndCompare()

        assertEquals(1, viewModel.awaiting().plan.groups.single().transactions.size)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A10: Budget App Cannot Link a Transfer", businessRules = ["BR-009"])
    @DisplayName("A10 (#not-linked): a Transfer Leg written by a Budget App that links no transfers is listed Written as ordinary, and each Budget Account shows the net written")
    fun aTransferLegIsWrittenAsOrdinary() {
        fixture = UiFixture(budgetAppProfile = FakeBudgetApp.PROFILE.copy(supportsLinkedTransfers = false))
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val savings = bankAccount("Kestrel Savings", "Reserve Savings")
        val out = stored(checking, "move-out", -50_000, payee = "Internet Transfer to Reserve")
        stored(savings, "move-in", 50_000, payee = "Internet Transfer from Checking")
        compare()
        runBlocking { slice.transferDecisions.decide(out.id, TransferChoice.Confirm) }

        val outcome = screen().opened().also { it.confirm() }.let { (it.stage() as UploadStage.Outcome).outcome }

        val checkingGroup = outcome.groups.single { it.name == "Checking" }
        assertEquals("−50.00", checkingGroup.net)
        assertEquals(listOf("Written 1"), checkingGroup.tallies)
        assertEquals("Written as ordinary", checkingGroup.items.single().result)
        assertEquals("+50.00", outcome.groups.single { it.name == "Reserve Savings" }.net)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-010"])
    @DisplayName("Steps 5-12 (#writing): the writing counts the plan's transactions only, never its Transfer Counterparts to mark Cleared")
    fun theWritingCountsTransactionsOnly() {
        val grocer = grocer()
        val savings = bankAccount("Kestrel Savings", "Reserve Savings")
        val settledBy = stored(savings, "move-in", 30_000, payee = "Transfer from Checking")
        val earlier = stored(grocer.bankAccountId, "move-out", -30_000, payee = "Transfer to Reserve")
        val record = sentAsTransfer(earlier)
        slice.copyStore.transferCounterparts += StoredTransferCounterpart(7_777, record, budgetAccountId("Reserve Savings"), "cp-earlier", TransferCounterpartState.Uncleared, null, settledBy.id)
        val viewModel = screen().opened()
        assertEquals(1, viewModel.awaiting().plan.counterpartLines.size)
        var during: UploadStage? = null
        slice.budgetApp.writer.beforeWrite = { during = viewModel.stage() }

        viewModel.confirm()

        assertEquals("Writing 1 transaction to $app", (during as UploadStage.Writing).steps[1])
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-010"])
    @DisplayName("A11 (#matched), S-B-131: a linked transfer the Budget App matched to one it already held is told as matched, with nothing to clear in a later plan, also when read back")
    fun aMatchedLinkedTransferIsToldAsMatched() {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val savings = bankAccount("Kestrel Savings", "Reserve Savings")
        val out = stored(checking, "move-out", -50_000, payee = "Internet Transfer to Reserve")
        stored(savings, "move-in", 50_000, payee = "Internet Transfer from Checking")
        compare()
        runBlocking { slice.transferDecisions.decide(out.id, TransferChoice.Confirm) }
        slice.budgetApp.writer.afterWrite = {
            val sent = slice.budgetApp.writer.written.single()
            val reference = "ref-${sent.importIdentifier}"
            answers["budget-household"] = listOf(
                read(reference, "ba-checking", sent.amount, EntryKind.Imported).copy(importIdentifier = sent.importIdentifier, matchedReference = "typed-out"),
                read("typed-out", "ba-checking", sent.amount, EntryKind.TransferSide).copy(transferLink = TransferLink("typed-in", "ba-reserve"), matchedReference = reference),
                read("typed-in", "ba-reserve", Amount(-sent.amount.thousandths), EntryKind.TransferSide).copy(transferLink = TransferLink("typed-out", "ba-checking")),
            )
        }
        val viewModel = screen().opened()

        viewModel.confirm()

        val expected = OutcomeItemUi("Reserve Savings · Transfer Counterpart", "50.00", "Matched", "$app matched it to a transfer it already held; nothing is cleared.")
        val told = (viewModel.stage() as UploadStage.Outcome).outcome
        val readBack = (screen().also { it.showOutcome(budgetId("Household"), "Household") }.stage() as UploadStage.Outcome).outcome
        listOf(told, readBack).forEach { outcome ->
            val counterparts = checkNotNull(outcome.counterparts)
            assertEquals(listOf("Matched 1"), counterparts.tallies)
            assertEquals(expected, counterparts.items.single())
        }
        assertEquals(emptyList<String>(), slice.budgetApp.writer.cleared)
    }

    private fun read(reference: String, budgetAccount: String, amount: Amount, entry: EntryKind) = BudgetAppTransactionRead(
        reference = reference, budgetAccountReference = budgetAccount, date = oct14, amount = amount, payee = "Invented", memo = null,
        importIdentifier = null, entry = entry, transferLink = null, state = ReadState.Present, cleared = false, approved = false,
    )

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-019"])
    @DisplayName("BR-019 (#read-back), S-B-129: a resend that was in no request says so, that its earlier send is still Outcome Unknown, and once the Budget App shows that one, that it was found")
    fun aResendNotSentIsReadBackAsSuch() {
        val grocer = grocer()
        sent(grocer, "Checking", SentRecordOutcome.Unknown)
        slice.budgetApp.writer.script = { ScriptedBudgetAppWriter.Script.Answers(ItemOutcome.NotSent("PLANTED")) }
        screen().opened().confirm()

        assertEquals(OutcomeItemUi("Corner Grocer", "−42.50", "Not sent", "It was in no request now; its earlier send is still Outcome Unknown."), readBackItem())

        answers["budget-household"] = listOf(read("ref-earlier", "ba-checking", grocer.amount, EntryKind.Imported).copy(importIdentifier = grocer.importIdentifier))
        compare()

        assertEquals(OutcomeItemUi("Corner Grocer", "−42.50", "Not sent", "It was in no request now; its earlier send was found in $app since."), readBackItem())
    }

    private fun readBackItem(): OutcomeItemUi =
        (screen().also { it.showOutcome(budgetId("Household"), "Household") }.stage() as UploadStage.Outcome).outcome.groups.single().items.single()

    /** A send of [transaction] as a linked transfer, Written, as an earlier Upload left it; its Sent Record's id. */
    private fun sentAsTransfer(transaction: slussen.core.port.StoredBankTransaction): Long {
        sent(transaction, "Checking", SentRecordOutcome.Written)
        val planted = slice.copyStore.sentRecords.last()
        slice.copyStore.sentRecords.replaceAll { if (it.id == planted.id) it.copy(sentAsTransfer = true, budgetAppReference = "ref-earlier") else it }
        return planted.id
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-019"])
    @DisplayName("BR-019 (#read-back): a plan of clearings alone, which stores no Sent Record, is read back with the time it was prepared")
    fun aPlanOfClearingsAloneIsReadBackAsPrepared() {
        val grocer = grocer()
        val savings = bankAccount("Kestrel Savings", "Reserve Savings")
        val settledBy = stored(savings, "move-in", 30_000, payee = "Transfer from Checking")
        slice.importStatusStore.bankTransactions.removeIf { it.id == grocer.id }
        val earlier = stored(grocer.bankAccountId, "move-out", -30_000, payee = "Transfer to Reserve")
        val record = sentAsTransfer(earlier)
        slice.copyStore.transferCounterparts += StoredTransferCounterpart(7_777, record, budgetAccountId("Reserve Savings"), "cp-earlier", TransferCounterpartState.Uncleared, null, settledBy.id)
        val viewModel = screen().opened()
        assertTrue(viewModel.awaiting().plan.groups.isEmpty())
        slice.clock.advance(Duration.ofMinutes(2))
        viewModel.confirm()

        val outcome = (screen().also { it.showOutcome(budgetId("Household"), "Household") }.stage() as UploadStage.Outcome).outcome

        assertEquals("prepared 14:00", outcome.subtitle)
    }
}
