package slussen.core.upload

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.CoordinatorMode
import slussen.core.port.JournalEventKind
import slussen.core.port.SentRecordOutcome
import slussen.core.port.ServiceKey
import slussen.core.port.UploadPlanState
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.testfixtures.UseCase
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * The confirmation of an Upload Plan up to the first send (UC-006 steps 4 to 6, A5 to A7; ADR-007 §6 steps 1 to 6, §9):
 * a plan written as confirmed, and each check before writing failing, with nothing sent to the Budget App.
 */
class UC006ConfirmationTest : UploadWritingFixture() {

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-004", "BR-006", "BR-013"])
    @DisplayName("Steps 4 to 13: a confirmed plan is checked, its Sent Record stored before the send, written, compared and ended")
    fun confirmedPlanIsWritten() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        val readsBefore = readsOf("budget-household").size

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        assertEquals(listOf(ItemResult.Written), written.items.map { it.result })
        assertNull(written.stopped)
        assertTrue(written.compared && written.finished)
        val record = requireNotNull(record(grocer.id))
        assertEquals(SentRecordOutcome.Written, record.outcome)
        assertEquals("ref-${grocer.importIdentifier}", record.budgetAppReference)
        assertEquals(plan.id, record.uploadPlanId)
        assertEquals(1, copiesHeld("ba-checking", grocer.importIdentifier))
        // ADR-007 §6 step 4, then step 9: the check read and the Comparison after.
        assertEquals(readsBefore + 2, readsOf("budget-household").size)
        assertEquals(UploadPlanState.Confirmed, slice.uploadStore.plan(plan.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        // UC-009 BR-003: the first send through the Account Mapping is recorded.
        assertNotNull(slice.connectionStore.bankAccountList.single { it.id == grocer.bankAccountId }.mapping?.firstSentAt)
        val journaled = slice.journalRecorder.entries.map { it.eventKind to it.details }
        assertTrue(journaled.any { it.first == JournalEventKind.BudgetAppOutcome && it.second == "Sent to the Budget App: outcome Written" })
        assertTrue(journaled.any { it.first == JournalEventKind.Upload && it.second.startsWith("Upload written for the Budget Household: 1 transactions sent or stopped, 1 written") })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Step 6: every item is recorded Not Yet Known before any request leaves (O-7)")
    fun notYetKnownBeforeTheSend() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        var seen: SentRecordOutcome? = null
        var modeSeen: CoordinatorMode? = null
        writer.beforeWrite = {
            seen = outcomeOf(grocer.id)
            modeSeen = slice.coordinatorStore.mode
        }

        confirm(plan.id)

        assertEquals(SentRecordOutcome.NotYetKnown, seen)
        assertEquals(CoordinatorMode.Uploading, modeSeen)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A5: Plan Expired or Something Changed", businessRules = ["BR-001", "BR-005"])
    @DisplayName("ADR-007 §6 step 1: a second confirmation, or a confirmation of a plan that is not the open one, is refused and sends nothing")
    fun secondConfirmationRefused() = runTest {
        serve()
        grocer()
        val plan = preparedNow().plan

        assertEquals(Confirmation.NotOpen, confirm(plan.id + 1))
        assertEquals(UploadPlanState.AwaitingConfirmation, slice.uploadStore.plan(plan.id)?.state)
        assertEquals(0, writer.calls)

        assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))
        assertEquals(Confirmation.NotOpen, confirm(plan.id))
        assertEquals(1, writer.createCalls.size)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A5: Plan Expired or Something Changed", businessRules = ["BR-003"])
    @DisplayName("A5: a plan confirmed after its expiry, whether or not its timer fired, is Expired and writes nothing")
    fun expiredAtConfirmation() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        slice.clock.set(plan.expiresAt)

        assertEquals(Confirmation.NotWritten(NotWrittenReason.Expired), confirm(plan.id))

        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(plan.id)?.state)
        assertNull(record(grocer.id))
        assertEquals(0, writer.calls)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A5: Plan Expired or Something Changed", businessRules = ["BR-003"])
    @DisplayName("B-07: a plan whose expiry passes during the read of step 4 is Expired, and no Sent Record is stored")
    fun expiredDuringTheCheckRead() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        val answer = slice.budgetApp.reader.changesAnswer
        slice.budgetApp.reader.changesAnswer = { asked ->
            slice.clock.set(plan.expiresAt.plusSeconds(1))
            answer(asked)
        }

