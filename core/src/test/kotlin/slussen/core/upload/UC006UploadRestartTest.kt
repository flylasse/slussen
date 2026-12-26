package slussen.core.upload

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import slussen.core.port.CoordinatorMode
import slussen.core.port.JournalEventKind
import slussen.core.port.SentRecordOutcome
import slussen.core.port.TransactionStatus
import slussen.core.port.UploadPlanState
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.FakeBudgetApp

/**
 * ADR-007 §8 and §9 (UC-006 BR-019): the process ended between every two steps of a confirmation and its Upload, then
 * started again on the same stored data. What was recorded decides; nothing is sent again on its own, a new confirmed
 * plan sends only what the retry table allows, and the Budget App never holds a transaction twice.
 */
class UC006UploadRestartTest : UploadWritingFixture() {

    /** Makes the process end at [point] of the next confirmation. */
    private fun endAt(point: String) {
        when (point) {
            "checkRead" -> {
                val answer = slice.budgetApp.reader.changesAnswer
                slice.budgetApp.reader.changesAnswer = { throw ProcessEnded(point) }
                restoreReads = { slice.budgetApp.reader.changesAnswer = answer }
            }
            "beforeWrite" -> writer.beforeWrite = { throw ProcessEnded(point) }
            "afterWrite" -> writer.afterWrite = { throw ProcessEnded(point) }
            "beforeClear" -> writer.beforeClear = { throw ProcessEnded(point) }
            "afterClear" -> writer.afterClear = { throw ProcessEnded(point) }
            "readLeg" -> {
                val answer = slice.budgetApp.reader.transactionAnswer
                slice.budgetApp.reader.transactionAnswer = { _, _ -> throw ProcessEnded(point) }
                restoreReads = { slice.budgetApp.reader.transactionAnswer = answer }
            }
            "compareAfter" -> {
                val answer = slice.budgetApp.reader.changesAnswer
                var reads = 0
                slice.budgetApp.reader.changesAnswer = { asked -> if (++reads == 2) throw ProcessEnded(point) else answer(asked) }
                restoreReads = { slice.budgetApp.reader.changesAnswer = answer }
            }
            else -> slice.uploadStore.interrupt = { reached -> if (reached == point) throw ProcessEnded(point) }
        }
    }

    private var restoreReads: () -> Unit = {}

    private suspend fun ended(planId: Long, point: String) {
        endAt(point)
        assertThrows(ProcessEnded::class.java) { kotlinx.coroutines.runBlocking { confirm(planId) } }
        restoreReads()
    }

    @ParameterizedTest(name = "ended at {0}")
    @ValueSource(
        strings = [
            "checkRead", "confirmPlan:before", "confirmPlan:after", "beforeWrite", "afterWrite", "recordOutcomes:after", "compareAfter",
            "finishUpload:before", "finishUpload:after",
        ],
    )
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006", "BR-007", "BR-019"])
    @DisplayName("ADR-007 §8: the process ended at each point of a new send; the restart sends nothing, and a new confirmed plan never writes it twice")
    fun processEndedAtEachPoint(point: String) = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        ended(plan.id, point)
        val callsBefore = writer.calls

        val restart = requireNotNull(restarted())

        assertEquals(callsBefore, writer.calls, "nothing is sent at the start")
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertTrue(slice.copyStore.sentRecords.none { it.outcome == SentRecordOutcome.NotYetKnown })
        val state = slice.uploadStore.plan(plan.id)?.state
        if (point in setOf("checkRead", "confirmPlan:before")) {
            assertEquals(UploadPlanState.Expired, state)
            assertNull(record(grocer.id))
            assertNull(restart.interruptedPlan)
        } else {
            assertEquals(UploadPlanState.Confirmed, state)
            if (point != "finishUpload:after") {
                // C5a review: the Confirmed plan is left with a record of its end.
                assertEquals(plan.id, restart.interruptedPlan)
                assertTrue(slice.journalRecorder.entries.any { it.eventKind == JournalEventKind.Upload && it.details.startsWith("Upload ended at the start") })
            }
        }

        // The Operator uploads again: a new confirmed plan, and only what the retry table allows.
        when (val again = uploads.prepare(UploadScope.WholeBudget(household()))) {
            is Preparation.Prepared -> confirm(again.plan.id)
            else -> Unit
        }

