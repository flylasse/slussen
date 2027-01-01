package slussen.core.upload

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import slussen.core.port.BudgetAppTransactionState
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.TransactionStatus
import slussen.core.port.UploadKind
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.testfixtures.UseCase

/**
 * ADR-007 §4's retry table as amended (S-B-78, S-B-88, S-B-91), row by row, for both values of the Budget App's refusal
 * of a reused Import Identifier, on O-6's rules over planted statuses; with the C3 review's and the audit's owed rules:
 * an unsettled send only to its own Budget Account in a plan of its Budget, only while Outcome Unknown, sent as it was,
 * whatever the Upload Window; a Re-upload as an ordinary transaction under the next free occurrence.
 */
class UC006RetryTableTest : PlanGroundFixture() {

    @ParameterizedTest(name = "refuses a reused Import Identifier: {0}")
    @ValueSource(booleans = [true, false])
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Row 'none': a new send, occurrence 0, the Bank Transaction's own Import Identifier, the Budget Account of its current Account Mapping")
    fun noneIsANewSend(refuses: Boolean) {
        val grocer = transaction(kestrelChecking, -42_500, TransactionStatus.New)

        val item = requireNotNull(plan(profile = profile(refuses = refuses))?.itemOf(grocer))

        assertEquals(UploadWriteKind.Create, item.kind)
        assertEquals(0, item.occurrence)
        assertEquals(grocer.importIdentifier, item.importIdentifier)
        assertEquals(checking, item.budgetAccountId)
        assertNull(item.reusedSentRecordId)
    }

