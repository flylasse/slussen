package slussen.testing

import slussen.core.port.ClearingToStore
import slussen.core.port.CoordinatorMode
import slussen.core.port.OutcomeToStore
import slussen.core.port.PlanExpired
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordNotStored
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredSentRecord
import slussen.core.port.StoredTransferCounterpart
import slussen.core.port.TransferCounterpartState
import slussen.core.port.UploadReadBack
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant

/**
 * In-memory fake of O-6 [UploadStore] (ADR-002 §3, ADR-007 §4, §5, §8), all or nothing like the real one, on the stored
 * copy and Sent Records of [copies], the mode and `upload_plan_id` of [coordinator] and the `state_version` of
 * [stateVersion]. A test makes O-6 fail with [failsToPrepare], the reads of a plan's items with [failsToReadItems], the
 * end of a plan with [failsToEnd] and the restart with [failsToRestart]; [afterPrepare] runs once O-6 has stored a plan.
 * O-7 to O-9 and O-14 (phase C5b) fail with [failsToConfirm], [failsToRecordOutcomes], [failsToRecordClearing] and
 * [failsToFinish], each before anything is changed; [interrupt] is called with the name of each point between two steps
 * of an Upload, so that a test can end the process there ("confirmPlan:before", "confirmPlan:after",
 * "recordOutcomes:after", "recordClearing:after", "finishUpload:before", "finishUpload:after").
 */