        assertEquals(1, copiesHeld("ba-checking", grocer.importIdentifier))
        assertTrue(noneWrittenTwice())
        assertTrue(outcomeOf(grocer.id) in setOf(SentRecordOutcome.Written, SentRecordOutcome.AlreadyPresent))
    }

    @ParameterizedTest(name = "ended at {0}")
    @ValueSource(strings = ["readLeg", "beforeClear", "afterClear", "recordClearing:after"])
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-006", "BR-010"])
    @DisplayName("ADR-007 §8: the process ended during the clearing; the leg is written once, its outcome kept, and nothing is sent at the start")
    fun processEndedDuringTheClearing(point: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val leg = stored(checking, "move-1", -100_000)
        val plan = planted(
            household(),
            listOf(sendItem(1, leg, budgetAccountId("Checking"), UploadWriteKind.LinkedTransfer, budgetAccountId("Reserve Savings"), true)),
        )
        ended(plan.id, point)
        val callsBefore = writer.calls

        requireNotNull(restarted())

        assertEquals(callsBefore, writer.calls)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertEquals(SentRecordOutcome.Written, outcomeOf(leg.id))
        assertEquals(1, writer.written.size)
        assertTrue(writer.clearCalls.size <= 1)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-019"])
    @DisplayName("S-B-74, S-B-85: after a restart the outcome read back tells a new send answered NotSent from its item, and an unsettled one as Unknown")
    fun readBackAfterARestart() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val notSent = stored(checking, "n-1", -2_000)
        val card = bankAccount("Kestrel Card", "Rewards Card", slussen.core.port.BankAccountType.CreditCard)
        val cut = stored(card, "c-1", -3_000)
        val plan = preparedNow().plan
        writer.script = { slussen.testing.ScriptedBudgetAppWriter.Script.Answers(slussen.pluginapi.budgetapp.ItemOutcome.NotSent("PLANTED-NOT-SENT")) }
        // The process ends after the first Budget Account's outcomes are stored, before the second is sent.
        var stored = 0
        slice.uploadStore.interrupt = { point -> if (point == "recordOutcomes:after" && ++stored == 1) throw ProcessEnded(point) }
        assertThrows(ProcessEnded::class.java) { kotlinx.coroutines.runBlocking { confirm(plan.id) } }

        requireNotNull(restarted())
        val readBack = requireNotNull(uploads.outcome(household()))

        assertEquals(
            mapOf(notSent.id to ReadBackOutcome.NotSent, cut.id to ReadBackOutcome.Unknown),
            readBack.items.associate { it.first.storedBankTransaction to it.second },
        )
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-019"])
    @DisplayName("ADR-007 §8: a restart in each mode: Normal changes nothing, Plan Open expires the plan, Uploading ends the Upload with a record")
    fun restartInEachMode() = runTest {
        serve()
        grocer()
        val normal = requireNotNull(restarted())
        assertEquals(0, normal.expiredPlans)
        assertNull(normal.interruptedPlan)

        val open = preparedNow().plan
        val planOpen = requireNotNull(restarted())
        assertEquals(1, planOpen.expiredPlans)
        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(open.id)?.state)

        val writing = preparedNow().plan
        assertNotEquals(open.id, writing.id)
        ended(writing.id, "confirmPlan:after")
        val uploading = requireNotNull(restarted())
        assertEquals(writing.id, uploading.interruptedPlan)
        assertEquals(1, uploading.unknownSends)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @ParameterizedTest(name = "ended at {0}")
    @ValueSource(strings = ["confirmPlan:after", "afterWrite"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007", "BR-019"])
    @DisplayName("S-B-121: the restart after an Upload cut short sets the Comparison marker in its own commit, so the start gives the statuses again from stored data: the send not known shows Outcome Unknown at once, before any Budget is read, and no marker is left")
    fun restartGivesTheStatusesAgain(point: String) = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        val statusBefore = slice.importStatusStore.bankTransactions.single { it.id == grocer.id }.status
        ended(plan.id, point)
        val readsBefore = slice.budgetApp.reader.changeReads.size

        requireNotNull(restarted())

        assertNotEquals(TransactionStatus.OutcomeUnknown, statusBefore)
        assertEquals(TransactionStatus.OutcomeUnknown, slice.importStatusStore.bankTransactions.single { it.id == grocer.id }.status)
        assertEquals(readsBefore, slice.budgetApp.reader.changeReads.size, "the start read a Budget")
        assertEquals(false, slice.copyStore.pending)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-019"])
    @DisplayName("S-B-121: a restart that cut no Upload short (mode Normal or Plan Open) sets no Comparison marker")
    fun restartWithoutAnUploadSetsNoMarker() = runTest {
        serve()
        grocer()
        requireNotNull(restarted())
        assertEquals(false, slice.copyStore.pending)
        preparedNow()
        val before = slice.stateVersion.value
        requireNotNull(restarted())
        assertEquals(false, slice.copyStore.pending)
        assertEquals(before, slice.stateVersion.value)
    }
}

/** ADR-007 §8 with a Budget App that does not refuse a reused Import Identifier: an unknown send is never resent on its own. */
class UC006UploadRestartWithoutRefusalTest : UploadWritingFixture(FakeBudgetApp.PROFILE.copy(refusesReusedImportIdentifier = false)) {

    @ParameterizedTest(name = "ended at {0}")
    @ValueSource(strings = ["confirmPlan:after", "afterWrite"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("BR-007: after the process ended, a send whose outcome is not known is not planned again without the Operator's Import Anyway")
    fun unknownNotResentWithoutImportAnyway(point: String) = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        if (point == "afterWrite") writer.afterWrite = { throw ProcessEnded(point) } else slice.uploadStore.interrupt = { if (it == point) throw ProcessEnded(point) }
        assertThrows(ProcessEnded::class.java) { kotlinx.coroutines.runBlocking { confirm(plan.id) } }

        requireNotNull(restarted())
        val again = uploads.prepare(UploadScope.WholeBudget(household()))

        assertTrue(again !is Preparation.Prepared || again.items.none { it.storedBankTransaction == grocer.id })
        assertTrue(copiesHeld("ba-checking", grocer.importIdentifier) <= 1)
        assertTrue(noneWrittenTwice())
    }
}
