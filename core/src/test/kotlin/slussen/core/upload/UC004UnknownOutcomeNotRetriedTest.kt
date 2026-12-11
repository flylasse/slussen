package slussen.core.upload

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.comparison.ComparisonWindows
import slussen.core.comparison.SentRecords
import slussen.core.comparison.UnknownRetry
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredBankTransaction
import slussen.core.review.Ruled
import slussen.core.review.ReviewRules
import slussen.core.review.Undecidable
import slussen.core.port.TransactionStatus
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.ExampleData.EUR
import java.time.LocalDate

/**
 * UC-004 A13 and UC-006 BR-007 agree (review of C5a, owed to C6): an unknown send that the Upload Plan never retries,
 * because its Bank Account is a Retired Account or of another currency, or because it was sent as a linked transfer
 * whose other Budget Account is not known, not listed or cannot be linked, is answered "cannot be retried" by
 * [SentRecords.unknownRetry] and by the review, so that the Operator is offered A13 instead of waiting for a retry that
 * never comes. Invented data only (C-005).
 */
@DisplayName("UC-004: Review Doubtful Transactions, an unknown outcome the Upload Plan never retries")
class UC004UnknownOutcomeNotRetriedTest : PlanGroundFixture() {
    private val windows = ComparisonWindows(
        uploadWindowDays = 7, fileUploadWindowDays = 60, matchingDateWindowDays = 10, transferPairingDays = 5, lonelyTransferGraceDays = 6,
        today = LocalDate.of(2026, 10, 15),
    )

    private fun retry(transaction: StoredBankTransaction, linked: Boolean = true, notListed: Set<Long> = emptySet()): UnknownRetry? =
        SentRecords.unknownRetry(transaction.id, dataOf(household), refusesReusedImportIdentifier = true, notListed = notListed, linkedTransfers = linked, linkedTo = linkedTo.toMap())

    private fun reviewed(transaction: StoredBankTransaction, linked: Boolean = true, notListed: Set<Long> = emptySet()): Ruled =
        ReviewRules.standingOf(transaction.id, dataOf(household), windows, budgetAppRefusesReusedImportIdentifier = true, notListed = notListed, budgetAppLinksTransfers = linked)

    private fun cannotBeRetried(ruled: Ruled): Boolean = (ruled as Ruled.Stands).standing.cannotBeRetried

    /** A move from Kestrel Checking to Reserve Savings sent as a linked transfer, its outcome unknown. */
    private fun linkedSend(otherSideKnown: Boolean = true): StoredBankTransaction {
        val outflow = transfer(checking, reserve, 100_000)
        val move = transaction(kestrelChecking, -100_000, TransactionStatus.OutcomeUnknown, transferId = outflow.id)
        val record = sent(move, checking, SentRecordOutcome.Unknown, sentAsTransfer = true)
        if (otherSideKnown) linkedTo[record.id] = reserve
        return move
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A control: a linked send whose other Budget Account is known and listed is retried by the plan and by the review alike")
    fun aLinkedSendWithItsOtherSideIsRetried() {
        val move = linkedSend()

        assertNotNull(plan()?.itemOf(move))
        assertEquals(UnknownRetry.Retried, retry(move))
        assertFalse(cannotBeRetried(reviewed(move)))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A linked send whose other Budget Account the Budget App no longer lists: no item, and A13 is offered")
    fun aLinkedSendToAnUnlistedOtherSideCannotBeRetried() {
        val move = linkedSend()

        assertNull(plan(notListed = setOf(reserve))?.itemOf(move))
        assertEquals(UnknownRetry.CannotBeRetried, retry(move, notListed = setOf(reserve)))
        assertTrue(cannotBeRetried(reviewed(move, notListed = setOf(reserve))))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A linked send whose other Budget Account is not known (no plan line, no Transfer): no item, and A13 is offered")
    fun aLinkedSendWithoutItsOtherSideCannotBeRetried() {
        val move = transaction(kestrelChecking, -100_000, TransactionStatus.OutcomeUnknown)
        sent(move, checking, SentRecordOutcome.Unknown, sentAsTransfer = true)

        assertNull(plan()?.itemOf(move))
        assertEquals(UnknownRetry.CannotBeRetried, retry(move))
        assertTrue(cannotBeRetried(reviewed(move)))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A linked send while the Budget App's part declares no linked transfers: no item, and A13 is offered")
    fun aLinkedSendWithoutLinkedTransfersCannotBeRetried() {
        val move = linkedSend()

        assertNull(plan(profile = profile(linked = false))?.itemOf(move))
        assertEquals(UnknownRetry.CannotBeRetried, retry(move, linked = false))
        assertTrue(cannotBeRetried(reviewed(move, linked = false)))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A send from a Bank Account of another currency than its Budget: no item, and A13 is offered")
    fun aSendOfAnotherCurrencyCannotBeRetried() {
        val old = transaction(kestrelChecking, -42_500, TransactionStatus.OutcomeUnknown)
        sent(old, checking, SentRecordOutcome.Unknown)
        bankAccounts.replaceAll { if (it.id == kestrelChecking) it.copy(currency = EUR) else it }

        assertNull(plan()?.itemOf(old))
        assertEquals(UnknownRetry.CannotBeRetried, retry(old))
        assertTrue(cannotBeRetried(reviewed(old)))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A send of a Retired Account: no item and no retry; its review says the Bank Account is not compared (UC-009 A4), until it is restored")
    fun aSendOfARetiredAccountCannotBeRetried() {
        val old = transaction(kestrelChecking, -42_500, TransactionStatus.OutcomeUnknown)
        sent(old, checking, SentRecordOutcome.Unknown)
        bankAccounts.replaceAll { if (it.id == kestrelChecking) it.copy(retired = true) else it }

        assertNull(plan()?.itemOf(old))
        assertEquals(UnknownRetry.CannotBeRetried, retry(old))
        assertEquals(Ruled.Cannot(Undecidable.BankAccountNotCompared), reviewed(old))
    }
}
