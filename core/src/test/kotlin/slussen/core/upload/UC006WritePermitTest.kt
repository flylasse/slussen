package slussen.core.upload

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.operation.OperationKind
import slussen.core.operation.OperationPermit
import slussen.core.operation.PlanAdmission
import slussen.core.operation.ScheduledAdmission
import slussen.core.operation.WritePermit
import slussen.core.port.BankAccountType
import slussen.core.port.CoordinatorMode
import slussen.core.port.ServiceKey
import slussen.core.port.StartedBy
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.request.RequestContext
import slussen.pluginapi.testfixtures.UseCase

/**
 * ADR-007 §7 (UC-006 BR-001): the write permit is issued only to the plan command the Operator started, in mode
 * Uploading for that plan, and the admitted writer sends nothing without it or for a call that is not the plan's. No
 * code path reaches the Budget App part's writer except through a confirmed plan; K-05 and B-04 keep the raw writer out
 * of other code.
 */
class UC006WritePermitTest : UploadWritingFixture() {

    private fun admitted() = AdmittedBudgetAppWriter(writer, slice.uploadStore, slice.connectionStore)

    private suspend fun context(permit: OperationPermit): RequestContext =
        slice.credentials.context(ServiceKey.budgetApp, permit, slice.credentials.stored(ServiceKey.budgetApp))

    /** A plan of two sends in two Budget Accounts and one clearing, planted awaiting confirmation. */
    private suspend fun plan(): Pair<Long, List<UploadPlanItem>> {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val card = bankAccount("Kestrel Card", "Rewards Card", BankAccountType.CreditCard)
        val items = listOf(
            sendItem(1, stored(checking, "a-1", -1_000), budgetAccountId("Checking")),
            sendItem(2, stored(card, "b-1", -2_000), budgetAccountId("Rewards Card")),
            UploadPlanItem(3, UploadWriteKind.ClearCounterpart, budgetAccountId = budgetAccountId("Reserve Savings"), transferCounterpartId = 77, counterpartReference = "cp-77"),
        )
        return planted(household(), items).id to items
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("C5a review: the write permit is refused to a Scheduled origin, even in mode Uploading for the plan")
    fun scheduledFetchGetsNoPermit() = runTest {
        val (planId, _) = plan()
        slice.coordinatorStore.mode = CoordinatorMode.Normal
        val ran = slice.coordinator.runScheduledFetch { permit ->
            assertEquals(StartedBy.Schedule, permit.startedBy)
            slice.coordinatorStore.mode = CoordinatorMode.Uploading
            slice.coordinatorStore.uploadPlanId = planId
            slice.coordinator.writePermit(planId, permit)
        }

        assertNull(assertInstanceOf(ScheduledAdmission.Ran::class.java, ran).value)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("ADR-007 §7: the permit exists only in mode Uploading for the plan, and ends when revoked or when its operation ends")
    fun permitOnlyWhileUploading() = runTest {
        val (planId, _) = plan()
        var kept: WritePermit? = null
        val ran = slice.coordinator.runOnPlan(planId) { permit ->
            assertNull(slice.coordinator.writePermit(planId, permit), "no permit in Plan Open, before O-7")
            slice.coordinatorStore.mode = CoordinatorMode.Uploading
            assertNull(slice.coordinator.writePermit(planId + 1, permit), "no permit for another plan")
            val issued = requireNotNull(slice.coordinator.writePermit(planId, permit))
            assertTrue(issued.holds())
            kept = issued
            val revoked = slice.coordinator.writePermit(planId, permit)!!
            revoked.revoke()
            assertFalse(revoked.holds())
        }

        assertInstanceOf(PlanAdmission.Ran::class.java, ran)
        assertFalse(requireNotNull(kept).holds(), "the permit ends with its operation")
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("ADR-007 §7: a Scheduled Fetch or any other path that reaches upload code without a holding permit sends nothing")
    fun wrapperRefusesWithoutAPermit() = runTest {
        val (planId, items) = plan()
        slice.coordinatorStore.mode = CoordinatorMode.Uploading
        val scheduled = OperationPermit(OperationKind.Fetch, {}, StartedBy.Schedule)
        val forged = WritePermit(planId, scheduled, slice.coordinatorStore)

        assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { admitted().create(forged, items.take(1), context(scheduled)) } }
        assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { admitted().clear(forged, items[2], "cp-77", context(scheduled)) } }
        assertEquals(0, writer.calls)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-004", "BR-011", "BR-012"])
    @DisplayName("ADR-007 §7: with a holding permit, only the plan's own items are sent, one Budget Account per call, each once, and only the stated counterpart cleared")
    fun wrapperSendsOnlyThePlan() = runTest {
        val (planId, items) = plan()
        slice.coordinator.runOnPlan(planId) { permit ->
            slice.coordinatorStore.mode = CoordinatorMode.Uploading
            val writePermit = slice.coordinator.writePermit(planId, permit)!!
            val context = context(permit)
            val wrapper = admitted()
            val stranger = items[0].copy(position = 9, importIdentifier = "SLS2-planted-stranger")
            val refused = listOf(
                listOf(stranger),
                items.take(2),
                listOf(items[2]),
                listOf(items[0].copy(budgetAccountId = budgetAccountId("Health Savings"))),
                emptyList(),
            )
            refused.forEach { call ->
                assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.create(writePermit, call, context) } }
            }
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.clear(writePermit, items[2], "cp-other", context) } }
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.clear(writePermit, items[0], "cp-77", context) } }
            assertEquals(0, writer.calls)

            wrapper.create(writePermit, items.take(1), context)
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.create(writePermit, items.take(1), context) } }
            wrapper.clear(writePermit, items[2], "cp-77", context)
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.clear(writePermit, items[2], "cp-77", context) } }
            assertEquals(1, writer.createCalls.size)
            assertEquals(1, writer.clearCalls.size)
        }
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-006 BR-001: a Scheduled origin never prepares a plan, so nothing is written on a schedule")
    fun scheduleNeverPrepares() = runTest {
        serve()
        grocer()

        assertInstanceOf(Preparation.Refused::class.java, uploads.prepare(UploadScope.WholeBudget(household()), StartedBy.Schedule))
        assertEquals(0, writer.calls)
    }
}
