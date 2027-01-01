package slussen.core.upload

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import slussen.core.operation.AloneAdmission
import slussen.core.operation.OperationKind
import slussen.core.operation.OperationRefusal
import slussen.core.operation.OperationResult
import slussen.core.operation.PlanAdmission
import slussen.core.operation.ScheduledAdmission
import slussen.core.port.CoordinatorMode
import slussen.core.port.StartedBy
import slussen.pluginapi.testfixtures.UseCase

/**
 * ADR-007 §2's admission table, every operation in each of the three modes (UC-006 BR-005): admitted, refused with its typed
 * reason, or deferred; nothing half started. The mode is the stored one (`coordinator_state`), as a plan sets it.
 */
class UC006AdmissionTableTest : UploadsFixture() {

    /** The rows that are refused while a plan is open and while an Upload is written, and admitted in Normal. */
    enum class NormalOnly(val kind: OperationKind) {
        FetchByTheOperator(OperationKind.Fetch),
        FileImport(OperationKind.FileImport),
        ReadAndCompare(OperationKind.Comparison),
        JournalExport(OperationKind.JournalExport),
        ConsentOperations(OperationKind.BankConsent),
        AccountMapping(OperationKind.AccountMappingChange),
        OperatorSettings(OperationKind.OperatorSettingChange),
        BudgetsAndBankAccounts(OperationKind.BudgetAndBankAccountChange),
        ServiceCredentials(OperationKind.ServiceCredentialChange),
        ConfirmFirstUploadMatching(OperationKind.FirstUploadMatchingConfirmation),
    }

