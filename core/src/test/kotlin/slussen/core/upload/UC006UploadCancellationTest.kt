package slussen.core.upload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import slussen.core.port.BankAccountType
import slussen.core.port.CoordinatorMode
import slussen.core.port.SentRecordOutcome
import slussen.core.port.TransferCounterpartState
import slussen.core.port.UploadPlanState
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.budgetapp.BudgetAppWriter
import slussen.pluginapi.budgetapp.CreateItem
import slussen.pluginapi.budgetapp.CreateResult
import slussen.pluginapi.request.RequestContext
import slussen.pluginapi.testfixtures.UseCase

/**
 * W4-13 (ADR-007 §6 steps 7 and 8): the process's work cancelled at each point of a confirmation, as when the process
 * goes away. No cancellation loses an outcome already answered, a request cut short is Unknown, nothing is sent after
 * the cancellation, and the Upload is ended uncancellably (O-9), so that the mode is Normal and nothing stays Not Yet Known.
 */
class UC006UploadCancellationTest : UploadWritingFixture() {

    /** Cancels the confirmation running in the process's scope, as the end of the process would. */
    private fun cancelTheProcessWork() {
        slice.processScope.coroutineContext.job.children.forEach(Job::cancel)
    }

    private suspend fun confirmCancelled(planId: Long): Confirmation? = try {
        confirm(planId)
    } catch (cancelled: CancellationException) {
        null
    }

    @ParameterizedTest(name = "cancelled at {0}")
    @ValueSource(strings = ["checkRead", "confirmPlan:after", "beforeWrite", "afterWrite", "answeredBeforeO8", "betweenBudgetAccounts", "compareAfter"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006", "BR-012", "BR-019"])
    @DisplayName("W4-13: a cancellation at each point keeps every answer received, sends nothing after it, and ends the Upload")
    fun cancelledAtEachPoint(point: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val card = bankAccount("Kestrel Card", "Rewards Card", BankAccountType.CreditCard)
        val first = stored(checking, "first-1", -1_000)
        val second = stored(card, "second-1", -2_000)
        val plan = preparedNow().plan
        var reads = 0
        val answer = slice.budgetApp.reader.changesAnswer
        slice.budgetApp.reader.changesAnswer = { asked ->
            reads++
            if ((point == "checkRead" && reads == 1) || (point == "compareAfter" && reads == 2)) cancelTheProcessWork()
            answer(asked)
        }
        when (point) {
            "confirmPlan:after" -> slice.uploadStore.interrupt = { if (it == point) cancelTheProcessWork() }
            "beforeWrite" -> writer.beforeWrite = { cancelTheProcessWork() }
            "afterWrite" -> writer.afterWrite = { cancelTheProcessWork() }
            "betweenBudgetAccounts" -> slice.uploadStore.interrupt = { if (it == "recordOutcomes:after") cancelTheProcessWork() }
            // The first call answered Created, and the process work is cancelled before its answer is stored (O-8).
            "answeredBeforeO8" -> writingThrough(
                object : BudgetAppWriter by writer {
                    override suspend fun create(budgetReference: String, items: List<CreateItem>, context: RequestContext): CreateResult =
                        writer.create(budgetReference, items, context).also { cancelTheProcessWork() }
                },
            )
        }

        val confirmation = confirmCancelled(plan.id)

        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertTrue(slice.copyStore.sentRecords.none { it.outcome == SentRecordOutcome.NotYetKnown })
        assertTrue(noneWrittenTwice())
        when (point) {
            "checkRead" -> {
                assertTrue(confirmation == null || confirmation == Confirmation.NotWritten(NotWrittenReason.Cancelled))
                assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(plan.id)?.state)
                assertNull(record(first.id))
                assertEquals(0, writer.calls)
            }
            // S-B-125: what was certainly in no request keeps no Sent Record: both, or the Budget Account not reached.
            "confirmPlan:after" -> {
                assertEquals(0, writer.calls)
                assertNull(record(first.id))
                assertNull(record(second.id))
            }
            // The request may have left when the cancellation came: Unknown.
            "beforeWrite" -> {
                assertTrue(writer.written.isEmpty())
                assertEquals(SentRecordOutcome.Unknown, outcomeOf(first.id))
                assertNull(record(second.id))
            }
            "afterWrite" -> {
                // The first call was written and its answer lost; nothing of the second Budget Account was sent.
                assertEquals(1, writer.written.size)
                assertEquals(1, writer.createCalls.size)
                assertEquals(SentRecordOutcome.Unknown, outcomeOf(first.id))
                assertNull(record(second.id))
            }
            "betweenBudgetAccounts", "answeredBeforeO8" -> {
                assertEquals(1, writer.createCalls.size)
                assertEquals(SentRecordOutcome.Written, outcomeOf(first.id))
                assertNull(record(second.id))
            }
            else -> {
                assertEquals(SentRecordOutcome.Written, outcomeOf(first.id))
                assertEquals(SentRecordOutcome.Written, outcomeOf(second.id))
            }
        }
    }

    @ParameterizedTest(name = "cancelled at {0}")
    @ValueSource(strings = ["confirmPlan:before", "confirmPlan:after"])
    @UseCase(id = "UC-006", scenario = "A7: Sent Record Cannot Be Stored", businessRules = ["BR-006"])
    @DisplayName("W4-13: a storage that throws on a cancellation around O-7's commit leaves nothing open: before it the plan is Cancelled, after it the Upload is ended and the send, in no request, is not sent (S-B-125)")
    fun cancelledAroundTheCommitOfO7(point: String) = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        slice.uploadStore.interrupt = { reached ->
            if (reached == point) {
                cancelTheProcessWork()
                throw CancellationException("The invented storage of this test was cancelled.")
            }
        }

        confirmCancelled(plan.id)

        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertEquals(0, writer.calls)
        if (point == "confirmPlan:before") {
            assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(plan.id)?.state)
            assertNull(record(grocer.id))
        } else {
            assertEquals(UploadPlanState.Confirmed, slice.uploadStore.plan(plan.id)?.state)
            assertNull(record(grocer.id))
        }
    }

    @ParameterizedTest(name = "cancelled at {0}")
    @ValueSource(strings = ["readLeg", "beforeClear", "afterClear"])
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-010"])
    @DisplayName("W4-13, A11: a cancellation during the clearing keeps the leg Written and records no counterpart as Cleared it did not see cleared")
    fun cancelledDuringTheClearing(point: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val leg = stored(checking, "move-1", -100_000)
        val plan = planted(
            household(),
            listOf(sendItem(1, leg, budgetAccountId("Checking"), UploadWriteKind.LinkedTransfer, budgetAccountId("Reserve Savings"), true)),
        )
        when (point) {
            "readLeg" -> {
                val answer = slice.budgetApp.reader.transactionAnswer
                slice.budgetApp.reader.transactionAnswer = { budget, reference -> cancelTheProcessWork().let { answer(budget, reference) } }
            }
            "beforeClear" -> writer.beforeClear = { cancelTheProcessWork() }
            else -> writer.afterClear = { cancelTheProcessWork() }
        }

        confirmCancelled(plan.id)

        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        val record = requireNotNull(record(leg.id))
        assertEquals(SentRecordOutcome.Written, record.outcome)
        assertEquals(1, writer.written.size)
        assertTrue(writer.clearCalls.size <= 1)
        val counterpart = slice.copyStore.transferCounterparts.singleOrNull { it.sentRecordId == record.id }
        if (point == "beforeClear") assertTrue(counterpart == null || counterpart.state == TransferCounterpartState.Uncleared)
    }
}
