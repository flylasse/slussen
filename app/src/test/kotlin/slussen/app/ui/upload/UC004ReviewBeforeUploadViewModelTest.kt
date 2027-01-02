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
 * UC-004 at review, where the Upload depends on it: the hint of W4-12 (A4 step 1) and A13 offered for a send of unknown
 * outcome that the Upload never resends. Invented data only (C-005).
 */
@ExtendWith(MainDispatcherExtension::class)
@DisplayName("UC-004: Review Doubtful Transactions, what the review says of what was sent")
class UC004ReviewBeforeUploadViewModelTest : UploadScreensFixture() {
    // ---- UC-004 at review: the hint of W4-12, and A13 offered where the Upload never resends --------------------------

    @Test
    @UseCase(id = "UC-004", scenario = "A4: Transaction Needs Review or Its Transfer Counterpart Changed", businessRules = ["BR-001"])
    @DisplayName("UC-004 A4 step 1 (W4-12): a Needs Review transaction that differs from one already sent only in its payee says so and names that one")
    fun theReviewSheetNamesATransactionAlreadySent() {
        val sentOne = grocer()
        sent(sentOne, "Checking", SentRecordOutcome.Written)
        val reworded = stored(sentOne.bankAccountId, null, -42_500, payee = "Corner Grocer #12")
        answers["budget-household"] = listOf(
            BudgetAppTransactionRead("ynab-1", "ba-checking", oct14, Amount(-42_500), "Corner Grocer", null, sentOne.importIdentifier, EntryKind.Imported, null, ReadState.Present, cleared = false, approved = false),
        )
        compare()
        val screen = bankAccountScreen(sentOne.bankAccountId)

        screen.open(TransactionKey(unreadable = false, id = reworded.id))

        val lines = screen.state.value.ui!!.sheet!!.review!!.lines
        assertTrue(
            DetailLine(
                "Already sent?",
                "It differs only in its text or its date from one Slussen already sent: 2026-10-14 · Corner Grocer · −42.50. A Source that " +
                    "gives no Stable Reference may have delivered that one again with a changed text or date.",
            ) in lines,
            lines.toString(),
        )
    }

    private fun eligible(screen: BankAccountViewModel) = screen.state.value.ui!!.sheet!!.details.single { it.name == "Eligible" }.text

    @Test
    @UseCase(id = "UC-004", scenario = "Main Success Scenario")
    @DisplayName("UC-008 BR-003 (S-B-134, the audit's finding 6): a send of unknown outcome that the counts take as Eligible says that it is sent again under the same Import Identifier, not that it is not Eligible")
    fun anUnknownSendThatIsSentAgainSaysSo() {
        val grocer = grocer()
        sent(grocer, "Checking", SentRecordOutcome.Unknown)
        compare()
        val screen = bankAccountScreen(grocer.bankAccountId)

        screen.open(TransactionKey(unreadable = false, id = grocer.id))

        assertEquals("Outcome Unknown", screen.state.value.ui!!.weeks.flatMap { it.lines }.single { it.key.id == grocer.id }.status)
        assertEquals("Yes, sent again under the same Import Identifier", eligible(screen))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("UC-004 A13: a send of unknown outcome to a Budget no longer served is never in a plan; its sheet offers It is in the Budget App and It is not, and the answer is stored")
    fun anUnknownSendThatIsNeverRetriedOffersA13() {
        val grocer = grocer()
        sent(grocer, "Current", SentRecordOutcome.Unknown)
        slice.connectionStore.budgetList.replaceAll { if (it.name == "Summer House") it.copy(served = false) else it }
        compare()
        val screen = bankAccountScreen(grocer.bankAccountId)

        screen.open(TransactionKey(unreadable = false, id = grocer.id))

        assertEquals("No", eligible(screen), "S-B-134: one that is never sent again is not Eligible")
        val review = screen.state.value.ui!!.sheet!!.review!!
        assertEquals(UnknownOutcomeUi("It is in $app", "It is not", null), review.unknownOutcome)
        assertTrue(review.lines.any { it.name == "Outcome Unknown" && it.text.contains("Slussen cannot send it there again") }, review.lines.toString())
        assertTrue(screen().opened().stage() is UploadStage.NoPlan)

        screen.answerUnknownOutcome(inTheBudgetApp = true)

        assertEquals(SentRecordOutcome.OperatorConfirmed, slice.copyStore.sentRecords.single().outcome)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("UC-004 A13 step 3: the answer can be withdrawn; the send is Unknown again, A13 is offered again, and the answer says that a Review Decision the answer replaced is not restored")
    fun aWithdrawnAnswerSaysNothingIsRestored() {
        val grocer = grocer()
        sent(grocer, "Current", SentRecordOutcome.Unknown)
        slice.connectionStore.budgetList.replaceAll { if (it.name == "Summer House") it.copy(served = false) else it }
        compare()
        val screen = bankAccountScreen(grocer.bankAccountId)
        screen.open(TransactionKey(unreadable = false, id = grocer.id))
        screen.answerUnknownOutcome(inTheBudgetApp = true)
        screen.open(TransactionKey(unreadable = false, id = grocer.id))
        assertEquals("Withdraw the answer", screen.state.value.ui!!.sheet!!.review!!.unknownOutcome?.withdraw)

        screen.withdrawUnknownOutcome()

        assertEquals(SentRecordOutcome.Unknown, slice.copyStore.sentRecords.single().outcome)
        assertEquals(
            "Answer withdrawn · Transaction Status now Outcome Unknown · a Review Decision your answer replaced is not restored",
            screen.state.value.answer,
        )
        screen.open(TransactionKey(unreadable = false, id = grocer.id))
        assertEquals(UnknownOutcomeUi("It is in $app", "It is not", null), screen.state.value.ui!!.sheet!!.review!!.unknownOutcome)
    }
}
