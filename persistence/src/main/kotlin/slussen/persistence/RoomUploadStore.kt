package slussen.persistence

import androidx.room.withTransaction
import slussen.core.port.CoordinatorMode
import slussen.core.port.PlanStored
import slussen.core.port.PlannedEligibleTransaction
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredUploadPlan
import slussen.core.port.UploadKind
import slussen.core.port.UploadPlanGround
import slussen.core.port.UploadPlanHeader
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadPlanState
import slussen.core.port.UploadPlanToStore
import slussen.core.port.UploadRestart
import slussen.core.port.UploadStore
import slussen.core.port.UploadWriteKind
import slussen.persistence.main.EligibleTransactionEntity
import slussen.persistence.main.SlussenDatabase
import slussen.persistence.main.UploadPlanEntity
import slussen.persistence.main.UploadPlanItemEntity
import slussen.persistence.main.UploadPlanItemKind
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.value.Amount

private const val MAIN_PART = "slussen.db"

/** `upload_plan` read back as the core's [StoredUploadPlan]; an unknown `Values:` text is unreadable data. */
internal fun UploadPlanEntity.stored() = StoredUploadPlan(
    id = id,
    budgetId = budgetId,
    bankAccountId = bankAccountId,
    preparedAt = preparedAt,
    expiresAt = expiresAt,
    newCount = newCount,
    matchCount = matchCount,
    counterpartCount = counterpartCount,
    totalInflow = Amount(totalInflow),
    totalOutflow = Amount(totalOutflow),
    state = valueOfText<UploadPlanState>(state, MAIN_PART) { it.text },
)

private fun UploadPlanItemKind.writeKind(): UploadWriteKind = when (this) {
    UploadPlanItemKind.Create -> UploadWriteKind.Create
    UploadPlanItemKind.LinkedTransfer -> UploadWriteKind.LinkedTransfer
    UploadPlanItemKind.ClearCounterpart -> UploadWriteKind.ClearCounterpart
    // A header line holds no write: read where a write is, it is unreadable data.
    UploadPlanItemKind.Header -> throw UnreadableStoredData(MAIN_PART)
}

private fun UploadWriteKind.itemKind(): UploadPlanItemKind = when (this) {
    UploadWriteKind.Create -> UploadPlanItemKind.Create
    UploadWriteKind.LinkedTransfer -> UploadPlanItemKind.LinkedTransfer
    UploadWriteKind.ClearCounterpart -> UploadPlanItemKind.ClearCounterpart
}

/** One write line of `upload_plan_item` read back as the core's [UploadPlanItem]. */
internal fun UploadPlanItemEntity.item() = UploadPlanItem(
    position = position,
    kind = valueOfText<UploadPlanItemKind>(writeKind, MAIN_PART) { it.text }.writeKind(),
    storedBankTransaction = bankTransaction,
    budgetAccountId = budgetAccountId ?: throw UnreadableStoredData(MAIN_PART),
    importIdentifier = importIdentifier,
    occurrence = occurrence,
    bookedDate = bookedDate,
    amount = amount?.let(::Amount),
    payeeSent = payeeSent,
    memoSent = memoSent,
    cleared = cleared,
    transferBudgetAccountId = transferBudgetAccountId,
    clearCounterpart = clearCounterpart,
    transferCounterpartId = transferCounterpartId,
    counterpartReference = counterpartReference,
    reusedSentRecordId = reusedSentRecordId,
    reusedOutcome = reusedOutcome?.let { valueOfText<SentRecordOutcome>(it, MAIN_PART) { outcome -> outcome.text } },
)

