package slussen.core.upload

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.TransactionStatus
import slussen.core.port.TransferCounterpartState
import slussen.core.port.UploadKind
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import java.time.Duration

/**
 * O-6's write set beyond the retry table (ADR-007 §4; UC-006 BR-002, BR-008 to BR-010, BR-015, BR-016, A10): linked
 * transfers through one Transfer Leg, the capability fallbacks, the clearing items, a doubtful Transfer kept out, the
 * side not settled of a linked transfer (S-B-97), a New Transfer Leg as an ordinary transaction, a plan of one Bank
 * Account, the counts, totals and expiry, and payee and memo shortened by the one rule.
 */
class UC006PlanContentTest : PlanGroundFixture() {

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-009"])
    @DisplayName("BR-009: a Transfer with both Transfer Legs is one linked transfer through the outflow leg, its counterpart cleared in the same Upload")
    fun bothLegsOneLinkedTransfer() {
        val move = transfer(checking, reserve, 100_000)
        val outflow = transaction(kestrelChecking, -100_000, TransactionStatus.TransferLeg, transferId = move.id)
        val inflow = transaction(kestrelSavings, 100_000, TransactionStatus.TransferLeg, transferId = move.id)

        val built = requireNotNull(plan())

        val item = requireNotNull(built.itemOf(outflow))
        assertNull(built.itemOf(inflow))
        assertEquals(UploadWriteKind.LinkedTransfer, item.kind)
        assertEquals(reserve, item.transferBudgetAccountId)
        assertEquals(true, item.clearCounterpart)
        assertEquals(1, built.counterpartCount)
        assertEquals(UploadKind.LinkedTransfer, built.eligible.single().uploadKind)
        assertTrue(built.eligible.single().clearCounterpart)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-009"])
    @DisplayName("BR-009: a Lonely Transfer is linked through its one leg, and its counterpart stays uncleared")
    fun lonelyTransferStaysUncleared() {
        val move = transfer(checking, reserve, 100_000)
        val outflow = transaction(kestrelChecking, -100_000, TransactionStatus.TransferLeg, transferId = move.id)

        val item = requireNotNull(plan()?.itemOf(outflow))

        assertEquals(UploadWriteKind.LinkedTransfer, item.kind)
        assertEquals(false, item.clearCounterpart)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A10: Budget App Cannot Link a Transfer", businessRules = ["BR-009"])
    @DisplayName("A10: without linked transfers each Transfer Leg is planned as an ordinary transaction")
    fun withoutLinkedTransfersBothLegsAreOrdinary() {
        val move = transfer(checking, reserve, 100_000)
        val outflow = transaction(kestrelChecking, -100_000, TransactionStatus.TransferLeg, transferId = move.id)
        val inflow = transaction(kestrelSavings, 100_000, TransactionStatus.TransferLeg, transferId = move.id)

        val built = requireNotNull(plan(profile = profile(linked = false)))

        assertEquals(UploadWriteKind.Create, built.itemOf(outflow)?.kind)
        assertEquals(UploadWriteKind.Create, built.itemOf(inflow)?.kind)
        assertEquals(0, built.counterpartCount)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-008", "BR-016"])
    @DisplayName("BR-008, BR-016: without the Cleared marker, or with Upload as Cleared off, everything is uncleared and nothing is marked Cleared")
    fun unclearedWithoutMarkerOrSetting() {
        val move = transfer(checking, reserve, 100_000)
        transaction(kestrelChecking, -100_000, TransactionStatus.TransferLeg, transferId = move.id)
        transaction(kestrelSavings, 100_000, TransactionStatus.TransferLeg, transferId = move.id)
        val earlier = transaction(kestrelCard, -5_000, TransactionStatus.AlreadyInBudgetApp)
        val settledBy = transaction(kestrelSavings, 5_000, TransactionStatus.ArrivedAsTransferCounterpart)
        counterpart(sent(earlier, rewards, SentRecordOutcome.Written, sentAsTransfer = true), reserve, TransferCounterpartState.Uncleared, settledBy.id)

        listOf(plan(profile = profile(clearedMarker = false)), plan(uploadAsCleared = false)).forEach { built ->
            assertNotNull(built)
            assertTrue(built!!.items.all { it.cleared == false })
            assertTrue(built.items.none { it.kind == UploadWriteKind.ClearCounterpart })
            assertTrue(built.items.filter { it.kind == UploadWriteKind.LinkedTransfer }.all { it.clearCounterpart == false })
            assertEquals(0, built.counterpartCount)
        }
        assertTrue(plan()!!.items.filter { it.kind != UploadWriteKind.ClearCounterpart }.all { it.cleared == true })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-010", "BR-016"])
    @DisplayName("BR-010, A11: a plan with only clearing items names each uncleared Transfer Counterpart whose other side arrived, and no Sent Record")
    fun onlyClearingItems() {
        val earlier = transaction(kestrelCard, -5_000, TransactionStatus.AlreadyInBudgetApp)
        val settledBy = transaction(kestrelSavings, 5_000, TransactionStatus.ArrivedAsTransferCounterpart)
        val record = sent(earlier, rewards, SentRecordOutcome.Written, sentAsTransfer = true)
        val toClear = counterpart(record, reserve, TransferCounterpartState.Uncleared, settledBy.id)
        val lonelyStill = transaction(kestrelChecking, -7_000, TransactionStatus.AlreadyInBudgetApp)
        counterpart(sent(lonelyStill, checking, SentRecordOutcome.Written, sentAsTransfer = true), rewards, TransferCounterpartState.Uncleared, null)
        val clearedAlready = transaction(kestrelChecking, -8_000, TransactionStatus.AlreadyInBudgetApp)
        counterpart(sent(clearedAlready, checking, SentRecordOutcome.Written, sentAsTransfer = true), reserve, TransferCounterpartState.Cleared, settledBy.id)

        val built = requireNotNull(plan())

        val item = built.items.single()
        assertEquals(UploadWriteKind.ClearCounterpart, item.kind)
        assertEquals(toClear.id, item.transferCounterpartId)
        assertEquals(toClear.budgetAppReference, item.counterpartReference)
        assertNull(item.importIdentifier)
        assertNull(item.reusedSentRecordId)
        assertTrue(built.eligible.isEmpty())
        assertEquals(1, built.counterpartCount)
        assertEquals(0, built.newCount)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002"])
    @DisplayName("BR-002: a plan of one Bank Account holds what is written through its Bank Transactions and the clearings in its Budget Account; a Transfer through the other leg is not in it")
    fun planOfOneBankAccount() {
        val mine = transaction(kestrelSavings, -3_000, TransactionStatus.New)
        transaction(kestrelChecking, -4_000, TransactionStatus.New)
        val move = transfer(checking, reserve, 100_000)
        transaction(kestrelChecking, -100_000, TransactionStatus.TransferLeg, transferId = move.id)
        transaction(kestrelSavings, 100_000, TransactionStatus.TransferLeg, transferId = move.id)
        val earlier = transaction(kestrelCard, -5_000, TransactionStatus.AlreadyInBudgetApp)
        val settledBy = transaction(kestrelSavings, 5_000, TransactionStatus.ArrivedAsTransferCounterpart)
        val inMine = counterpart(sent(earlier, rewards, SentRecordOutcome.Written, sentAsTransfer = true), reserve, TransferCounterpartState.Uncleared, settledBy.id)

        val built = requireNotNull(plan(bankAccountId = kestrelSavings))

        assertEquals(listOf(mine.id), built.eligible.map { it.storedBankTransaction })
        assertEquals(inMine.id, built.items.single { it.kind == UploadWriteKind.ClearCounterpart }.transferCounterpartId)
        assertEquals(kestrelSavings, built.bankAccountId)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002", "BR-003"])
    @DisplayName("Steps 2-3: the counts, totals and expiry come from the items; a Match For Typed Entry is counted apart; positions run from 1")
    fun countsTotalsAndExpiry() {
        transaction(kestrelChecking, -42_500, TransactionStatus.New)
        transaction(kestrelChecking, 150_000, TransactionStatus.New)
        transaction(kestrelCard, -7_250, TransactionStatus.MatchForTypedEntry)
        transaction(kestrelChecking, -1_000, TransactionStatus.NeedsReview)

        val built = requireNotNull(plan())

        assertEquals(2, built.newCount)
        assertEquals(1, built.matchCount)
        assertEquals(Amount(150_000), built.totalInflow)
        assertEquals(Amount(49_750), built.totalOutflow)
        assertEquals(now.plus(Duration.ofMinutes(10)), built.expiresAt)
        assertEquals((1..3).toList(), built.items.map { it.position })
        assertEquals(UploadKind.MatchForTypedEntry, built.eligible.single { it.uploadKind == UploadKind.MatchForTypedEntry }.uploadKind)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A1: Nothing to Upload")
    @DisplayName("A1: a scope with no Eligible Transaction and no Transfer Counterpart to mark Cleared gives no plan")
    fun nothingToUpload() {
        transaction(kestrelChecking, -1_000, TransactionStatus.NeedsReview)
        transaction(kestrelChecking, -2_000, TransactionStatus.TooOld)

        assertNull(plan())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-015"])
    @DisplayName("BR-015: payee and memo are sent shortened to the accepted length at a code point, never inside a surrogate pair; the Import Identifier is the full text's")
    fun payeeAndMemoShortened() {
        val long = transaction(kestrelChecking, -42_500, TransactionStatus.New, payee = "Corner Grocer of the Long Name", memo = "ab😀cd")

        val item = requireNotNull(plan(profile = profile(payeeMax = 12, memoMax = 3))?.itemOf(long))

        assertEquals("Corner Groce", item.payeeSent)
        assertEquals("ab", item.memoSent)
        assertEquals(long.importIdentifier, item.importIdentifier)
        assertEquals("ab😀", UploadPlanRules.shortened("ab😀cd", 4))
        assertEquals("short", UploadPlanRules.shortened("short", 5))
        assertNull(UploadPlanRules.shortened(null, 5))
        assertFalse(UploadPlanRules.shortened("😀", 1)!!.any { Character.isSurrogate(it) })
    }
}

/** UC-005 rules O-6 applies to Transfers (ADR-007 §4): a doubtful Transfer Leg, the side not settled of a linked transfer (S-B-97) and a side in a Retired Account. */
class UC005TransfersInAnUploadPlanTest : PlanGroundFixture() {

    @Test
    @UseCase(id = "UC-005", scenario = "A9: Transfer With a Doubtful Transfer Leg", businessRules = ["BR-013"])
    @DisplayName("S-17: a Transfer with a Transfer Leg that is doubtful, Deferred or Already In Budget App yields no item from either side; decided as Import Anyway it is planned")
    fun doubtfulTransferYieldsNothing() {
        listOf(TransactionStatus.NeedsReview, TransactionStatus.PossibleImportByOtherPath, TransactionStatus.Deferred, TransactionStatus.AlreadyInBudgetApp).forEach { status ->
            transactions.clear()
            transfers.clear()
            val move = transfer(checking, reserve, 100_000)
            transaction(kestrelChecking, -100_000, TransactionStatus.TransferLeg, transferId = move.id)
            transaction(kestrelSavings, 100_000, status, transferId = move.id)
            assertNull(plan(), "a Transfer Leg $status keeps the Transfer out")
        }
        transactions.clear()
        transfers.clear()
        val move = transfer(checking, reserve, 100_000)
        val outflow = transaction(kestrelChecking, -100_000, TransactionStatus.TransferLeg, transferId = move.id)
        val inflow = transaction(kestrelSavings, 100_000, TransactionStatus.TransferLeg, transferId = move.id)
        decided(inflow, ReviewChoice.ImportAnyway)
        assertEquals(UploadWriteKind.LinkedTransfer, plan()?.itemOf(outflow)?.kind)
    }

    @Test
    @UseCase(id = "UC-005", scenario = "A4: Lonely Transfer", businessRules = ["BR-010"])
    @DisplayName("S-B-97: no ordinary item of the side not settled of a linked transfer of the same plan, in its other Budget Account with that side's amount")
    fun sideNotSettledOfALinkedTransferYieldsNothing() {
        val move = transfer(checking, reserve, 100_000)
        val outflow = transaction(kestrelChecking, -100_000, TransactionStatus.TransferLeg, transferId = move.id)
        val lateSide = transaction(kestrelSavings, 100_000, TransactionStatus.New)
        val other = transaction(kestrelSavings, 99_000, TransactionStatus.New)

        val built = requireNotNull(plan())

        assertEquals(UploadWriteKind.LinkedTransfer, built.itemOf(outflow)?.kind)
        assertNull(built.itemOf(lateSide))
        assertNotNull(built.itemOf(other))
    }

    @Test
    @UseCase(id = "UC-005", scenario = "Main Success Scenario", businessRules = ["BR-015"])
    @DisplayName("UC-005 BR-015: a Transfer with a side in a Retired Account yields no item")
    fun retiredSideYieldsNothing() {
        bankAccounts.replaceAll { if (it.id == kestrelSavings) it.copy(retired = true) else it }
        val move = transfer(checking, reserve, 100_000)
        transaction(kestrelChecking, -100_000, TransactionStatus.TransferLeg, transferId = move.id)
        transaction(kestrelSavings, 100_000, TransactionStatus.TransferLeg, transferId = move.id)

        assertNull(plan())
    }
}

/** UC-004 BR-009 in O-6 (C3 review): a Transfer Leg that is New is planned as an ordinary transaction. */
class UC004NewTransferLegInAnUploadPlanTest : PlanGroundFixture() {

    @Test
    @UseCase(id = "UC-004", scenario = "Main Success Scenario", businessRules = ["BR-009"])
    @DisplayName("C3 review: a Transfer Leg that is New (counterpart changed and Import Anyway, a Re-upload) is planned as an ordinary transaction, never as a linked transfer")
    fun newTransferLegIsOrdinary() {
        val move = transfer(checking, reserve, 100_000)
        val leg = transaction(kestrelChecking, -100_000, TransactionStatus.New, transferId = move.id)
        decided(leg, ReviewChoice.ImportAnyway)

        val item = requireNotNull(plan()?.itemOf(leg))

        assertEquals(UploadWriteKind.Create, item.kind)
        assertNull(item.transferBudgetAccountId)
    }
}

/** UC-008 BR-006 in O-6: nothing is planned into a Budget Account the Budget App no longer lists (G-45). */
class UC008NotListedBudgetAccountInAnUploadPlanTest : PlanGroundFixture() {

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("C5a review: no new send, no retry of a Rejected send, no linked transfer and no clearing into a Budget Account the Budget App's latest list lacked")
    fun nothingIntoABudgetAccountNotListed() {
        val grocer = transaction(kestrelChecking, -42_500, TransactionStatus.New)
        val refused = transaction(kestrelChecking, -12_000, TransactionStatus.New)
        sent(refused, checking, SentRecordOutcome.Rejected)
        val move = transfer(rewards, reserve, 100_000)
        val outflow = transaction(kestrelCard, -100_000, TransactionStatus.TransferLeg, transferId = move.id)
        transaction(kestrelSavings, 100_000, TransactionStatus.TransferLeg, transferId = move.id)
        val earlier = transaction(kestrelCard, -7_000, null)
        val record = sent(earlier, rewards, SentRecordOutcome.Written, sentAsTransfer = true)
        val settledBy = transaction(kestrelSavings, 7_000, TransactionStatus.AlreadyInBudgetApp)
        counterpart(record, reserve, TransferCounterpartState.Uncleared, settledBy = settledBy.id)

        val listed = requireNotNull(plan())
        assertNotNull(listed.itemOf(grocer))
        assertNotNull(listed.itemOf(refused))
        assertEquals(UploadWriteKind.LinkedTransfer, listed.itemOf(outflow)?.kind)
        assertEquals(1, listed.items.count { it.kind == UploadWriteKind.ClearCounterpart })

        val withoutChecking = requireNotNull(plan(notListed = setOf(checking)))
        assertNull(withoutChecking.itemOf(grocer))
        assertNull(withoutChecking.itemOf(refused))

        val withoutReserve = plan(notListed = setOf(reserve))
        assertNull(withoutReserve?.itemOf(outflow))
        assertEquals(0, withoutReserve?.items.orEmpty().count { it.kind == UploadWriteKind.ClearCounterpart })
    }
}
