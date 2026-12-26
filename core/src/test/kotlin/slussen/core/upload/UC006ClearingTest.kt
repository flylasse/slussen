package slussen.core.upload

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredTransferCounterpart
import slussen.core.port.TransferCounterpartState
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.budgetapp.ClearResult
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.TransactionLookup
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.ScriptedBudgetAppWriter.ClearScript
import slussen.testing.ScriptedBudgetAppWriter.Script

/**
 * Step 10 of UC-006 with A11 (ADR-007 §6 step 8, O-14; B-01, B-02): only what the confirmed plan states is cleared, the
 * counterpart of a linked transfer only once the defined read resolved it, and no clearing changes a Sent Record.
 */
class UC006ClearingTest : UploadWritingFixture() {

    private suspend fun transferPlan(clearCounterpart: Boolean = true): Pair<StoredBankTransaction, Long> {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val leg = stored(checking, "move-1", -100_000)
        val plan = planted(
            household(),
            listOf(sendItem(1, leg, budgetAccountId("Checking"), UploadWriteKind.LinkedTransfer, budgetAccountId("Reserve Savings"), clearCounterpart)),
        )
        return leg to plan.id
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-009", "BR-010", "BR-011"])
    @DisplayName("B-01: a Transfer with both Transfer Legs present is written once and its counterpart, resolved by the defined read, is marked Cleared in the same Upload")
    fun bothLegsClearedInTheSameUpload() = runTest {
        val (leg, planId) = transferPlan()

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(planId))

        assertEquals(listOf(ClearingResult.Cleared), written.clearings.map { it.result })
        assertEquals(listOf("cp-${leg.importIdentifier}"), writer.clearCalls.map { it.counterpartReference })
        assertEquals(listOf("budget-household" to "ref-${leg.importIdentifier}", "budget-household" to "cp-${leg.importIdentifier}"), slice.budgetApp.reader.transactionReads)
        val record = requireNotNull(record(leg.id))
        assertTrue(record.sentAsTransfer)
        val counterpart = slice.copyStore.transferCounterparts.single { it.sentRecordId == record.id }
        assertEquals(TransferCounterpartState.Cleared, counterpart.state)
        assertEquals("cp-${leg.importIdentifier}", counterpart.budgetAppReference)
        assertEquals(budgetAccountId("Reserve Savings"), counterpart.budgetAccountId)
        assertEquals(listOf(ClearingResult.Cleared), uploads.outcome(household())?.clearings?.map { it.second })
    }

    @ParameterizedTest(name = "the Comparison after the Upload ran: {0}")
    @ValueSource(booleans = [true, false])
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-010", "BR-011", "BR-019"])
    @DisplayName("A11, S-B-131: a linked transfer the Budget App matched to one it already held is told as matched, in the outcome and read back, once the Comparison after the Upload read the match; the typed transfer's side is neither cleared nor recorded; until then it is left uncleared")
    fun aMatchedLinkedTransferIsToldAsMatched(compared: Boolean) = runTest {
        val (_, planId) = transferPlan()
        matchesLinkedTransfers = true
        writer.afterWrite = { if (!compared) failing += "budget-household" }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(planId))

        val expected = if (compared) ClearingResult.MatchedByTheBudgetApp else ClearingResult.LeftUncleared
        assertEquals(compared, written.compared)
        assertEquals(listOf(expected), written.clearings.map { it.result })
        assertEquals(listOf(expected), uploads.outcome(household())?.clearings?.map { it.second })
        assertTrue(writer.clearCalls.isEmpty())
        assertTrue(slice.copyStore.transferCounterparts.isEmpty())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-010", "BR-019"])
    @DisplayName("A11, S-B-131: a linked transfer the Budget App matched to an entry that is no transfer is never told as matched to a transfer it already held")
    fun aMatchToAPlainEntryIsNotToldAsATransfer() = runTest {
        val (_, planId) = transferPlan()
        matchesLinkedTransfers = true
        matchesAPlainEntry = true

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(planId))

        assertEquals(listOf(ClearingResult.LeftUncleared), written.clearings.map { it.result })
        assertEquals(listOf(ClearingResult.LeftUncleared), uploads.outcome(household())?.clearings?.map { it.second })
        assertTrue(writer.clearCalls.isEmpty())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-009", "BR-010"])
    @DisplayName("B-01, A11: when the leg's answer is lost, nothing is cleared now and no counterpart is guessed")
    fun legAnswerLostClearsNothing() = runTest {
        val (leg, planId) = transferPlan()
        writer.script = { Script.WrittenAnswerLost }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(planId))

