package slussen.core.upload

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import org.junit.jupiter.api.Assertions.assertInstanceOf
import slussen.core.operation.AloneAdmission
import slussen.core.operation.OperationKind
import slussen.core.operation.OperationRefusal
import slussen.core.operation.OperationResult
import slussen.core.operation.PlanAdmission
import slussen.core.operation.ScheduledAdmission
import slussen.core.port.BankAccountType
import slussen.core.port.StartedBy
import slussen.core.port.StoredUploadPlan
import slussen.core.port.UploadWriteKind
import slussen.core.transfer.TransferChoice
import slussen.core.transfer.TransferOutcome
import slussen.pluginapi.value.Amount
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
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val card = bankAccount("Kestrel Rewards", "Rewards Card", BankAccountType.CreditCard)
        val paid = stored(checking, "pay-1", -25_000)
        stored(card, "pay-2", 25_000)
        stored(checking, "grocer-1", -42_500)
        val old = prepared()
        assertEquals(TransactionStatus.GuessedTransfer, status(paid))
        assertTrue(old.items.none { it.storedBankTransaction == paid.id })

        val outcome = slice.transferDecisions.decide(paid.id, TransferChoice.Confirm)

        assertInstanceOf(TransferOutcome.Stored::class.java, outcome)
        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(old.plan.id)?.state)
        assertEquals(CoordinatorMode.PlanOpen, slice.coordinatorStore.mode)
        val replacing = requireNotNull(slice.uploads.openPlan())
        assertNotEquals(old.plan.id, replacing.plan.id)
        assertEquals(UploadWriteKind.LinkedTransfer, replacing.items.single { it.storedBankTransaction == paid.id }.kind)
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
    @UseCase(id = "UC-006", scenario = "A4: Plan Expires Before Confirmation", businessRules = ["BR-003", "BR-005"])
    @DisplayName("C5a review: a plan past its expiry whose timer did not fire is Expired by the coordinator before it would refuse an operation; a Scheduled Fetch then runs")
    fun aDuePlanIsExpiredBeforeAnOperationIsRefused() = runTest {
        oneNew()
        val first = prepared().plan
        slice.clock.advance(Duration.ofMinutes(11))

        assertEquals(OperationResult.Ran(1), slice.coordinator.run(OperationKind.Fetch, StartedBy.Operator) { 1 })
        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(first.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)

        val second = prepared().plan
        slice.clock.advance(Duration.ofMinutes(11))
        assertEquals(ScheduledAdmission.Ran(2), slice.coordinator.runScheduledFetch { 2 })
        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(second.id)?.state)
        assertFalse(slice.coordinatorStore.scheduledFetchDeferred)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A4: Plan Expires Before Confirmation", businessRules = ["BR-003"])
    @DisplayName("C5a review: a plan not yet due stays open, and the operation is refused")
    fun aPlanNotDueStaysOpen() = runTest {
        oneNew()
        val plan = prepared().plan
        slice.clock.advance(Duration.ofMinutes(9))

        assertEquals(OperationResult.Refused(OperationRefusal.UploadPlanAwaitingConfirmation), slice.coordinator.run(OperationKind.Fetch, StartedBy.Operator) { 1 })
        assertEquals(UploadPlanState.AwaitingConfirmation, slice.uploadStore.plan(plan.id)?.state)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-005"])
    @DisplayName("C5a review: when the plan's items cannot be read after O-6 stored it, nothing is shown, the plan is Cancelled and the pause ends")
    fun itemsThatCannotBeReadCancelThePlan() = runTest {
        oneNew()
        slice.uploadStore.failsToReadItems = true

        val result = slice.uploads.prepare(UploadScope.WholeBudget(household()))

        assertEquals(Preparation.Refused(PreparationRefusal.StoredDataUnreadable), result)
        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plans.single().state)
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

/**
 * ADR-007 §8 through the start the composition root runs (C5a review): nothing is admitted before it; it handles the
 * mode first, then a Comparison left pending; a start that fails leaves every operation refused.
 */
class UC006StartTest : UploadsFixture(started = false) {
    private var nextPlan = 900L

    /** A plan a stopped process left in [state], as `upload_plan` holds it. */
    private fun planted(state: UploadPlanState = UploadPlanState.AwaitingConfirmation): StoredUploadPlan = StoredUploadPlan(
        nextPlan++, budgetId = 1, bankAccountId = null, preparedAt = now.minus(Duration.ofMinutes(3)), expiresAt = now.plus(Duration.ofMinutes(7)),
        newCount = 1, matchCount = 0, counterpartCount = 0, totalInflow = Amount(0), totalOutflow = Amount(42_500), state = state,
    ).also { slice.uploadStore.plans += it }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("ADR-007 §8: before the start has handled the stored mode, every operation is refused and a Scheduled Fetch deferred; after it they run")
    fun nothingIsAdmittedBeforeTheStart() = runTest {
        assertEquals(OperationResult.Refused(OperationRefusal.StartNotFinished), slice.coordinator.run(OperationKind.ReviewDecision, StartedBy.Operator) { 1 })
        assertEquals(AloneAdmission.Refused(OperationRefusal.StartNotFinished), slice.coordinator.runAlone(OperationKind.StartOver) { 1 })
        assertEquals(PlanAdmission.Refused(OperationRefusal.StartNotFinished), slice.coordinator.runOnPlan(7) { 1 })
        assertEquals(ScheduledAdmission.Deferred(OperationRefusal.StartNotFinished), slice.coordinator.runScheduledFetch { 1 })

        assertTrue(slice.start())

        assertEquals(OperationResult.Ran(1), slice.coordinator.run(OperationKind.ReviewDecision, StartedBy.Operator) { 1 })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A4: Plan Expires Before Confirmation", businessRules = ["BR-019"])
    @DisplayName("C5a review: a start that cannot handle the stored mode leaves every operation refused, so that no decision replaces a plan of the previous process")
    fun aFailedStartRefusesEverything() = runTest {
        val plan = planted()
        slice.coordinatorStore.mode = CoordinatorMode.PlanOpen
        slice.coordinatorStore.uploadPlanId = plan.id
        slice.uploadStore.failsToRestart = true

        assertFalse(slice.start())

        assertEquals(OperationResult.Refused(OperationRefusal.StartNotFinished), slice.coordinator.run(OperationKind.ReviewDecision, StartedBy.Operator) { 1 })
        assertEquals(UploadPlanState.AwaitingConfirmation, slice.uploadStore.plan(plan.id)?.state)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A4: Plan Expires Before Confirmation", businessRules = ["BR-019"])
    @DisplayName("ADR-007 §8: a start in Plan Open sets the plan Expired and the mode Normal, then concludes the pending Comparison; it starts no deferred Scheduled Fetch")
    fun startInPlanOpen() = runTest {
        val plan = planted()
        slice.coordinatorStore.mode = CoordinatorMode.PlanOpen
        slice.coordinatorStore.uploadPlanId = plan.id
        slice.coordinatorStore.scheduledFetchDeferred = true
        slice.copyStore.pending = true

        assertTrue(slice.start())

        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(plan.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertNull(slice.coordinatorStore.uploadPlanId)
        assertFalse(slice.copyStore.pending, "the pending Comparison is concluded after the mode, not refused by it")
        assertEquals(0, slice.coordinatorStore.scheduledFetchStarts, "a start never starts a deferred Scheduled Fetch")
        assertTrue(slice.journalRecorder.entries.any { it.eventKind == JournalEventKind.UploadPlan && it.details.contains("expired") })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("ADR-007 §8: a start in Uploading makes the sends not yet known Unknown and the mode Normal; a plan in restored data with no plan named expires too")
    fun startInUploadingAndRestoredData() = runTest {
        ready(credentials = false)
        val checking = bankAccount("Kestrel Checking", "Checking")
        val grocer = stored(checking, "grocer-1", -42_500)
        val record = sent(grocer, budgetAccountId("Checking"), SentRecordOutcome.NotYetKnown)
        val restored = planted()
        slice.coordinatorStore.mode = CoordinatorMode.Uploading
        val version = slice.stateVersion.value

        assertTrue(slice.start())

        assertEquals(SentRecordOutcome.Unknown, slice.copyStore.sentRecords.single { it.id == record.id }.outcome)
        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(restored.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertTrue(slice.stateVersion.value > version)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("ADR-007 §8: a start in Normal changes nothing and records nothing")
    fun startInNormal() = runTest {
        val confirmed = planted(UploadPlanState.Confirmed)
        val version = slice.stateVersion.value

        assertTrue(slice.start())

        assertEquals(UploadPlanState.Confirmed, slice.uploadStore.plan(confirmed.id)?.state)
        assertEquals(version, slice.stateVersion.value)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertTrue(slice.journalRecorder.entries.none { it.eventKind == JournalEventKind.UploadPlan || it.eventKind == JournalEventKind.Upload })
    }
}

/** UC-006 A4 (ADR-007 §5): the expiry timer runs in the process's scope, whose time these tests advance. */
class UC006ExpiryTimerTest : UploadsFixture(timers = TestScope()) {

    @Test
    @UseCase(id = "UC-006", scenario = "A4: Plan Expires Before Confirmation", businessRules = ["BR-003"])
    @DisplayName("A4: the timer started with the plan expires it once its lifetime has passed")
    fun theTimerExpiresThePlan() = runTest {
        oneNew()
        val plan = prepared().plan

        slice.clock.advance(Duration.ofMinutes(11))
        timers!!.testScheduler.advanceUntilIdle()

        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(plan.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-003", "BR-005"])
    @DisplayName("C5a review: a replacing plan whose Journal reads fail after O-6 keeps its timer, and the decision is stored without a failure")
    fun aReplacingPlanWhoseReadsFailKeepsItsTimer() = runTest {
        val grocer = oneNew()
        val noReference = stored(grocer.bankAccountId, null, -2_500)
        val old = prepared(UploadScope.OneBankAccount(grocer.bankAccountId))
        slice.uploadStore.afterPrepare = { slice.connectionStore.failingBankAccountReads = 1 }

        val outcome = slice.review.decide(noReference.id, ReviewChoice.ImportAnyway)

        assertInstanceOf(ReviewOutcome.Stored::class.java, outcome)
        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(old.plan.id)?.state)
        val replacing = requireNotNull(slice.uploadStore.openPlan())
        slice.clock.advance(Duration.ofMinutes(11))
        timers!!.testScheduler.advanceUntilIdle()
        assertEquals(UploadPlanState.Expired, slice.uploadStore.plan(replacing.id)?.state)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }
}
