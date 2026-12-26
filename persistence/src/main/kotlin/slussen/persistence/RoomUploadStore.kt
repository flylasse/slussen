package slussen.persistence

import slussen.core.port.StoredPart
import androidx.room.withTransaction
import slussen.core.port.ClearingToStore
import slussen.core.port.CoordinatorMode
import slussen.core.port.OutcomeToStore
import slussen.core.port.PlanExpired
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordNotStored
import slussen.core.port.TransferCounterpartState
import slussen.core.port.UploadReadBack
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
import slussen.persistence.main.SentRecordEntity
import slussen.persistence.main.TransferCounterpartEntity
import slussen.persistence.main.SlussenDatabase
import slussen.persistence.main.UploadPlanEntity
import slussen.persistence.main.UploadPlanItemEntity
import slussen.persistence.main.UploadPlanItemKind
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.value.Amount
import java.time.Instant

private val MAIN_PART = StoredPart.TransactionsDecisionsAndSettings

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
    reusedSentAt = reusedSentAt,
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
    reusedSentAt = reusedSentAt,
)

/**
 * O-6, O-7, O-8, O-9 and O-14 [UploadStore] in `slussen.db` (ADR-002 §3, §4, ADR-007 §4 to §8): the plan, its Eligible
 * Transactions, its write set with the header line, the Sent Records before and after the send, the Transfer
 * Counterparts of the clearing and the mode of `coordinator_state`, each change one transaction on the one database. It
 * reads what a plan is worked out from through [comparisons], inside the same transaction.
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
        require(to == UploadPlanState.Cancelled || to == UploadPlanState.Expired || to == UploadPlanState.ChangedBeforeWriting) {
            "A plan ends before its confirmation Cancelled, Expired or Changed Before Writing."
        }
        return db.withTransaction {
            val state = coordinator.state() ?: return@withTransaction false
            if (RoomCoordinatorStore.modeOf(state.mode) != CoordinatorMode.PlanOpen || state.uploadPlanId != id) return@withTransaction false
            if (dao.moveState(id, UploadPlanState.AwaitingConfirmation.text, to.text) != 1) return@withTransaction false
            coordinator.setMode(RoomCoordinatorStore.textOf(CoordinatorMode.Normal), null)
            true
        }
    }

    override suspend fun restart(): UploadRestart = db.withTransaction {
        val state = coordinator.state()
        val interrupted = state?.uploadPlanId?.takeIf { state.mode.let(RoomCoordinatorStore::modeOf) == CoordinatorMode.Uploading }
        // ADR-007 §8: also a plan in restored data, whose upload_plan_id O-12 emptied, awaits no more.
        val expired = dao.moveAllStates(UploadPlanState.AwaitingConfirmation.text, UploadPlanState.Expired.text)
        val unknown = dao.moveAllOutcomes(SentRecordOutcome.NotYetKnown.text, SentRecordOutcome.Unknown.text)
        // S-B-121: an Upload cut short leaves the statuses of the last Comparison; the Comparison marker, set in this commit, has them given again from stored data at this start (ADR-007 §3a, §8).
        if (interrupted != null || unknown > 0) db.budgetAppCopy().storeComparisonPending(true)
        coordinator.resetMode(RoomCoordinatorStore.textOf(CoordinatorMode.Normal))
        UploadRestart(expired, unknown, interrupted)
    }

    override suspend fun stateVersion(): Long = coordinator.stateVersion() ?: throw UnreadableStoredData(MAIN_PART)

    override suspend fun linkedSends(): Map<Long, Long> = db.withTransaction { linkedTo() }

    override suspend fun bankAccountsOf(bankTransactionIds: Set<Long>): Map<Long, Long> =
        if (bankTransactionIds.isEmpty()) emptyMap() else dao.bankTransactionsIn(bankTransactionIds.toList()).associate { it.id to it.bankAccountId }

    /**
     * O-7 (ADR-002 §4, ADR-007 §6 step 6), all or nothing: the expiry with the coordinator's [now], the mode Plan Open for
     * this plan, the plan Awaiting Confirmation and `state_version` as captured; then a Sent Record Not Yet Known for every
     * new send, the reused one updated for every retry while its outcome is the one captured, `first_sent_at`, the plan
     * Confirmed and the mode Uploading. Clearing items touch no Sent Record (B-02).
     */
    override suspend fun confirmPlan(id: Long, now: Instant, refusesReusedImportIdentifier: Boolean) {
        db.withTransaction {
            val plan = dao.plan(id) ?: throw SentRecordNotStored("No such plan.")
            // ADR-002 §4 step 0: the expiry inside the transaction, with the one time the coordinator took.
            if (!now.isBefore(plan.expiresAt)) throw PlanExpired()
            val state = coordinator.state() ?: throw SentRecordNotStored("No coordinator state.")
            if (RoomCoordinatorStore.modeOf(state.mode) != CoordinatorMode.PlanOpen || state.uploadPlanId != id ||
                plan.state != UploadPlanState.AwaitingConfirmation.text
            ) {
                throw SentRecordNotStored("The plan no longer awaits confirmation.")
            }
            val header = headerOf(id) ?: throw SentRecordNotStored("The plan has no header.")
            if (header.stateVersion != state.stateVersion) throw SentRecordNotStored("Something changed since the plan was prepared.")
            // UC-006 BR-006: Each transaction is recorded in the Sent Record before it is sent, once per plan: a plan with two sends of one Bank Transaction is refused (A7).
            val sends = itemsOf(id).filter { it.kind != UploadWriteKind.ClearCounterpart }
            if (sends.map { it.storedBankTransaction }.toSet().size != sends.size) throw SentRecordNotStored("Two items send one Bank Transaction.")
            val transactions = dao.itemsOf(id).mapNotNull { it.bankTransaction }.distinct().let { ids ->
                if (ids.isEmpty()) emptyMap() else dao.bankTransactionsIn(ids).associateBy { it.id }
            }
            for (item in sends) {
                val bankTransaction = item.storedBankTransaction ?: throw SentRecordNotStored("A send names its Bank Transaction.")
                val importIdentifier = item.importIdentifier ?: throw SentRecordNotStored("A send carries its Import Identifier.")
                val reusedId = item.reusedSentRecordId
                if (reusedId == null) {
                    // ADR-002 §4 step 1: the unique (budget_account_id, import_identifier) refuses a second record.
                    if (dao.sentRecordIn(item.budgetAccountId, importIdentifier) != null) throw SentRecordNotStored("The Budget Account already holds this Import Identifier.")
                    dao.insertSentRecord(
                        SentRecordEntity(
                            bankTransaction = bankTransaction, uploadPlanId = id, budgetAccountId = item.budgetAccountId, importIdentifier = importIdentifier,
                            occurrence = item.occurrence ?: throw SentRecordNotStored("A send carries its occurrence."),
                            bookedDate = item.bookedDate ?: throw SentRecordNotStored("A send carries its date."),
                            amount = item.amount?.thousandths ?: throw SentRecordNotStored("A send carries its amount."),
                            sentAsTransfer = item.kind == UploadWriteKind.LinkedTransfer, sentAt = now,
                            outcome = SentRecordOutcome.NotYetKnown.text, budgetAppReference = null,
                        ),
                    )
                } else {
                    val reused = dao.sentRecord(reusedId) ?: throw SentRecordNotStored("The reused Sent Record is gone.")
                    // ADR-002 §4 step 2: only where its outcome still equals the one captured at preparation.
                    if (reused.outcome != item.reusedOutcome?.text) throw SentRecordNotStored("The reused Sent Record changed since preparation.")
                    // UC-004 BR-008: Where the Budget App does not refuse a reused Import Identifier, an unknown outcome is sent again only on the Operator's Import Anyway, decided after that send (S-B-106).
                    val unsettled = reused.outcome == SentRecordOutcome.NotYetKnown.text || reused.outcome == SentRecordOutcome.Unknown.text
                    if (!refusesReusedImportIdentifier && unsettled) {
                        val decision = dao.reviewDecisionOf(bankTransaction)
                        if (decision?.choice != ReviewChoice.ImportAnyway.text || !decision.decidedAt.isAfter(reused.sentAt)) {
                            throw SentRecordNotStored("No Import Anyway decided after the send allows this resend.")
                        }
                    }
                    val updated = reused.copy(
                        uploadPlanId = id, budgetAccountId = item.budgetAccountId, sentAt = now,
                        bookedDate = item.bookedDate ?: reused.bookedDate, amount = item.amount?.thousandths ?: reused.amount,
                        sentAsTransfer = item.kind == UploadWriteKind.LinkedTransfer, outcome = SentRecordOutcome.NotYetKnown.text,
                    )
                    if (!dao.updateSentRecord(updated)) throw SentRecordNotStored("The reused Sent Record could not be updated.")
                }
                // ADR-002 §4 step 3: the first send through each Account Mapping a new send or a retry of a Rejected send goes through.
                if (reusedId == null || item.reusedOutcome == SentRecordOutcome.Rejected) {
                    transactions[bankTransaction]?.let { dao.recordFirstSent(it.bankAccountId, item.budgetAccountId, now) }
                }
            }
            if (dao.moveState(id, UploadPlanState.AwaitingConfirmation.text, UploadPlanState.Confirmed.text) != 1) {
                throw SentRecordNotStored("The plan could not be confirmed.")
            }
            coordinator.setMode(RoomCoordinatorStore.textOf(CoordinatorMode.Uploading), id)
            dao.raiseStateVersion()
        }
    }

    /** The Sent Record this plan's O-7 left for the transaction-send [item], while its outcome is Not Yet Known. */
    private suspend fun notYetKnownOf(planId: Long, item: UploadPlanItem): SentRecordEntity? {
        val record = item.reusedSentRecordId?.let { dao.sentRecord(it) }
            ?: dao.sentRecordIn(item.budgetAccountId, item.importIdentifier ?: return null)
        return record?.takeIf { it.uploadPlanId == planId && it.outcome == SentRecordOutcome.NotYetKnown.text && it.bankTransaction == item.storedBankTransaction }
    }

    /** O-8 (ADR-007 §6 step 7): the answers of one Budget Account's call, all or nothing; only a record Not Yet Known of this plan changes. */
    override suspend fun recordOutcomes(id: Long, budgetAccountId: Long, outcomes: List<OutcomeToStore>) {
        db.withTransaction {
            val items = itemsOf(id).associateBy { it.position }
            for (outcome in outcomes) {
                val item = items[outcome.position] ?: throw IllegalStateException("No such item.")
                check(item.budgetAccountId == budgetAccountId && item.kind != UploadWriteKind.ClearCounterpart) { "The item is not a send of this Budget Account." }
                val record = notYetKnownOf(id, item) ?: continue
                when (outcome) {
                    is OutcomeToStore.Written -> dao.updateSentRecord(record.copy(outcome = SentRecordOutcome.Written.text, budgetAppReference = outcome.budgetAppReference))
                    is OutcomeToStore.AlreadyPresent -> dao.updateSentRecord(record.copy(outcome = SentRecordOutcome.AlreadyPresent.text, budgetAppReference = outcome.budgetAppReference))
                    is OutcomeToStore.Rejected -> dao.updateSentRecord(record.copy(outcome = SentRecordOutcome.Rejected.text))
                    is OutcomeToStore.Unknown -> dao.updateSentRecord(record.copy(outcome = SentRecordOutcome.Unknown.text))
                    // S-B-85, S-B-129: the outcome and the time of sending the item kept from preparation and its Budget Account, nothing more; a new send's record is deleted.
                    is OutcomeToStore.NotSent -> {
                        val restored = item.reusedOutcome
                        if (item.reusedSentRecordId == null || restored == null) {
                            check(dao.deleteSentRecord(record.id, SentRecordOutcome.NotYetKnown.text) == 1) { "The Sent Record could not be deleted." }
                            dao.raiseStateVersion()
                        } else {
                            dao.updateSentRecord(record.copy(outcome = restored.text, budgetAccountId = item.budgetAccountId, sentAt = item.reusedSentAt ?: record.sentAt))
                        }
                        // S-B-129: the first_sent_at this plan's O-7 set is emptied once no send of that O-7 through the Account Mapping is left.
                        dao.emptyFirstSent(record.bankTransaction, record.budgetAccountId, record.sentAt)
                    }
                }
            }
        }
    }

    /** O-14 (ADR-002 §3): a clearing result, all or nothing; it never inserts, resets or changes a Sent Record. */
    override suspend fun recordClearing(clearing: ClearingToStore) {
        db.withTransaction {
            when (clearing) {
                is ClearingToStore.NewCounterpart -> {
                    val item = itemsOf(clearing.planId).firstOrNull { it.position == clearing.position && it.kind == UploadWriteKind.LinkedTransfer }
                        ?: throw IllegalStateException("No linked transfer at this position.")
                    val record = item.importIdentifier?.let { dao.sentRecordIn(item.budgetAccountId, it) }
                        ?.takeIf { it.uploadPlanId == clearing.planId && it.bankTransaction == item.storedBankTransaction }
                        ?: throw IllegalStateException("The leg's Sent Record is not this plan's.")
                    val state = if (clearing.cleared) TransferCounterpartState.Cleared else TransferCounterpartState.Uncleared
                    val existing = dao.transferCounterpartOf(record.id)
                    if (existing == null) {
                        dao.insertTransferCounterpart(
                            TransferCounterpartEntity(
                                sentRecordId = record.id, budgetAccountId = clearing.budgetAccountId, budgetAppReference = clearing.budgetAppReference,
                                state = state.text, clearedAt = clearing.at.takeIf { clearing.cleared }, settledByBankTransaction = null,
                            ),
                        )
                    } else if (clearing.cleared) {
                        dao.updateTransferCounterpart(existing.copy(state = state.text, clearedAt = clearing.at))
                    }
                }
                is ClearingToStore.Cleared -> {
                    val existing = dao.transferCounterpart(clearing.transferCounterpartId)
                    if (existing != null && existing.state == TransferCounterpartState.Uncleared.text) {
                        dao.updateTransferCounterpart(existing.copy(state = TransferCounterpartState.Cleared.text, clearedAt = clearing.at))
                    }
                }
            }
        }
    }

    /** O-9 (ADR-007 §6 step 10): the sends of this plan still Not Yet Known become Unknown, and the mode Normal. */
    override suspend fun finishUpload(id: Long): Int = db.withTransaction {
        val left = dao.moveOutcomesOfPlan(id, SentRecordOutcome.NotYetKnown.text, SentRecordOutcome.Unknown.text)
        if (left > 0) dao.raiseStateVersion()
        val state = coordinator.state()
        if (state != null && RoomCoordinatorStore.modeOf(state.mode) == CoordinatorMode.Uploading && state.uploadPlanId == id) {
            coordinator.setMode(RoomCoordinatorStore.textOf(CoordinatorMode.Normal), null)
        }
        left
    }

    /** S-B-74 (UC-006 BR-019): the latest confirmed plan of [budgetId] with what it sent, until a later plan of the Budget is prepared. */
    override suspend fun latestConfirmed(budgetId: Long): UploadReadBack? = db.withTransaction {
        val latest = dao.latestPlanOf(budgetId) ?: return@withTransaction null
        if (latest.state != UploadPlanState.Confirmed.text) return@withTransaction null
        val items = itemsOf(latest.id)
        val records = dao.sentRecordsOfPlan(latest.id)
        val counterparts = dao.transferCounterparts().filter { counterpart ->
            records.any { it.id == counterpart.sentRecordId } || items.any { it.transferCounterpartId == counterpart.id }
        }
        UploadReadBack(latest.stored(), items, records.map { it.stored() }, counterparts.map { it.stored() })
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