    @ParameterizedTest(name = "refuses a reused Import Identifier: {0}")
    @ValueSource(booleans = [true, false])
    @UseCase(id = "UC-006", scenario = "A9: Budget App Rejects Transactions", businessRules = ["BR-020"])
    @DisplayName("Row 'Rejected': a retry of that Sent Record under the same Import Identifier, to the Budget Account of the current Account Mapping after a move")
    fun rejectedIsRetriedToTheCurrentMapping(refuses: Boolean) {
        val grocer = transaction(kestrelChecking, -42_500, TransactionStatus.New)
        val rejected = sent(grocer, reserve, SentRecordOutcome.Rejected)

        val item = requireNotNull(plan(profile = profile(refuses = refuses))?.itemOf(grocer))

        assertEquals(checking, item.budgetAccountId)
        assertEquals(grocer.importIdentifier, item.importIdentifier)
        assertEquals(0, item.occurrence)
        assertEquals(rejected.id, item.reusedSentRecordId)
        assertEquals(SentRecordOutcome.Rejected, item.reusedOutcome)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A9: Budget App Rejects Transactions", businessRules = ["BR-020"])
    @DisplayName("Row 'Rejected': while the Bank Account has no Account Mapping, a Rejected send yields no item")
    fun rejectedWithoutMappingYieldsNothing() {
        bankAccounts.replaceAll { if (it.id == kestrelChecking) it.copy(mapping = null) else it }
        val grocer = transaction(kestrelChecking, -42_500, TransactionStatus.New)
        sent(grocer, checking, SentRecordOutcome.Rejected)

        assertNull(plan())
    }

    @ParameterizedTest(name = "outcome {0}")
    @ValueSource(strings = ["NotYetKnown", "Unknown"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"], requirements = ["NFR-015"])
    @DisplayName("Row 'not settled, refuses a reused Import Identifier': a retry to the recorded Budget Account under its own Import Identifier, whatever the Upload Window, after a move of the mapping")
    fun unsettledIsRetriedToItsOwnBudgetAccount(outcome: String) {
        val old = transaction(kestrelChecking, -42_500, TransactionStatus.OutcomeUnknown, date = longAgo)
        val record = sent(old, reserve, SentRecordOutcome.valueOf(outcome), occurrence = 0)

        val item = requireNotNull(plan(profile = profile(refuses = true))?.itemOf(old))

        assertEquals(reserve, item.budgetAccountId)
        assertEquals(old.importIdentifier, item.importIdentifier)
        assertEquals(record.id, item.reusedSentRecordId)
        assertEquals(SentRecordOutcome.valueOf(outcome), item.reusedOutcome)
        assertEquals(UploadWriteKind.Create, item.kind)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("Row 'not settled, refuses': a send made as a linked transfer is retried as a linked transfer to the same other Budget Account")
    fun unsettledLinkedSendIsRetriedAsItWasSent() {
        val move = transaction(kestrelChecking, -100_000, TransactionStatus.OutcomeUnknown)
        val record = sent(move, checking, SentRecordOutcome.Unknown, sentAsTransfer = true)
        linkedTo[record.id] = reserve

        val item = requireNotNull(plan()?.itemOf(move))

        assertEquals(UploadWriteKind.LinkedTransfer, item.kind)
        assertEquals(reserve, item.transferBudgetAccountId)
        assertEquals(checking, item.budgetAccountId)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("Row 'not settled': a linked send whose other Budget Account is not known is not retried as anything else")
    fun unsettledLinkedSendWithoutItsOtherSideYieldsNothing() {
        val move = transaction(kestrelChecking, -100_000, TransactionStatus.OutcomeUnknown)
        sent(move, checking, SentRecordOutcome.Unknown, sentAsTransfer = true)

        assertNull(plan())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"], requirements = ["NFR-015"])
    @DisplayName("Row 'not settled, does not refuse, Import Anyway': a retry of that Sent Record")
    fun unsettledWithImportAnywayIsRetried() {
        val old = transaction(kestrelChecking, -42_500, TransactionStatus.OutcomeUnknown)
        val record = sent(old, checking, SentRecordOutcome.Unknown)
        decided(old, ReviewChoice.ImportAnyway)

        val item = requireNotNull(plan(profile = profile(refuses = false))?.itemOf(old))

        assertEquals(record.id, item.reusedSentRecordId)
        assertEquals(old.importIdentifier, item.importIdentifier)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"], requirements = ["NFR-015"])
    @DisplayName("S-B-106: an Import Anyway decided before the send allows no resend of its unknown outcome; one decided after it allows one")
    fun importAnywayBeforeTheSendAllowsNoResend() {
        val old = transaction(kestrelChecking, -42_500, TransactionStatus.OutcomeUnknown)
        val record = sent(old, checking, SentRecordOutcome.Unknown, sentAt = now.minus(java.time.Duration.ofDays(2)))
        decided(old, ReviewChoice.ImportAnyway, at = now.minus(java.time.Duration.ofDays(3)))

        assertNull(plan(profile = profile(refuses = false)))

        decisions.clear()
        decided(old, ReviewChoice.ImportAnyway, at = now.minus(java.time.Duration.ofDays(1)))
        assertEquals(record.id, plan(profile = profile(refuses = false))?.itemOf(old)?.reusedSentRecordId)
    }

    @ParameterizedTest(name = "decision {0}")
    @ValueSource(strings = ["", "Defer", "AlreadyPresent"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("Row 'not settled otherwise': with a Budget App that does not refuse a reused Import Identifier it is not eligible")
    fun unsettledOtherwiseIsNotEligible(choice: String) {
        val old = transaction(kestrelChecking, -42_500, TransactionStatus.OutcomeUnknown)
        sent(old, checking, SentRecordOutcome.NotYetKnown)
        if (choice.isNotEmpty()) decided(old, ReviewChoice.valueOf(choice))

        assertNull(plan(profile = profile(refuses = false)))
    }

    @ParameterizedTest(name = "outcome {0}")
    @ValueSource(strings = ["Written", "AlreadyPresent"])
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Row 'Written or Already Present otherwise': not eligible, whether the Comparison finds it held or deleted")
    fun sentOtherwiseIsNotEligible(outcome: String) {
        val held = transaction(kestrelChecking, -42_500, null)
        sent(held, checking, SentRecordOutcome.valueOf(outcome))
        held(held, checking, BudgetAppTransactionState.Present)
        val deleted = transaction(kestrelChecking, -10_000, null)
        sent(deleted, checking, SentRecordOutcome.valueOf(outcome))
        held(deleted, checking, BudgetAppTransactionState.Deleted)

        compared()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, transactions.single { it.id == held.id }.status)
        assertEquals(TransactionStatus.DeletedInBudgetApp, transactions.single { it.id == deleted.id }.status)
        assertNull(plan())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("An unsettled send is an item only of a plan of its Budget Account's Budget: none in a plan of the Budget its Bank Account is mapped into now")
    fun unsettledSendOnlyInAPlanOfItsBudget() {
        bankAccounts.replaceAll { if (it.id == kestrelChecking) bankAccount(kestrelChecking, "Kestrel Checking", health) else it }
        val old = transaction(kestrelChecking, -42_500, TransactionStatus.OutcomeUnknown)
        val record = sent(old, checking, SentRecordOutcome.Unknown)

        assertNull(plan(budgetId = care))
        assertNull(plan(budgetId = care, bankAccountId = kestrelChecking))
        assertEquals(record.id, plan(budgetId = household)?.itemOf(old)?.reusedSentRecordId)
        assertEquals(checking, plan(budgetId = household)?.itemOf(old)?.budgetAccountId)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("A plan of a Budget that is not served, or whose Budget Account the Budget App no longer lists, holds no retry of an unsettled send")
    fun unsettledSendNotRetriedWhenNotServedOrNotListed() {
        val old = transaction(kestrelChecking, -42_500, TransactionStatus.OutcomeUnknown)
        sent(old, checking, SentRecordOutcome.Unknown)

        assertNull(plan(notListed = setOf(checking)))
        budgets.replaceAll { if (it.id == household) it.copy(served = false) else it }
        assertNull(plan())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("A retry only while the status is Outcome Unknown: an unsettled send of a Bank Transaction a read found held yields no item")
    fun retryOnlyWhileOutcomeUnknown() {
        val found = transaction(kestrelChecking, -42_500, TransactionStatus.AlreadyInBudgetApp)
        sent(found, checking, SentRecordOutcome.Unknown)
        val shownNew = transaction(kestrelChecking, -12_000, TransactionStatus.New)
        sent(shownNew, checking, SentRecordOutcome.NotYetKnown)

        assertNull(plan())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("At most one item for a Bank Transaction: an unsettled send beside a Rejected Re-upload is only its own retry")
    fun oneItemForABankTransaction() {
        val both = transaction(kestrelChecking, -42_500, null)
        val unsettled = sent(both, checking, SentRecordOutcome.Unknown)
        sent(both, checking, SentRecordOutcome.Rejected, occurrence = 1)
        decided(both, ReviewChoice.ReUpload)

        compared()
        assertEquals(TransactionStatus.OutcomeUnknown, transactions.single { it.id == both.id }.status)
        val built = requireNotNull(plan())

        assertEquals(1, built.items.count { it.storedBankTransaction == both.id })
        assertEquals(unsettled.id, built.itemOf(both)?.reusedSentRecordId)
        assertEquals(listOf(both.id), built.eligible.map { it.storedBankTransaction })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("A retry is counted as a resend among the transactions to create")
    fun retryCountsAsNew() {
        val old = transaction(kestrelChecking, -42_500, TransactionStatus.OutcomeUnknown)
        sent(old, checking, SentRecordOutcome.Unknown)
        transaction(kestrelChecking, -10_000, TransactionStatus.New)

        val built = requireNotNull(plan())

        assertEquals(2, built.newCount)
        assertEquals(UploadKind.New, built.eligible.single { it.storedBankTransaction == old.id }.uploadKind)
    }
}

/** UC-004 A13 in the retry table of ADR-007 §4: a Re-upload is a new send under the next occurrence; a rejected one is retried under its own (G-46 (a)). */
class UC004ReUploadInAnUploadPlanTest : PlanGroundFixture() {

    @ParameterizedTest(name = "outcome {0}")
    @ValueSource(strings = ["Written", "AlreadyPresent", "OperatorSetAside"])
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-003", "BR-009"])
    @DisplayName("Row 'counted or set aside, with Re-upload': a new send under the next free occurrence, an ordinary transaction to the current mapping")
    fun reUploadIsANewSendUnderTheNextOccurrence(outcome: String) {
        val gone = transaction(kestrelChecking, -42_500, TransactionStatus.New)
        sent(gone, reserve, SentRecordOutcome.valueOf(outcome), sentAsTransfer = true)
        held(gone, reserve, BudgetAppTransactionState.Deleted)
        decided(gone, ReviewChoice.ReUpload)

        val item = requireNotNull(plan()?.itemOf(gone))

        assertEquals(1, item.occurrence)
        assertEquals(reUploadIdentifier(gone.importIdentifier, 1), item.importIdentifier)
        assertEquals(checking, item.budgetAccountId)
        assertEquals(UploadWriteKind.Create, item.kind)
        assertNull(item.reusedSentRecordId)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("S-B-107: a send the Operator confirmed is in the Budget App; a Re-upload decision it cannot be offered sends nothing")
    fun operatorConfirmedIsNeverSentAgain() {
        val confirmed = transaction(kestrelChecking, -42_500, TransactionStatus.New)
        sent(confirmed, checking, SentRecordOutcome.OperatorConfirmed)
        held(confirmed, checking, BudgetAppTransactionState.Deleted)
        decided(confirmed, ReviewChoice.ReUpload)

        assertNull(plan())
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A11: Doubtful Transfer Leg", businessRules = ["BR-009"])
    @DisplayName("S-B-107: a Re-upload of a Transfer Leg never sent rejoins its Transfer: one linked transfer at occurrence 1 under that occurrence's Import Identifier")
    fun reUploadOfATransferLegNeverSentRejoinsItsTransfer() {
        val move = transfer(checking, reserve, 100_000)
        val outflow = transaction(kestrelChecking, -100_000, TransactionStatus.TransferLeg, transferId = move.id)
        val inflow = transaction(kestrelSavings, 100_000, TransactionStatus.TransferLeg, transferId = move.id)
        decided(outflow, ReviewChoice.ReUpload)

        val built = requireNotNull(plan())

        val item = requireNotNull(built.itemOf(outflow))
        assertNull(built.itemOf(inflow))
        assertEquals(UploadWriteKind.LinkedTransfer, item.kind)
        assertEquals(reserve, item.transferBudgetAccountId)
        assertEquals(1, item.occurrence)
        assertEquals(reUploadIdentifier(outflow.importIdentifier, 1), item.importIdentifier)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-003"])
    @DisplayName("G-46 (a): a Re-upload the Budget App rejected is sent again under its own occurrence, as a retry of its Sent Record")
    fun rejectedReUploadIsRetriedUnderItsOccurrence() {
        val gone = transaction(kestrelChecking, -42_500, TransactionStatus.New)
        sent(gone, checking, SentRecordOutcome.Written)
        held(gone, checking, BudgetAppTransactionState.Deleted)
        decided(gone, ReviewChoice.ReUpload, at = now.minus(java.time.Duration.ofDays(3)))
        val rejected = sent(gone, checking, SentRecordOutcome.Rejected, occurrence = 1)

        val item = requireNotNull(plan()?.itemOf(gone))

        assertEquals(1, item.occurrence)
        assertEquals(rejected.id, item.reusedSentRecordId)
        assertEquals(reUploadIdentifier(gone.importIdentifier, 1), item.importIdentifier)
    }
}

/** UC-008 BR-006 in O-6: a Bank Account whose Import Identifier key is not kept gives no item. */
class UC008IdentifierKeyInAnUploadPlanTest : PlanGroundFixture() {

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("ADR-008 §2a: a Bank Account without an identifier key yields no item of any kind, a retry included")
    fun noKeyNoItem() {
        bankAccounts.replaceAll { if (it.id == kestrelChecking) bankAccount(kestrelChecking, "Kestrel Checking", checking, key = null) else it }
        transaction(kestrelChecking, -42_500, TransactionStatus.New)
        val old = transaction(kestrelChecking, -12_000, TransactionStatus.OutcomeUnknown)
        sent(old, checking, SentRecordOutcome.Unknown)

        assertNull(plan())
    }
}