private fun UploadPlanItem.entity(planId: Long) = UploadPlanItemEntity(
    uploadPlanId = planId,
    position = position,
    writeKind = kind.itemKind().text,
    bankTransaction = storedBankTransaction,
    budgetAccountId = budgetAccountId,
    importIdentifier = importIdentifier,
    occurrence = occurrence,
    bookedDate = bookedDate,
    amount = amount?.thousandths,
    payeeSent = payeeSent,
    memoSent = memoSent,
    cleared = cleared,
    transferBudgetAccountId = transferBudgetAccountId,
    clearCounterpart = clearCounterpart,
    transferCounterpartId = transferCounterpartId,
    counterpartReference = counterpartReference,
    reusedSentRecordId = reusedSentRecordId,
    reusedOutcome = reusedOutcome?.text,
)

/**
 * O-6 [UploadStore] in `slussen.db` (ADR-002 §3, ADR-007 §4, §5, §8): the plan, its Eligible Transactions, its write set
 * with the header line, and the mode of `coordinator_state`, each change one transaction on the one database. It reads
 * what a plan is worked out from through [comparisons], inside the same transaction.
 */
class RoomUploadStore(
    private val db: SlussenDatabase,
    private val comparisons: RoomComparisonStore,
) : UploadStore {
    private val dao get() = db.uploads()
    private val coordinator get() = db.coordinator()

    override suspend fun preparePlan(budgetId: Long, replacing: Long?, build: (UploadPlanGround) -> UploadPlanToStore?): PlanStored =
        db.withTransaction {
            val state = coordinator.state() ?: return@withTransaction PlanStored.NotAdmitted
            val mode = RoomCoordinatorStore.modeOf(state.mode)
            // ADR-007 §2: a plan is prepared from Normal, or replaces the one plan Plan Open is for, while it still awaits confirmation.
            val replaced = replacing?.let { dao.plan(it) }
            val admitted = if (replacing == null) {
                mode == CoordinatorMode.Normal
            } else {
                mode == CoordinatorMode.PlanOpen && state.uploadPlanId == replacing &&
                    replaced?.state == UploadPlanState.AwaitingConfirmation.text
            }
            if (!admitted) return@withTransaction PlanStored.NotAdmitted
            val ground = UploadPlanGround(comparisons.dataOf(setOf(budgetId)), linkedTo())
            // ADR-007 §5: a replacing plan keeps the cursor of the plan it replaces.
            val cursor = if (replacing != null) dao.itemsOf(replacing).firstOrNull { it.position == UploadPlanItemEntity.HEADER_POSITION }?.changeCursor
            else db.budgetAppCopy().cursorOf(budgetId)
            val built = build(ground)
            if (replacing != null) {
                dao.moveState(replacing, UploadPlanState.AwaitingConfirmation.text, UploadPlanState.Cancelled.text)
            }
            if (built == null) {
                if (replacing != null) coordinator.setMode(RoomCoordinatorStore.textOf(CoordinatorMode.Normal), null)
                return@withTransaction PlanStored.NothingToPlan
            }
            require(built.items.map { it.position } == (1..built.items.size).toList()) { "The items take the positions from 1 in order." }
            val id = dao.insertPlan(built.entity())
            dao.insertItems(
                listOf(
                    UploadPlanItemEntity(
                        uploadPlanId = id,
                        position = UploadPlanItemEntity.HEADER_POSITION,
                        writeKind = UploadPlanItemKind.Header.text,
                        stateVersion = state.stateVersion,
                        changeCursor = cursor,
                    ),
                ) + built.items.map { it.entity(id) },
            )
            dao.insertEligible(built.eligible.map { EligibleTransactionEntity(id, it.storedBankTransaction, it.uploadKind.text, it.clearCounterpart) })
            coordinator.setMode(RoomCoordinatorStore.textOf(CoordinatorMode.PlanOpen), id)
            PlanStored.Prepared(requireNotNull(dao.plan(id)).stored())
        }

    /**
     * The other Budget Account each Sent Record sent as a linked transfer named, by the record's `id`: the
     * `transfer_budget_account_id` of the linked-transfer line of the plan that last sent it, for its Bank Transaction.
     */
    private suspend fun linkedTo(): Map<Long, Long> {
        val linked = dao.sentRecords().filter { it.sentAsTransfer }
        val itemsByPlan = linked.map { it.uploadPlanId }.distinct().associateWith { dao.itemsOf(it) }
        return linked.mapNotNull { record ->
            itemsByPlan[record.uploadPlanId].orEmpty()
                .firstOrNull { it.writeKind == UploadPlanItemKind.LinkedTransfer.text && it.bankTransaction == record.bankTransaction }
                ?.transferBudgetAccountId?.let { record.id to it }
        }.toMap()
    }

    override suspend fun openPlan(): StoredUploadPlan? = db.withTransaction {
        val state = coordinator.state() ?: return@withTransaction null
        if (RoomCoordinatorStore.modeOf(state.mode) != CoordinatorMode.PlanOpen) return@withTransaction null
        state.uploadPlanId?.let { dao.plan(it) }?.stored()
    }

    override suspend fun plan(id: Long): StoredUploadPlan? = dao.plan(id)?.stored()

    override suspend fun headerOf(id: Long): UploadPlanHeader? =
        dao.itemsOf(id).firstOrNull { it.position == UploadPlanItemEntity.HEADER_POSITION }?.let { header ->
            if (header.writeKind != UploadPlanItemKind.Header.text) throw UnreadableStoredData(MAIN_PART)
            UploadPlanHeader(header.stateVersion ?: throw UnreadableStoredData(MAIN_PART), header.changeCursor?.let(::ChangeCursor))
        }

    override suspend fun itemsOf(id: Long): List<UploadPlanItem> =
        dao.itemsOf(id).filter { it.position != UploadPlanItemEntity.HEADER_POSITION }.map { it.item() }

    override suspend fun eligibleOf(id: Long): List<PlannedEligibleTransaction> = dao.eligibleOf(id).map {
        PlannedEligibleTransaction(it.bankTransaction, valueOfText<UploadKind>(it.uploadKind, MAIN_PART) { kind -> kind.text }, it.clearCounterpart)
    }

    override suspend fun endPlan(id: Long, to: UploadPlanState): Boolean {
        require(to == UploadPlanState.Cancelled || to == UploadPlanState.Expired) { "A plan ends before its confirmation Cancelled or Expired." }
        return db.withTransaction {
            val state = coordinator.state() ?: return@withTransaction false
            if (RoomCoordinatorStore.modeOf(state.mode) != CoordinatorMode.PlanOpen || state.uploadPlanId != id) return@withTransaction false
            if (dao.moveState(id, UploadPlanState.AwaitingConfirmation.text, to.text) != 1) return@withTransaction false
            coordinator.setMode(RoomCoordinatorStore.textOf(CoordinatorMode.Normal), null)
            true
        }
    }

    override suspend fun restart(): UploadRestart = db.withTransaction {
        // ADR-007 §8: also a plan in restored data, whose upload_plan_id O-12 emptied, awaits no more.
        val expired = dao.moveAllStates(UploadPlanState.AwaitingConfirmation.text, UploadPlanState.Expired.text)
        val unknown = dao.moveAllOutcomes(SentRecordOutcome.NotYetKnown.text, SentRecordOutcome.Unknown.text)
        if (unknown > 0) dao.raiseStateVersion()
        coordinator.resetMode(RoomCoordinatorStore.textOf(CoordinatorMode.Normal))
        UploadRestart(expired, unknown)
    }
}

private fun UploadPlanToStore.entity() = UploadPlanEntity(
    budgetId = budgetId,
    bankAccountId = bankAccountId,
    preparedAt = preparedAt,
    expiresAt = expiresAt,
    newCount = newCount,
    matchCount = matchCount,
    counterpartCount = counterpartCount,
    totalInflow = totalInflow.thousandths,
    totalOutflow = totalOutflow.thousandths,
    state = UploadPlanState.AwaitingConfirmation.text,
)