class InMemoryUploadStore(
    private val copies: InMemoryBudgetAppCopyStore,
    private val coordinator: InMemoryCoordinatorStore,
    private val stateVersion: InMemoryStateVersion,
    /** The Bank Accounts with their Account Mappings, whose `first_sent_at` O-7 records. */
    private val connections: InMemoryConnectionStore? = null,
    /** The stored Bank Transactions, for the Bank Account of each in the Decision Journal. */
    private val bankTransactions: () -> List<StoredBankTransaction> = { emptyList() },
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
    var failsToConfirm: Boolean = false

    /** When set, O-7 stores everything and then fails as if its answer were lost after the commit. */
    var failsAfterConfirming: Boolean = false
    var failsToRecordOutcomes: Boolean = false
    var failsToRecordClearing: Boolean = false

    /** How many tries of O-9 fail before one succeeds. */
    var failsToFinish: Int = 0
    var interrupt: (String) -> Unit = {}

    /** When set, every read of a plan fails, as a storage that cannot be read would. */
    var failsToReadPlans: Boolean = false

    /** How many reads of a plan's items succeed before every further one fails. */
    var itemReadsBeforeFailing: Int = Int.MAX_VALUE
    private var nextId = 500L
    private var nextSentRecordId = 80_000L
    private var nextCounterpartId = 90_000L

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

    override suspend fun plan(id: Long): StoredUploadPlan? {
        if (failsToReadPlans) throw IllegalStateException("The invented storage of this test cannot be read.")
        return plans.firstOrNull { it.id == id }
    }

    override suspend fun headerOf(id: Long): UploadPlanHeader? = headers[id]

    override suspend fun itemsOf(id: Long): List<UploadPlanItem> {
        if (itemReadsBeforeFailing-- <= 0) throw IllegalStateException("The invented storage of this test cannot be read.")
        if (failsToReadItems) throw IllegalStateException("The invented storage of this test cannot be read.")
        return items[id].orEmpty()
    }

    override suspend fun eligibleOf(id: Long): List<PlannedEligibleTransaction> = eligible[id].orEmpty()

    override suspend fun endPlan(id: Long, to: UploadPlanState): Boolean {
        require(to == UploadPlanState.Cancelled || to == UploadPlanState.Expired || to == UploadPlanState.ChangedBeforeWriting) {
            "A plan ends before its confirmation Cancelled, Expired or Changed Before Writing."
        }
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
        val interrupted = coordinator.uploadPlanId.takeIf { coordinator.mode == CoordinatorMode.Uploading }
        val awaiting = plans.count { it.state == UploadPlanState.AwaitingConfirmation }
        plans.replaceAll { if (it.state == UploadPlanState.AwaitingConfirmation) it.copy(state = UploadPlanState.Expired) else it }
        val notYetKnown = copies.sentRecords.count { it.outcome == SentRecordOutcome.NotYetKnown }
        copies.sentRecords.replaceAll { if (it.outcome == SentRecordOutcome.NotYetKnown) it.copy(outcome = SentRecordOutcome.Unknown) else it }
        // S-B-121: an Upload cut short sets the Comparison marker in the same commit, so the start gives the statuses again from stored data.
        if (interrupted != null || notYetKnown > 0) {
            stateVersion.raise()
            copies.pending = true
        }
        coordinator.mode = CoordinatorMode.Normal
        coordinator.uploadPlanId = null
        return UploadRestart(awaiting, notYetKnown, interrupted)
    }

    override suspend fun stateVersion(): Long = stateVersion.value

    override suspend fun linkedSends(): Map<Long, Long> = linkedTo()

    override suspend fun bankAccountsOf(bankTransactionIds: Set<Long>): Map<Long, Long> =
        bankTransactions().filter { it.id in bankTransactionIds }.associate { it.id to it.bankAccountId }

    override suspend fun confirmPlan(id: Long, now: Instant, refusesReusedImportIdentifier: Boolean) {
        interrupt("confirmPlan:before")
        if (failsToConfirm) throw SentRecordNotStored("The invented storage of this test cannot be written.")
        val plan = plans.firstOrNull { it.id == id } ?: throw SentRecordNotStored("No such plan.")
        // ADR-002 §4 step 0: the expiry inside the transaction, with the coordinator's one now.
        if (!now.isBefore(plan.expiresAt)) throw PlanExpired()
        if (coordinator.mode != CoordinatorMode.PlanOpen || coordinator.uploadPlanId != id || plan.state != UploadPlanState.AwaitingConfirmation) {
            throw SentRecordNotStored("The plan no longer awaits confirmation.")
        }
        if (headers[id]?.stateVersion != stateVersion.value) throw SentRecordNotStored("Something changed since the plan was prepared.")
        // ADR-002 §4: one send of a Bank Transaction in a plan; a plan that sends one twice is refused (A7).
        val sends = items[id].orEmpty().filter { it.kind != UploadWriteKind.ClearCounterpart }
        if (sends.map { it.storedBankTransaction }.toSet().size != sends.size) throw SentRecordNotStored("Two items send one Bank Transaction.")
        val records = copies.sentRecords.toMutableList()
        val mappings = connections?.bankAccountList?.toMutableList()
        val transactions = bankTransactions().associateBy { it.id }
        for (item in items[id].orEmpty().filter { it.kind != UploadWriteKind.ClearCounterpart }) {
            val bankTransaction = requireNotNull(item.storedBankTransaction)
            val reusedId = item.reusedSentRecordId
            if (reusedId == null) {
                // ADR-002 §4 step 1, the unique Import Identifier per Budget Account.
                if (records.any { it.budgetAccountId == item.budgetAccountId && it.importIdentifier == item.importIdentifier }) {
                    throw SentRecordNotStored("The Budget Account already holds this Import Identifier.")
                }
                records += StoredSentRecord(
                    bankTransaction, item.budgetAccountId, item.kind == UploadWriteKind.LinkedTransfer, SentRecordOutcome.NotYetKnown,
                    item.importIdentifier, requireNotNull(item.occurrence), now, null, nextSentRecordId++, id,
                )
            } else {
                val index = records.indexOfFirst { it.id == reusedId }
                val reused = records.getOrNull(index) ?: throw SentRecordNotStored("The reused Sent Record is gone.")
                // ADR-002 §4 step 2: only where its outcome still equals reused_outcome.
                if (reused.outcome != item.reusedOutcome) throw SentRecordNotStored("The reused Sent Record changed since preparation.")
                // S-B-106: a resend of an unsettled send, to a Budget App that does not refuse a reused Import Identifier, only while an Import Anyway decided after that send holds.
                if (!refusesReusedImportIdentifier && (reused.outcome == SentRecordOutcome.NotYetKnown || reused.outcome == SentRecordOutcome.Unknown)) {
                    val decision = copies.reviewDecisions.firstOrNull { it.storedBankTransaction == bankTransaction }
                    val sentAt = reused.sentAt
                    if (decision?.choice != ReviewChoice.ImportAnyway || sentAt == null || !decision.decidedAt.isAfter(sentAt)) {
                        throw SentRecordNotStored("No Import Anyway decided after the send allows this resend.")
                    }
                }
                records[index] = reused.copy(
                    outcome = SentRecordOutcome.NotYetKnown, uploadPlanId = id, sentAt = now, budgetAccountId = item.budgetAccountId,
                    sentAsTransfer = item.kind == UploadWriteKind.LinkedTransfer,
                )
            }
            // ADR-002 §4 step 3: the first send through each Account Mapping a new send or a retry of a Rejected send goes through.
            if (mappings != null && (reusedId == null || item.reusedOutcome == SentRecordOutcome.Rejected)) {
                val bankAccountId = transactions[bankTransaction]?.bankAccountId
                val index = mappings.indexOfFirst { it.id == bankAccountId }
                val mapping = mappings.getOrNull(index)?.mapping
                if (mapping != null && mapping.budgetAccountId == item.budgetAccountId && mapping.firstSentAt == null) {
                    mappings[index] = mappings[index].copy(mapping = mapping.copy(firstSentAt = now))
                }
            }
        }
        // All or nothing: nothing above changed what is stored until here.
        copies.sentRecords.clear()
        copies.sentRecords += records
        if (mappings != null) {
            connections!!.bankAccountList.clear()
            connections.bankAccountList += mappings
        }
        plans.replaceAll { if (it.id == id) it.copy(state = UploadPlanState.Confirmed) else it }
        coordinator.mode = CoordinatorMode.Uploading
        stateVersion.raise()
        interrupt("confirmPlan:after")
        if (failsAfterConfirming) throw IllegalStateException("The invented storage of this test lost the answer to its commit.")
    }

    override suspend fun recordOutcomes(id: Long, budgetAccountId: Long, outcomes: List<OutcomeToStore>) {
        // As Room's withTransaction does, a cancelled caller stores nothing.
        currentCoroutineContext().ensureActive()
        if (failsToRecordOutcomes) throw IllegalStateException("The invented storage of this test cannot be written.")
        val planItems = items[id].orEmpty().associateBy { it.position }
        val records = copies.sentRecords.toMutableList()
        val emptied = mutableListOf<Pair<StoredSentRecord, Instant>>()
        for (outcome in outcomes) {
            val item = requireNotNull(planItems[outcome.position]) { "No such item." }
            require(item.budgetAccountId == budgetAccountId && item.kind != UploadWriteKind.ClearCounterpart) { "The item is not a send of this Budget Account." }
            val index = records.indexOfFirst { record ->
                record.uploadPlanId == id && record.outcome == SentRecordOutcome.NotYetKnown &&
                    if (item.reusedSentRecordId != null) record.id == item.reusedSentRecordId
                    else record.storedBankTransaction == item.storedBankTransaction && record.budgetAccountId == item.budgetAccountId && record.importIdentifier == item.importIdentifier
            }
            if (index < 0) continue
            val record = records[index]
            when (outcome) {
                is OutcomeToStore.Written -> records[index] = record.copy(outcome = SentRecordOutcome.Written, budgetAppReference = outcome.budgetAppReference)
                is OutcomeToStore.AlreadyPresent -> records[index] = record.copy(outcome = SentRecordOutcome.AlreadyPresent, budgetAppReference = outcome.budgetAppReference)
                is OutcomeToStore.Rejected -> records[index] = record.copy(outcome = SentRecordOutcome.Rejected)
                is OutcomeToStore.Unknown -> records[index] = record.copy(outcome = SentRecordOutcome.Unknown)
                // S-B-85, S-B-129: the outcome and the time of sending the item kept from preparation and its Budget Account, nothing more; a new send's record is deleted.
                is OutcomeToStore.NotSent -> {
                    record.sentAt?.let { emptied += record to it }
                    if (item.reusedSentRecordId == null) {
                        records.removeAt(index)
                    } else {
                        records[index] = record.copy(outcome = requireNotNull(item.reusedOutcome), budgetAccountId = item.budgetAccountId, sentAt = item.reusedSentAt ?: record.sentAt)
                    }
                }
            }
        }
        if (records != copies.sentRecords) {
            copies.sentRecords.clear()
            copies.sentRecords += records
            stateVersion.raise()
        }
        emptied.forEach { (record, at) -> emptyFirstSent(record, at) }
        interrupt("recordOutcomes:after")
    }

    /** S-B-129, as the Room store: `first_sent_at` set at [at] for [record] is emptied when no send of that time through the Account Mapping is left. */
    private fun emptyFirstSent(record: StoredSentRecord, at: Instant) {
        val mappings = connections?.bankAccountList ?: return
        val bankAccountOf = bankTransactions().associate { it.id to it.bankAccountId }
        val bankAccountId = bankAccountOf[record.storedBankTransaction]
        val left = copies.sentRecords.any { it.sentAt == at && it.budgetAccountId == record.budgetAccountId && bankAccountOf[it.storedBankTransaction] == bankAccountId }
        val index = mappings.indexOfFirst { it.id == bankAccountId && it.mapping?.budgetAccountId == record.budgetAccountId && it.mapping?.firstSentAt == at }
        if (!left && index >= 0) mappings[index] = mappings[index].copy(mapping = mappings[index].mapping?.copy(firstSentAt = null))
    }

    override suspend fun recordClearing(clearing: ClearingToStore) {
        currentCoroutineContext().ensureActive()
        if (failsToRecordClearing) throw IllegalStateException("The invented storage of this test cannot be written.")
        val counterparts = copies.transferCounterparts
        val before = counterparts.toList()
        when (clearing) {
            is ClearingToStore.NewCounterpart -> {
                val item = requireNotNull(items[clearing.planId]?.firstOrNull { it.position == clearing.position && it.kind == UploadWriteKind.LinkedTransfer })
                val record = requireNotNull(
                    copies.sentRecords.firstOrNull {
                        it.uploadPlanId == clearing.planId && it.storedBankTransaction == item.storedBankTransaction && it.importIdentifier == item.importIdentifier
                    },
                )
                val state = if (clearing.cleared) TransferCounterpartState.Cleared else TransferCounterpartState.Uncleared
                val clearedAt = clearing.at.takeIf { clearing.cleared }
                val index = counterparts.indexOfFirst { it.sentRecordId == record.id }
                if (index >= 0) {
                    if (clearing.cleared) counterparts[index] = counterparts[index].copy(state = state, clearedAt = clearedAt)
                } else {
                    check(counterparts.none { it.budgetAppReference == clearing.budgetAppReference }) { "The counterpart is recorded for another send." }
                    counterparts += StoredTransferCounterpart(nextCounterpartId++, record.id, clearing.budgetAccountId, clearing.budgetAppReference, state, clearedAt, null)
                }
            }
            is ClearingToStore.Cleared -> {
                val index = counterparts.indexOfFirst { it.id == clearing.transferCounterpartId && it.state == TransferCounterpartState.Uncleared }
                if (index >= 0) counterparts[index] = counterparts[index].copy(state = TransferCounterpartState.Cleared, clearedAt = clearing.at)
            }
        }
        if (counterparts != before) stateVersion.raise()
        interrupt("recordClearing:after")
    }

    override suspend fun finishUpload(id: Long): Int {
        interrupt("finishUpload:before")
        currentCoroutineContext().ensureActive()
        if (failsToFinish > 0) {
            failsToFinish--
            throw IllegalStateException("The invented storage of this test cannot be written.")
        }
        val left = copies.sentRecords.count { it.uploadPlanId == id && it.outcome == SentRecordOutcome.NotYetKnown }
        copies.sentRecords.replaceAll { if (it.uploadPlanId == id && it.outcome == SentRecordOutcome.NotYetKnown) it.copy(outcome = SentRecordOutcome.Unknown) else it }
        if (left > 0) stateVersion.raise()
        if (coordinator.mode == CoordinatorMode.Uploading && coordinator.uploadPlanId == id) {
            coordinator.mode = CoordinatorMode.Normal
            coordinator.uploadPlanId = null
        }
        interrupt("finishUpload:after")
        return left
    }

    override suspend fun latestConfirmed(budgetId: Long): UploadReadBack? {
        val ofBudget = plans.filter { it.budgetId == budgetId }
        val confirmed = ofBudget.filter { it.state == UploadPlanState.Confirmed }.maxByOrNull { it.id } ?: return null
        // S-B-74: shown until the next Upload Plan of that Budget is prepared.
        if (ofBudget.any { it.id > confirmed.id }) return null
        val records = copies.sentRecords.filter { it.uploadPlanId == confirmed.id }
        return UploadReadBack(
            confirmed, items[confirmed.id].orEmpty(), records,
            copies.transferCounterparts.filter { counterpart ->
                records.any { it.id == counterpart.sentRecordId } || items[confirmed.id].orEmpty().any { it.transferCounterpartId == counterpart.id }
            },
        )
    }
}