        assertEquals(Confirmation.NotWritten(NotWrittenReason.Expired), confirm(plan.id))

        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(plan.id)?.state)
        assertNull(record(grocer.id))
        assertEquals(0, writer.calls)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A5: Plan Expired or Something Changed", businessRules = ["BR-004"])
    @DisplayName("ADR-007 §6 steps 2, 3: a change of stored data since the preparation makes the plan Changed Before Writing")
    fun storedDataChanged() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        slice.stateVersion.raise()

        assertEquals(Confirmation.NotWritten(NotWrittenReason.ChangedBeforeWriting), confirm(plan.id))

        assertEquals(UploadPlanState.ChangedBeforeWriting, slice.uploadStore.plan(plan.id)?.state)
        assertNull(record(grocer.id))
        assertEquals(0, writer.calls)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A5: Plan Expired or Something Changed", businessRules = ["BR-004"])
    @DisplayName("ADR-007 §6 step 4: a changed transaction in any Budget Account of the Budget makes the plan Changed Before Writing, and the answer is stored and compared")
    fun budgetAppChanged() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        typedInBudgetApp("ba-rewards", -9_000, reference = "typed-rewards")
        assertEquals(Confirmation.NotWritten(NotWrittenReason.ChangedBeforeWriting), confirm(plan.id))

        assertEquals(UploadPlanState.ChangedBeforeWriting, slice.uploadStore.plan(plan.id)?.state)
        assertNull(record(grocer.id))
        assertEquals(0, writer.calls)
        // O-4 stored the answer with its cursor, and O-5 concluded it.
        assertTrue(slice.copyStore.copy.any { it.budgetAppReference == "typed-rewards" })
        assertFalse(slice.copyStore.comparisonPending())
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-004"])
    @DisplayName("ADR-007 §6 step 4: an answer with no changed transaction stores nothing, though its cursor moved, and the plan is written")
    fun unchangedAnswerStoresNothing() = runTest {
        serve()
        grocer()
        val plan = preparedNow().plan
        val cursor = slice.copyStore.cursors[household()]
        var reads = 0
        slice.budgetApp.reader.changesAnswer = { asked ->
            reads++
            if (reads == 1) {
                ReadResult.Answered(ChangeSet(emptyList(), ChangeCursor("moved")))
            } else {
                ReadResult.TransientFailure(FailureKind.ServiceUnavailable)
            }
        }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        assertEquals(listOf(ItemResult.Written), written.items.map { it.result })
        // UC-006 A12: the Comparison after could not read; the cursor stays the one of the preparation.
        assertFalse(written.compared)
        assertEquals(cursor, slice.copyStore.cursors[household()])
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A6: Budget App Cannot Be Read or Refuses Slussen's Credentials", businessRules = ["BR-004"])
    @DisplayName("A6: when the Budget App cannot be read for the check, nothing is written and the pause ends")
    fun budgetAppUnreadable() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        failing += "budget-household"

        assertEquals(Confirmation.NotWritten(NotWrittenReason.BudgetAppNotRead(FailureKind.ServiceUnavailable)), confirm(plan.id))

        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(plan.id)?.state)
        assertNull(record(grocer.id))
        assertEquals(0, writer.calls)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A6: Budget App Cannot Be Read or Refuses Slussen's Credentials", businessRules = ["BR-004"])
    @DisplayName("A6: when the Budget App refuses the credentials at the check, nothing is written and the refusal is recorded")
    fun credentialsRefusedAtTheCheck() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        refusesCredentials = true

        assertEquals(Confirmation.NotWritten(NotWrittenReason.CredentialsRefused), confirm(plan.id))

        assertTrue(slice.refusals.isRefused(ServiceKey.budgetApp))
        assertNull(record(grocer.id))
        assertEquals(0, writer.calls)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A7: Sent Record Cannot Be Stored", businessRules = ["BR-006"])
    @DisplayName("A7: when the Sent Record cannot be stored, nothing is sent, the plan is discarded and the pause ends")
    fun sentRecordNotStored() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        slice.uploadStore.failsToConfirm = true

        assertEquals(Confirmation.NotWritten(NotWrittenReason.SentRecordNotStored), confirm(plan.id))

        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(plan.id)?.state)
        assertNull(record(grocer.id))
        assertEquals(0, writer.calls)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertTrue(slice.journalRecorder.entries.any { it.details == "Upload Plan not written at its confirmation: the Sent Record could not be stored; nothing was written" })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("ADR-007 §6 step 6: an O-7 that committed though its answer was lost is written as confirmed, once")
    fun confirmedThoughItsAnswerWasLost() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        slice.uploadStore.failsAfterConfirming = true

        assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        assertEquals(SentRecordOutcome.Written, outcomeOf(grocer.id))
        assertEquals(1, writer.written.size)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-018", "BR-003"])
    @DisplayName("BR-018: a plan prepared before a change of date and confirmed after it writes exactly its items, while its expiry still applies")
    fun preparedBeforeADateChange() = runTest {
        slice.clock.set(Instant.parse("2026-10-15T23:55:00Z"))
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        // In the Upload Window of October 15 (from October 8), outside the one of October 16.
        val edge = stored(checking, "edge-1", -7_000, date = LocalDate.of(2026, 10, 8))
        val plan = preparedNow()
        assertEquals(listOf(edge.id), plan.items.map { it.storedBankTransaction })
        slice.clock.advance(Duration.ofMinutes(6))

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.plan.id))

        assertEquals(listOf(edge.id), written.items.map { it.item.storedBankTransaction })
        assertEquals(SentRecordOutcome.Written, outcomeOf(edge.id))
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A5: Plan Expired or Something Changed", businessRules = ["BR-019"])
    @DisplayName("BR-019: once confirmed, a caller that goes away cancels nothing: the Upload is finished in the process's scope")
    fun callerGoingAwayCancelsNothing() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        lateinit var caller: Job
        writer.beforeWrite = { caller.cancel() }
        caller = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.LAZY) { confirm(plan.id) }

        caller.start()
        caller.join()

        assertTrue(caller.isCancelled)

        assertEquals(SentRecordOutcome.Written, outcomeOf(grocer.id))
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }
}
