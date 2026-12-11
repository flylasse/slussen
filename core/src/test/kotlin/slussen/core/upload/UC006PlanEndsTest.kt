package slussen.core.upload

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.CoordinatorMode
import slussen.core.port.JournalEventKind
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.TransactionStatus
import slussen.core.port.UploadPlanState
import slussen.core.review.ReviewOutcome
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.FakeBudgetApp
import java.time.Duration

/**
 * Each way an Upload Plan ends before its confirmation (UC-006 A2, A3, A4, BR-019; ADR-007 §5, §8): cancelled, left,
 * expired, replaced on a decision, and expired by a restart, each ending the pause, and the deferred Scheduled Fetch
 * started once the operation that ended the pause has left the lane (W4-11, UC-001 BR-013).
 */
class UC006PlanEndsTest : UploadsFixture() {

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-005", "BR-019"])
    @DisplayName("A2: cancelling sets the plan Cancelled and the mode Normal; a Cancelled plan is never shown or ended again")
    fun cancel() = runTest {
        oneNew()
        val plan = prepared().plan

        assertEquals(PlanEnd.Ended(UploadPlanState.Cancelled), slice.uploads.cancel(plan.id))

        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(plan.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertNull(slice.uploads.openPlan())
        assertEquals(PlanEnd.NotOpen, slice.uploads.cancel(plan.id))
        assertTrue(slice.journalRecorder.entries.any { it.eventKind == JournalEventKind.UploadPlan && it.details == "Upload Plan cancelled by the Operator; nothing was written" })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-019"])
    @DisplayName("BR-019: leaving the plan's screen cancels the plan as the cancel command does, and a new request prepares a new plan")
    fun leave() = runTest {
        oneNew()
        val plan = prepared().plan

        assertEquals(PlanEnd.Ended(UploadPlanState.Cancelled), slice.uploads.leave(plan.id))
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)

        val again = prepared().plan
        assertNotEquals(plan.id, again.id)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A4: Plan Expires Before Confirmation", businessRules = ["BR-003"])
    @DisplayName("A4: before its expiry the plan stays; once expires_at has passed it becomes Expired and the mode Normal")
    fun expiry() = runTest {
        oneNew()
        val plan = prepared().plan

        slice.clock.advance(Duration.ofMinutes(9))
        assertEquals(PlanEnd.NotDue, slice.uploads.expireIfDue(plan.id))
        assertEquals(CoordinatorMode.PlanOpen, slice.coordinatorStore.mode)

        slice.clock.advance(Duration.ofMinutes(1))
        assertEquals(PlanEnd.Ended(UploadPlanState.Expired), slice.uploads.expireIfDue(plan.id))
        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(plan.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-005"])
    @DisplayName("An end that cannot be stored leaves the plan awaiting confirmation and says so")
    fun endNotStored() = runTest {
        oneNew()
        val plan = prepared().plan
        slice.uploadStore.failsToEnd = true

        assertEquals(PlanEnd.NotStored, slice.uploads.cancel(plan.id))
        assertEquals(CoordinatorMode.PlanOpen, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-003"])
    @DisplayName("A3: a Review Decision while the plan is open replaces it in one step: the old one Cancelled, the new one with the decision, a new expiry and the old cursor")
    fun decisionReplacesThePlan() = runTest {
        val grocer = oneNew()
        val noReference = stored(grocer.bankAccountId, null, -2_500)
        val old = prepared()
        val oldHeader = slice.uploadStore.headerOf(old.plan.id)!!
        assertEquals(listOf(grocer.id), old.items.map { it.storedBankTransaction })
        assertEquals(TransactionStatus.NeedsReview, status(noReference))
        slice.clock.advance(Duration.ofMinutes(3))
        slice.copyStore.cursors[household()] = slussen.pluginapi.budgetapp.ChangeCursor("c-moved")

        val decided = slice.review.decide(noReference.id, ReviewChoice.ImportAnyway)

        assertTrue(decided is ReviewOutcome.Stored, decided.toString())
        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(old.plan.id)?.state)
        val replacing = slice.uploads.openPlan()!!
        assertNotEquals(old.plan.id, replacing.plan.id)
        assertEquals(setOf(grocer.id, noReference.id), replacing.items.map { it.storedBankTransaction }.toSet())
        assertEquals(replacing.items.size, replacing.items.map { it.storedBankTransaction }.toSet().size)
        assertEquals(old.plan.expiresAt.plus(Duration.ofMinutes(3)), replacing.plan.expiresAt)
        assertEquals(oldHeader.changeCursor, slice.uploadStore.headerOf(replacing.plan.id)?.changeCursor)
        assertEquals(slice.stateVersion.value, slice.uploadStore.headerOf(replacing.plan.id)?.stateVersion)
        assertEquals(replacing.plan.id, slice.coordinatorStore.uploadPlanId)
        assertEquals(1, slice.budgetApp.reader.changeReads.size, "the new plan is prepared without a read")
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-005"])
    @DisplayName("A3: a Transfer Decision is admitted while the plan is open and replaces it too")
    fun transferDecisionReplacesThePlan() = runTest {
        oneNew()
        val old = prepared()

        slice.comparison.statusesAgainAfter(slussen.core.operation.OperationKind.TransferDecision) { }

        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(old.plan.id)?.state)
        assertEquals(CoordinatorMode.PlanOpen, slice.coordinatorStore.mode)
        assertNotEquals(old.plan.id, slice.coordinatorStore.uploadPlanId)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-005"])
    @DisplayName("A3: a replacement that cannot be prepared (the stored data cannot be written) cancels the open plan and ends the pause")
    fun replacementThatFailsCancels() = runTest {
        val grocer = oneNew()
        val noReference = stored(grocer.bankAccountId, null, -2_500)
        val old = prepared()
        slice.uploadStore.failsToPrepare = true

        slice.review.decide(noReference.id, ReviewChoice.ImportAnyway)

        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(old.plan.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-005"])
    @DisplayName("ADR-007 §8: a restart in Plan Open sets the plan Expired and the mode Normal before the pending Comparison is concluded")
    fun restartInPlanOpen() = runTest {
        oneNew()
        val plan = prepared().plan
        slice.copyStore.pending = true

        val restart = slice.uploads.atStart()!!
        assertTrue(slice.comparison.recomputePending())

        assertEquals(1, restart.expiredPlans)
        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(plan.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertNull(slice.coordinatorStore.uploadPlanId)
        assertEquals(0, slice.coordinatorStore.scheduledFetchStarts, "a start never starts a deferred Scheduled Fetch")
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("ADR-007 §8: a restart in Uploading makes the plan's sends not yet known Unknown and the mode Normal; a plan in restored data with no plan named expires too")
    fun restartInUploadingAndRestoredData() = runTest {
        val grocer = oneNew()
        val record = sent(grocer, budgetAccountId("Checking"), SentRecordOutcome.NotYetKnown)
        val restored = prepared().plan
        slice.coordinatorStore.mode = CoordinatorMode.Uploading

        val restart = slice.uploads.atStart()!!

        assertEquals(1, restart.unknownSends)
        assertEquals(SentRecordOutcome.Unknown, slice.copyStore.sentRecords.single { it.id == record.id }.outcome)
        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(restored.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertEquals(1, restart.expiredPlans)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("ADR-007 §8: a restart in Normal changes nothing")
    fun restartInNormal() = runTest {
        oneNew()
        val version = slice.stateVersion.value

        val restart = slice.uploads.atStart()!!

        assertEquals(0, restart.expiredPlans)
        assertEquals(0, restart.unknownSends)
        assertEquals(version, slice.stateVersion.value)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }
}

/**
 * UC-004 A10 and A13 while a plan is open (the audit's owed rule): with a Budget App that does not refuse a reused Import
 * Identifier, an unsettled send is planned only on Import Anyway; the Operator's change of that decision replaces the
 * plan, and when nothing is left the plan is Cancelled and the pause ends.
 */
class UC006DecisionEmptiesThePlanTest : UploadsFixture(FakeBudgetApp.PROFILE.copy(refusesReusedImportIdentifier = false)) {
    @Test
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-007"])
    @DisplayName("A3 with UC-004 A10: an Import Anyway retry is planned; changed to Defer, the replacing plan holds nothing: Cancelled, mode Normal, the deferred Scheduled Fetch starts")
    fun deferringTheOnlyRetryCancelsThePlan() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val unsettled = stored(checking, "old-1", -12_000)
        val record = sent(unsettled, budgetAccountId("Checking"), SentRecordOutcome.Unknown)
        assertEquals(Preparation.NothingToUpload, slice.uploads.prepare(UploadScope.WholeBudget(household())))
        assertTrue(slice.review.decide(unsettled.id, ReviewChoice.ImportAnyway) is ReviewOutcome.Stored)
        val plan = prepared()
        assertEquals(record.id, plan.items.single().reusedSentRecordId)
        slice.fetch.scheduledFetch()

        assertTrue(slice.review.decide(unsettled.id, ReviewChoice.Defer) is ReviewOutcome.Stored)

        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(plan.plan.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertNull(slice.uploads.openPlan())
        assertEquals(1, slice.coordinatorStore.scheduledFetchStarts)
    }
}

/** UC-001 BR-013 (W4-11): a Scheduled Fetch deferred while an Upload Plan was open starts when its pause ends. */
class UC001ScheduledFetchAfterAnUploadPlanTest : UploadsFixture() {

    @Test
    @UseCase(id = "UC-001", scenario = "A12: Scheduled Fetch", businessRules = ["BR-013"])
    @DisplayName("BR-013 (W4-11): a Scheduled Fetch deferred while the plan was open starts once when the cancel has left the lane, and not again")
    fun deferredScheduledFetchStartsWhenThePauseEnds() = runTest {
        oneNew()
        val plan = prepared().plan
        slice.fetch.scheduledFetch()
        assertTrue(slice.coordinatorStore.scheduledFetchDeferred)
        assertEquals(0, slice.coordinatorStore.scheduledFetchStarts)

        slice.uploads.cancel(plan.id)

        assertFalse(slice.coordinatorStore.scheduledFetchDeferred)
        assertEquals(1, slice.coordinatorStore.scheduledFetchStarts)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A12: Scheduled Fetch", businessRules = ["BR-013"])
    @DisplayName("BR-013: the expiry ends the pause the same way: the deferred Scheduled Fetch starts")
    fun deferredScheduledFetchStartsAfterExpiry() = runTest {
        oneNew()
        val plan = prepared().plan
        slice.fetch.scheduledFetch()
        slice.clock.advance(Duration.ofMinutes(10))

        slice.uploads.expireIfDue(plan.id)

        assertEquals(1, slice.coordinatorStore.scheduledFetchStarts)
    }
}