    private fun mode(mode: CoordinatorMode, plan: Long? = null) {
        slice.coordinatorStore.mode = mode
        slice.coordinatorStore.uploadPlanId = plan
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(NormalOnly::class)
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("BR-005: admitted in Normal, refused with its reason while a plan is open and while an Upload is written")
    fun normalOnlyOperations(operation: NormalOnly) = runTest {
        var ran = 0
        assertEquals(OperationResult.Ran(Unit), slice.coordinator.run(operation.kind, StartedBy.Operator) { ran += 1 })

        mode(CoordinatorMode.PlanOpen, plan = 7)
        assertEquals(OperationResult.Refused(OperationRefusal.UploadPlanAwaitingConfirmation), slice.coordinator.run(operation.kind, StartedBy.Operator) { ran += 1 })

        mode(CoordinatorMode.Uploading, plan = 7)
        assertEquals(OperationResult.Refused(OperationRefusal.UploadBeingWritten), slice.coordinator.run(operation.kind, StartedBy.Operator) { ran += 1 })
        assertEquals(1, ran)
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = OperationKind::class, names = ["ReviewDecision", "TransferDecision"])
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-005"])
    @DisplayName("Admission table, 'Review Decision, Transfer Decision': admitted in Normal and while a plan is open, refused until the Upload ends")
    fun decisionsWhileAPlanIsOpen(kind: OperationKind) = runTest {
        assertEquals(OperationResult.Ran(1), slice.coordinator.run(kind, StartedBy.Operator) { 1 })

        mode(CoordinatorMode.PlanOpen, plan = 7)
        assertEquals(OperationResult.Ran(2), slice.coordinator.run(kind, StartedBy.Operator) { 2 })

        mode(CoordinatorMode.Uploading, plan = 7)
        assertEquals(OperationResult.Refused(OperationRefusal.UploadBeingWritten), slice.coordinator.run(kind, StartedBy.Operator) { 3 })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005", "BR-001"])
    @DisplayName("Admission table, 'Prepare': admitted in Normal when §3 allows it; refused while a plan is open (one plan at a time) and while an Upload is written")
    fun prepareAdmittedInNormalOnly() = runTest {
        oneNew()
        val first = prepared()
        assertEquals(CoordinatorMode.PlanOpen, slice.coordinatorStore.mode)
        assertEquals(first.plan.id, slice.coordinatorStore.uploadPlanId)

        val again = slice.uploads.prepare(UploadScope.WholeBudget(household()))
        assertEquals(Preparation.Refused(PreparationRefusal.Paused(OperationRefusal.UploadPlanAwaitingConfirmation)), again)

        mode(CoordinatorMode.Uploading, plan = first.plan.id)
        assertEquals(
            Preparation.Refused(PreparationRefusal.Paused(OperationRefusal.UploadBeingWritten)),
            slice.uploads.prepare(UploadScope.WholeBudget(household())),
        )
        assertEquals(1, slice.uploadStore.plans.size)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-005"])
    @DisplayName("Admission table, 'Confirm, cancel or leave': not applicable in Normal, admitted for that plan only while it is open, refused while an Upload is written")
    fun planCommandsForTheOpenPlanOnly() = runTest {
        assertEquals(PlanAdmission.NotOpen, slice.coordinator.runOnPlan(7) { 1 })

        mode(CoordinatorMode.PlanOpen, plan = 7)
        assertEquals(PlanAdmission.Ran(1), slice.coordinator.runOnPlan(7) { 1 })
        assertEquals(PlanAdmission.NotOpen, slice.coordinator.runOnPlan(8) { 1 })

        mode(CoordinatorMode.Uploading, plan = 7)
        assertEquals(PlanAdmission.Refused(OperationRefusal.UploadBeingWritten), slice.coordinator.runOnPlan(7) { 1 })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("The services answer the refusal: reading the Budget App again is unavailable while a plan is open")
    fun servicesAnswerTheRefusal() = runTest {
        oneNew()
        prepared()

        assertEquals(
            slussen.core.comparison.ComparisonStart.Unavailable(OperationRefusal.UploadPlanAwaitingConfirmation),
            slice.comparison.readAgain(),
        )
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("ADR-007 §9: a Fetch running when the preparation is asked: the preparation waits for the lane, then prepares")
    fun fetchRunningWhenPreparationIsAsked() = runTest {
        oneNew()
        val held = CompletableDeferred<Unit>()
        val fetch = launch { slice.coordinator.run(OperationKind.Fetch, StartedBy.Operator) { held.await() } }
        runCurrent()
        val preparation = async { slice.uploads.prepare(UploadScope.WholeBudget(household())) }
        runCurrent()

        assertEquals(OperationKind.Fetch, slice.coordinator.running.value?.kind)
        assertFalse(preparation.isCompleted)
        assertTrue(readsOf("budget-household").isEmpty())

        held.complete(Unit)
        fetch.join()
        assertInstanceOf(Preparation.Prepared::class.java, preparation.await())
    }
}

/** UC-001 BR-013 with ADR-007 §2: a Scheduled Fetch that falls due while a plan is open or an Upload is written is deferred and remembered. */
class UC001ScheduledFetchDuringAnUploadPlanTest : UploadsFixture() {
    private fun mode(mode: CoordinatorMode, plan: Long? = null) {
        slice.coordinatorStore.mode = mode
        slice.coordinatorStore.uploadPlanId = plan
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A12: Scheduled Fetch", businessRules = ["BR-013"])
    @DisplayName("Admission table, 'Scheduled Fetch': admitted in Normal, deferred and remembered while a plan is open or an Upload is written")
    fun scheduledFetchIsDeferred() = runTest {
        assertEquals(ScheduledAdmission.Ran(Unit), slice.coordinator.runScheduledFetch { })

        mode(CoordinatorMode.PlanOpen, plan = 7)
        assertEquals(ScheduledAdmission.Deferred(OperationRefusal.UploadPlanAwaitingConfirmation), slice.coordinator.runScheduledFetch { })
        assertTrue(slice.coordinatorStore.scheduledFetchDeferred)

        slice.coordinatorStore.scheduledFetchDeferred = false
        mode(CoordinatorMode.Uploading, plan = 7)
        assertEquals(ScheduledAdmission.Deferred(OperationRefusal.UploadBeingWritten), slice.coordinator.runScheduledFetch { })
        assertTrue(slice.coordinatorStore.scheduledFetchDeferred)
    }
}

/** UC-010 A12 with ADR-007 §2: Start Over is admitted alone in Normal only. */
class UC010StartOverDuringAnUploadPlanTest : UploadsFixture() {
    private fun mode(mode: CoordinatorMode, plan: Long? = null) {
        slice.coordinatorStore.mode = mode
        slice.coordinatorStore.uploadPlanId = plan
    }

    @Test
    @UseCase(id = "UC-010", scenario = "A12: Start Over")
    @DisplayName("Admission table, 'Start Over': admitted alone in Normal, refused while a plan is open and while an Upload is written")
    fun startOverAdmittedAloneInNormal() = runTest {
        assertEquals(AloneAdmission.Ran(1), slice.coordinator.runAlone(OperationKind.StartOver) { 1 })

        mode(CoordinatorMode.PlanOpen, plan = 7)
        assertEquals(AloneAdmission.Refused(OperationRefusal.UploadPlanAwaitingConfirmation), slice.coordinator.runAlone(OperationKind.StartOver) { 1 })

        mode(CoordinatorMode.Uploading, plan = 7)
        assertEquals(AloneAdmission.Refused(OperationRefusal.UploadBeingWritten), slice.coordinator.runAlone(OperationKind.StartOver) { 1 })
    }
}