        assertEquals(listOf(ClearingResult.LeftUncleared), written.clearings.map { it.result })
        assertTrue(writer.clearCalls.isEmpty())
        assertEquals(1, copiesHeld("ba-checking", leg.importIdentifier))
        assertTrue(slice.budgetApp.reader.transactionReads.isEmpty())
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["other Budget Account", "same amount", "not found"])
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-011"])
    @DisplayName("ADR-007 §6 step 8: a link that names no transaction of the other Budget Account with the opposite amount clears nothing")
    fun mismatchedLinkClearsNothing(mismatch: String) = runTest {
        val (leg, planId) = transferPlan()
        val modelled = slice.budgetApp.reader.transactionAnswer
        slice.budgetApp.reader.transactionAnswer = { budget, reference ->
            val answer = modelled(budget, reference)
            val found = ((answer as? ReadResult.Answered)?.value as? TransactionLookup.Found)?.transaction
            if (found == null || reference == "ref-${leg.importIdentifier}") {
                answer
            } else {
                when (mismatch) {
                    "other Budget Account" -> ReadResult.Answered(TransactionLookup.Found(found.copy(budgetAccountReference = "ba-rewards")))
                    "same amount" -> ReadResult.Answered(TransactionLookup.Found(found.copy(amount = leg.amount)))
                    else -> ReadResult.Answered(TransactionLookup.NotFound)
                }
            }
        }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(planId))

        assertEquals(listOf(ClearingResult.LeftUncleared), written.clearings.map { it.result })
        assertTrue(writer.clearCalls.isEmpty())
        assertEquals(SentRecordOutcome.Written, outcomeOf(leg.id))
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["NotCleared", "ClearedAnswerLost", "NotReceived"])
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-010"])
    @DisplayName("A11: when marking the counterpart Cleared fails or its answer is lost, the counterpart is recorded Uncleared and the leg stays Written")
    fun clearingFailsLeavesItUncleared(failure: String) = runTest {
        val (leg, planId) = transferPlan()
        writer.clearScript = {
            when (failure) {
                "NotCleared" -> ClearScript.Answers(ClearResult.NotCleared)
                "ClearedAnswerLost" -> ClearScript.ClearedAnswerLost
                else -> ClearScript.NotReceived
            }
        }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(planId))

        assertEquals(listOf(ClearingResult.LeftUncleared), written.clearings.map { it.result })
        assertEquals(1, writer.clearCalls.size)
        val record = requireNotNull(record(leg.id))
        assertEquals(SentRecordOutcome.Written, record.outcome)
        val counterpart = slice.copyStore.transferCounterparts.single { it.sentRecordId == record.id }
        // The Comparison after may reconcile it from the Budget App's stored `cleared` (S-12); the Upload itself never records it Cleared.
        assertTrue(counterpart.state == TransferCounterpartState.Uncleared || failure == "ClearedAnswerLost")
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A10: Budget App Cannot Link a Transfer", businessRules = ["BR-016"])
    @DisplayName("BR-016: a linked transfer whose clearing intent is off is written and nothing is read or cleared")
    fun noClearingIntentNoClearing() = runTest {
        val (_, planId) = transferPlan(clearCounterpart = false)

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(planId))

        assertTrue(written.clearings.isEmpty())
        assertTrue(writer.clearCalls.isEmpty())
        assertTrue(slice.budgetApp.reader.transactionReads.isEmpty())
    }

    @ParameterizedTest(name = "answered {0}")
    @ValueSource(strings = ["Cleared", "NotCleared", "Unknown", "a failure"])
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-010", "BR-011"])
    @DisplayName("B-02: a plan with only ClearCounterpart items stores a counterpart Cleared only on the answer Cleared, and inserts, resets or changes no Sent Record")
    fun onlyClearingItems(answer: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val earlier = stored(checking, "earlier-1", -50_000)
        val record = sent(earlier, budgetAccountId("Checking"), SentRecordOutcome.Written).let { planted ->
            val withTransfer = planted.copy(sentAsTransfer = true, budgetAppReference = "ref-earlier")
            slice.copyStore.sentRecords.replaceAll { if (it.id == planted.id) withTransfer else it }
            withTransfer
        }
        val counterpart = StoredTransferCounterpart(7_777, record.id, budgetAccountId("Reserve Savings"), "cp-earlier", TransferCounterpartState.Uncleared, null, null)
        slice.copyStore.transferCounterparts += counterpart
        counterpartInBudgetApp("ba-reserve", "cp-earlier", 50_000, cleared = false)
        val recordsBefore = slice.copyStore.sentRecords.toList()
        val item = UploadPlanItem(
            position = 1, kind = UploadWriteKind.ClearCounterpart, budgetAccountId = counterpart.budgetAccountId,
            transferCounterpartId = counterpart.id, counterpartReference = counterpart.budgetAppReference,
        )
        val plan = planted(household(), listOf(item))
        when (answer) {
            "NotCleared" -> writer.clearScript = { ClearScript.Answers(ClearResult.NotCleared) }
            "Unknown" -> writer.clearScript = { ClearScript.Answers(ClearResult.Unknown) }
            "a failure" -> writer.beforeClear = { throw IllegalStateException("The invented Budget App of this test failed.") }
        }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        val cleared = answer == "Cleared"
        assertTrue(written.items.isEmpty())
        assertEquals(listOf(if (cleared) ClearingResult.Cleared else ClearingResult.LeftUncleared), written.clearings.map { it.result })
        assertTrue(writer.createCalls.isEmpty())
        assertEquals(listOf("cp-earlier"), writer.clearCalls.map { it.counterpartReference })
        val after = slice.copyStore.transferCounterparts.single { it.id == counterpart.id }
        assertEquals(if (cleared) TransferCounterpartState.Cleared else TransferCounterpartState.Uncleared, after.state)
        if (!cleared) assertEquals(null, after.clearedAt)
        assertEquals(recordsBefore, slice.copyStore.sentRecords.toList())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-010", "BR-011"])
    @DisplayName("S-B-119: a new linked transfer's counterpart that the defined read shows cleared or settled already is recorded Cleared and no markCleared is sent")
    fun newCounterpartClearedAlreadyIsNotWritten() = runTest {
        val (leg, planId) = transferPlan()
        val modelled = slice.budgetApp.reader.transactionAnswer
        slice.budgetApp.reader.transactionAnswer = { budget, reference ->
            val answer = modelled(budget, reference)
            val found = ((answer as? ReadResult.Answered)?.value as? TransactionLookup.Found)?.transaction
            if (found != null && reference == "cp-${leg.importIdentifier}") ReadResult.Answered(TransactionLookup.Found(found.copy(cleared = true))) else answer
        }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(planId))

        assertEquals(listOf(ClearingResult.Cleared), written.clearings.map { it.result })
        assertTrue(writer.clearCalls.isEmpty(), "a markCleared was sent to a counterpart cleared already")
        val record = requireNotNull(record(leg.id))
        assertEquals(TransferCounterpartState.Cleared, slice.copyStore.transferCounterparts.single { it.sentRecordId == record.id }.state)
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["cleared already", "not found", "in another Budget Account", "read failed", "token refused"])
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-010", "BR-011"])
    @DisplayName("S-B-119: a ClearCounterpart item's counterpart is read right before it is marked; cleared already, it is recorded Cleared with no write; not found in its Budget Account, or the read not answered, nothing is written and it stays Uncleared; a refusal of the token ends the clearing")
    fun clearingItemReadFirst(case: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val earlier = stored(checking, "earlier-1", -50_000)
        val record = sent(earlier, budgetAccountId("Checking"), SentRecordOutcome.Written).let { planted ->
            val withTransfer = planted.copy(sentAsTransfer = true, budgetAppReference = "ref-earlier")
            slice.copyStore.sentRecords.replaceAll { if (it.id == planted.id) withTransfer else it }
            withTransfer
        }
        val counterpart = StoredTransferCounterpart(7_778, record.id, budgetAccountId("Reserve Savings"), "cp-earlier", TransferCounterpartState.Uncleared, null, null)
        slice.copyStore.transferCounterparts += counterpart
        when (case) {
            "cleared already" -> counterpartInBudgetApp("ba-reserve", "cp-earlier", 50_000, cleared = true)
            "in another Budget Account" -> counterpartInBudgetApp("ba-rewards", "cp-earlier", 50_000, cleared = false)
            "read failed" -> slice.budgetApp.reader.transactionAnswer = { _, _ -> ReadResult.TransientFailure(slussen.pluginapi.request.FailureKind.ServiceUnavailable) }
            "token refused" -> slice.budgetApp.reader.transactionAnswer = { _, _ -> ReadResult.CredentialsRefused }
        }
        val item = UploadPlanItem(
            position = 1, kind = UploadWriteKind.ClearCounterpart, budgetAccountId = counterpart.budgetAccountId,
            transferCounterpartId = counterpart.id, counterpartReference = counterpart.budgetAppReference,
        )
        val plan = planted(household(), listOf(item))

        val confirmation = confirm(plan.id)

        assertTrue(writer.clearCalls.isEmpty(), "a markCleared was sent: $case")
        assertEquals(listOf("budget-household" to "cp-earlier"), slice.budgetApp.reader.transactionReads)
        val after = slice.copyStore.transferCounterparts.single { it.id == counterpart.id }
        if (case == "cleared already") {
            assertEquals(listOf(ClearingResult.Cleared), assertInstanceOf(Confirmation.Written::class.java, confirmation).clearings.map { it.result })
            assertEquals(TransferCounterpartState.Cleared, after.state)
        } else {
            assertEquals(TransferCounterpartState.Uncleared, after.state)
            if (case != "token refused") {
                assertEquals(listOf(ClearingResult.LeftUncleared), assertInstanceOf(Confirmation.Written::class.java, confirmation).clearings.map { it.result })
            }
        }
    }
}
