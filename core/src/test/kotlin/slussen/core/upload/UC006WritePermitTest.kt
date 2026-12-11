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

    /**
     * A plan of two sends in two Budget Accounts, one clearing, and two linked transfers, the first with its clearing
     * intent and the second without, planted awaiting confirmation.
     */
    private suspend fun plan(): Pair<Long, List<UploadPlanItem>> {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val card = bankAccount("Kestrel Card", "Rewards Card", BankAccountType.CreditCard)
        val reserve = budgetAccountId("Reserve Savings")
        val items = listOf(
            sendItem(1, stored(checking, "a-1", -1_000), budgetAccountId("Checking")),
            sendItem(2, stored(card, "b-1", -2_000), budgetAccountId("Rewards Card")),
            UploadPlanItem(3, UploadWriteKind.ClearCounterpart, budgetAccountId = reserve, transferCounterpartId = 77, counterpartReference = "cp-77"),
            sendItem(4, stored(checking, "c-1", -3_000), budgetAccountId("Checking"), UploadWriteKind.LinkedTransfer, reserve, clearCounterpart = true),
            sendItem(5, stored(checking, "d-1", -4_000), budgetAccountId("Checking"), UploadWriteKind.LinkedTransfer, reserve, clearCounterpart = false),
        )
        return planted(household(), items).id to items
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("C5a review: the write permit is refused to a plan command the Fetch Schedule started, even in mode Uploading for the plan")
    fun scheduledFetchGetsNoPermit() = runTest {
        val (planId, _) = plan()
        slice.coordinatorStore.mode = CoordinatorMode.Uploading
        slice.coordinatorStore.uploadPlanId = planId
        val scheduled = OperationPermit(OperationKind.UploadPlanCommand, {}, StartedBy.Schedule)
        val operator = OperationPermit(OperationKind.UploadPlanCommand, {}, StartedBy.Operator)

        assertNull(slice.coordinator.writePermit(planId, scheduled))
        assertFalse(WritePermit(planId, scheduled, slice.coordinatorStore).holds())
        // The same command started by the Operator gets one: only who started it differs.
        assertTrue(requireNotNull(slice.coordinator.writePermit(planId, operator)).holds())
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
            // A linked transfer's counterpart is cleared only once resolved, and only where the plan's clearing intent is true.
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.clear(writePermit, items[3], "cp-c", context) } }
            wrapper.resolvedFor(writePermit, items[4], "cp-d")
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.clear(writePermit, items[4], "cp-d", context) } }
            assertEquals(0, writer.calls)

            wrapper.create(writePermit, items.take(1), context)
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.create(writePermit, items.take(1), context) } }
            wrapper.clear(writePermit, items[2], "cp-77", context)
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.clear(writePermit, items[2], "cp-77", context) } }
            wrapper.resolvedFor(writePermit, items[3], "cp-c")
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.clear(writePermit, items[3], "cp-other", context) } }
            wrapper.clear(writePermit, items[3], "cp-c", context)
            assertEquals(1, writer.createCalls.size)
            assertEquals(listOf("cp-77", "cp-c"), writer.clearCalls.map { it.counterpartReference })
        }
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("C5b review: the admitted writer hands a Bank Transaction to the Budget App once, even where a plan names it in two items")
    fun wrapperSendsEachBankTransactionOnce() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val once = stored(checking, "once-1", -1_000)
        val items = listOf(
            sendItem(1, once, budgetAccountId("Checking")),
            sendItem(2, once, budgetAccountId("Reserve Savings")),
        )
        val planId = planted(household(), items).id
        slice.coordinator.runOnPlan(planId) { permit ->
            slice.coordinatorStore.mode = CoordinatorMode.Uploading
            val writePermit = slice.coordinator.writePermit(planId, permit)!!
            val wrapper = admitted()
            val context = context(permit)

            wrapper.create(writePermit, items.take(1), context)
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { wrapper.create(writePermit, items.drop(1), context) } }
            assertEquals(1, writer.createCalls.size)
        }
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("C5b review: a check that fails before the Budget App part is called is told as not sent, and nothing leaves")
    fun failedCheckIsNotSent() = runTest {
        val (planId, items) = plan()
        slice.coordinator.runOnPlan(planId) { permit ->
            slice.coordinatorStore.mode = CoordinatorMode.Uploading
            val writePermit = slice.coordinator.writePermit(planId, permit)!!
            val context = context(permit)
            slice.uploadStore.itemReadsBeforeFailing = 0
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { admitted().create(writePermit, items.take(1), context) } }
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { admitted().clear(writePermit, items[2], "cp-77", context) } }
            slice.uploadStore.itemReadsBeforeFailing = Int.MAX_VALUE
            slice.uploadStore.failsToReadPlans = true
            assertThrows(WriteNotAdmitted::class.java) { kotlinx.coroutines.runBlocking { admitted().create(writePermit, items.take(1), context) } }
            slice.uploadStore.failsToReadPlans = false
        }
        assertEquals(0, writer.calls)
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
