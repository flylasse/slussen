package slussen.testing

import slussen.core.port.CoordinatorMode
import slussen.core.port.PlanStored
import slussen.core.port.PlannedEligibleTransaction
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredUploadPlan
import slussen.core.port.UploadPlanGround
import slussen.core.port.UploadPlanHeader
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadPlanState
import slussen.core.port.UploadPlanToStore
import slussen.core.port.UploadRestart
import slussen.core.port.UploadStore
import slussen.core.port.UploadWriteKind

/**
 * In-memory fake of O-6 [UploadStore] (ADR-002 §3, ADR-007 §4, §5, §8), all or nothing like the real one, on the stored
 * copy and Sent Records of [copies], the mode and `upload_plan_id` of [coordinator] and the `state_version` of
 * [stateVersion]. A test makes O-6 fail with [failsToPrepare], the reads of a plan's items with [failsToReadItems], the
 * end of a plan with [failsToEnd] and the restart with [failsToRestart]; [afterPrepare] runs once O-6 has stored a plan.
 */
class InMemoryUploadStore(
    private val copies: InMemoryBudgetAppCopyStore,
    private val coordinator: InMemoryCoordinatorStore,
    private val stateVersion: InMemoryStateVersion,
) : UploadStore {
    val plans = mutableListOf<StoredUploadPlan>()
    val headers = mutableMapOf<Long, UploadPlanHeader>()
    val items = mutableMapOf<Long, List<UploadPlanItem>>()
    val eligible = mutableMapOf<Long, List<PlannedEligibleTransaction>>()

    var failsToPrepare: Boolean = false
    var failsToReadItems: Boolean = false
    var failsToEnd: Boolean = false
    var failsToRestart: Boolean = false
    var afterPrepare: () -> Unit = {}
    private var nextId = 500L

    override suspend fun preparePlan(budgetId: Long, replacing: Long?, build: (UploadPlanGround) -> UploadPlanToStore?): PlanStored {
        if (failsToPrepare) throw IllegalStateException("The invented storage of this test cannot be written.")
        if (replacing == null) {
            if (coordinator.mode != CoordinatorMode.Normal) return PlanStored.NotAdmitted
        } else {
            val replaced = plans.firstOrNull { it.id == replacing }
            if (coordinator.mode != CoordinatorMode.PlanOpen || coordinator.uploadPlanId != replacing || replaced?.state != UploadPlanState.AwaitingConfirmation) {
                return PlanStored.NotAdmitted
            }
        }
        val ground = UploadPlanGround(copies.dataOf(setOf(budgetId)), linkedTo())
        val cursor = if (replacing != null) headers[replacing]?.changeCursor else copies.cursors[budgetId]
        val built = build(ground)
        replacing?.let { cancel(it) }
        if (built == null) {
            if (replacing != null) {
                coordinator.mode = CoordinatorMode.Normal
                coordinator.uploadPlanId = null
            }
            return PlanStored.NothingToPlan
        }
        require(built.items.map { it.position } == (1..built.items.size).toList()) { "The items take the positions from 1 in order." }
        require(built.eligible.map { it.storedBankTransaction }.toSet().size == built.eligible.size) { "A plan states a Bank Transaction at most once." }
        val plan = StoredUploadPlan(
            nextId++, built.budgetId, built.bankAccountId, built.preparedAt, built.expiresAt, built.newCount, built.matchCount,
            built.counterpartCount, built.totalInflow, built.totalOutflow, UploadPlanState.AwaitingConfirmation,
        )
        plans += plan
        headers[plan.id] = UploadPlanHeader(stateVersion.value, cursor)
        items[plan.id] = built.items
        eligible[plan.id] = built.eligible
        coordinator.mode = CoordinatorMode.PlanOpen
        coordinator.uploadPlanId = plan.id
        afterPrepare()
        return PlanStored.Prepared(plan)
    }

    /**
     * As the Room store: the other Budget Account each send made as a linked transfer named, by its `id`: the one the
     * linked-transfer line of the plan that last sent it (`sent_record.upload_plan_id`) names for its Bank Transaction.
     */
    private fun linkedTo(): Map<Long, Long> = copies.sentRecords.filter { it.sentAsTransfer }.mapNotNull { record ->
        val plan = record.uploadPlanId ?: return@mapNotNull null
        items[plan]?.firstOrNull { it.storedBankTransaction == record.storedBankTransaction && it.kind == UploadWriteKind.LinkedTransfer }
            ?.transferBudgetAccountId?.let { record.id to it }
    }.toMap()

    private fun cancel(id: Long) {
        plans.replaceAll { if (it.id == id) it.copy(state = UploadPlanState.Cancelled) else it }
    }

    override suspend fun openPlan(): StoredUploadPlan? {
        if (coordinator.mode != CoordinatorMode.PlanOpen) return null
        return plans.firstOrNull { it.id == coordinator.uploadPlanId }
    }

    override suspend fun plan(id: Long): StoredUploadPlan? = plans.firstOrNull { it.id == id }

    override suspend fun headerOf(id: Long): UploadPlanHeader? = headers[id]

    override suspend fun itemsOf(id: Long): List<UploadPlanItem> {
        if (failsToReadItems) throw IllegalStateException("The invented storage of this test cannot be read.")
        return items[id].orEmpty()
    }

    override suspend fun eligibleOf(id: Long): List<PlannedEligibleTransaction> = eligible[id].orEmpty()

    override suspend fun endPlan(id: Long, to: UploadPlanState): Boolean {
        require(to == UploadPlanState.Cancelled || to == UploadPlanState.Expired) { "A plan ends before its confirmation Cancelled or Expired." }
        if (failsToEnd) throw IllegalStateException("The invented storage of this test cannot be written.")
        val plan = plans.firstOrNull { it.id == id } ?: return false
        if (coordinator.mode != CoordinatorMode.PlanOpen || coordinator.uploadPlanId != id || plan.state != UploadPlanState.AwaitingConfirmation) return false
        plans.replaceAll { if (it.id == id) it.copy(state = to) else it }
        coordinator.mode = CoordinatorMode.Normal
        coordinator.uploadPlanId = null
        return true
    }

    override suspend fun restart(): UploadRestart {
        if (failsToRestart) throw IllegalStateException("The invented storage of this test cannot be written.")
        val awaiting = plans.count { it.state == UploadPlanState.AwaitingConfirmation }
        plans.replaceAll { if (it.state == UploadPlanState.AwaitingConfirmation) it.copy(state = UploadPlanState.Expired) else it }
        val notYetKnown = copies.sentRecords.count { it.outcome == SentRecordOutcome.NotYetKnown }
        copies.sentRecords.replaceAll { if (it.outcome == SentRecordOutcome.NotYetKnown) it.copy(outcome = SentRecordOutcome.Unknown) else it }
        if (notYetKnown > 0) stateVersion.raise()
        coordinator.mode = CoordinatorMode.Normal
        coordinator.uploadPlanId = null
        return UploadRestart(awaiting, notYetKnown)
    }
}
