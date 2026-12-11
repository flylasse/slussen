package slussen.core.port

import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.value.Amount
import java.time.Instant
import java.time.LocalDate

/** `UPLOAD_PLAN` (entity model) as stored: one Budget, or one Bank Account of it, with its counts, totals and expiry (UC-006 BR-002, BR-003). */
data class StoredUploadPlan(
    val id: Long,
    val budgetId: Long,
    /** The Bank Account the plan is limited to; null for a plan of the whole Budget. */
    val bankAccountId: Long?,
    val preparedAt: Instant,
    val expiresAt: Instant,
    /** The transactions the plan creates, a resend of an earlier send included. */
    val newCount: Int,
    val matchCount: Int,
    /** The clearing items plus the linked transfers whose Transfer Counterpart is cleared in the same Upload (ADR-007 §4). */
    val counterpartCount: Int,
    val totalInflow: Amount,
    /** The sum of the outflows, as a positive amount. */
    val totalOutflow: Amount,
    val state: UploadPlanState,
)

/** The write kinds of `upload_plan_item` (ADR-002 §2, ADR-007 §4): the two families of writes. */
enum class UploadWriteKind {
    /** A transaction-send item written as one ordinary transaction. */
    Create,

    /** A transaction-send item written as one linked transfer through one Transfer Leg (UC-006 BR-009). */
    LinkedTransfer,

    /** A clearing item: an existing Transfer Counterpart marked Cleared (UC-006 BR-010, A11); it never touches a Sent Record. */
    ClearCounterpart,
}

/**
 * One line of an Upload Plan's write set (`upload_plan_item`, ADR-007 §4), at [position] from 1: a transaction-send item
 * with its exact payload, or a clearing item naming an existing Transfer Counterpart. Inserted once by O-6, never updated.
 */
data class UploadPlanItem(
    val position: Int,
    val kind: UploadWriteKind,
    /** The stored Bank Transaction a transaction-send item writes; null for a clearing item. */
    val storedBankTransaction: Long? = null,
    /** The Budget Account the item writes to, or the one its Transfer Counterpart lies in. */
    val budgetAccountId: Long,
    val importIdentifier: String? = null,
    val occurrence: Int? = null,
    val bookedDate: LocalDate? = null,
    val amount: Amount? = null,
    /** The payee as sent, already shortened (UC-006 BR-015). */
    val payeeSent: String? = null,
    /** The memo as sent, already shortened (UC-006 BR-015). */
    val memoSent: String? = null,
    val cleared: Boolean? = null,
    /** For a linked transfer, the other Budget Account. */
    val transferBudgetAccountId: Long? = null,
    /** For a linked transfer, the clearing intent of `ELIGIBLE_TRANSACTION.clear_counterpart`. */
    val clearCounterpart: Boolean? = null,
    /** For a clearing item, the Transfer Counterpart it names, with its Budget App reference. */
    val transferCounterpartId: Long? = null,
    val counterpartReference: String? = null,
    /** For a retry, the Sent Record it reuses and the outcome that record had at preparation (ADR-007 §4, §6 step 6). */
    val reusedSentRecordId: Long? = null,
    val reusedOutcome: SentRecordOutcome? = null,
)

/** The header line of a plan's write set (ADR-002 §2): what the check before writing compares (ADR-007 §6 steps 2, 4). */
data class UploadPlanHeader(val stateVersion: Long, val changeCursor: ChangeCursor?)

/** `ELIGIBLE_TRANSACTION` (entity model): one Bank Transaction the plan writes, at most once per plan. */
data class PlannedEligibleTransaction(val storedBankTransaction: Long, val uploadKind: UploadKind, val clearCounterpart: Boolean)

/** What O-6 stores of a plan the core worked out: its counts and totals, its Eligible Transactions and its items. */
data class UploadPlanToStore(
    val budgetId: Long,
    val bankAccountId: Long?,
    val preparedAt: Instant,
    val expiresAt: Instant,
    val newCount: Int,
    val matchCount: Int,
    val counterpartCount: Int,
    val totalInflow: Amount,
    val totalOutflow: Amount,
    val eligible: List<PlannedEligibleTransaction>,
    /** The items in their order, positions from 1. */
    val items: List<UploadPlanItem>,
)

/**
 * What O-6 reads inside its transaction to work the plan out (ADR-007 §4): the [data] of the plan's one Budget as O-5
 * concluded it, and, for every Sent Record sent as a linked transfer, the other Budget Account its last send named
 * ([linkedTo], by the Sent Record's `id`), from the write set of the plan that sent it.
 */
data class UploadPlanGround(val data: ComparisonData, val linkedTo: Map<Long, Long>)

/** What O-6 did. */
sealed interface PlanStored {
    /** The plan is stored, Awaiting Confirmation, and the mode is Plan Open for it; a replaced plan is Cancelled. */
    data class Prepared(val plan: StoredUploadPlan) : PlanStored

    /** Nothing to plan (UC-006 A1): no plan is stored; a plan being replaced is Cancelled and the mode is Normal. */
    data object NothingToPlan : PlanStored

    /** The mode, or the plan being replaced, was no longer what the preparation started from: nothing is stored. */
    data object NotAdmitted : PlanStored
}

/** What the restart of ADR-007 §8 found and did. */
data class UploadRestart(
    /** The plans that awaited confirmation and are Expired now. */
    val expiredPlans: Int,
    /** The Sent Records that were Not Yet Known and are Unknown now. */
    val unknownSends: Int,
)

/**
 * O-6 `UploadStore.preparePlan` and the end of a plan before its confirmation (ADR-002 §3, ADR-007 §4, §5, §8), in
 * `slussen.db`. A plan, its Eligible Transactions and its write set raise no `state_version`; a Sent Record changed at a
 * restart does.
 */
interface UploadStore {
    /**
     * O-6, all or nothing: reads the [UploadPlanGround] of [budgetId], `coordinator_state.state_version` and the stored
     * `change_cursor` of [budgetId] in one transaction, works the plan out with [build] (the core's rules, applied to what
     * is stored) and stores it with its header line, its Eligible Transactions and its items, sets the mode to Plan Open
     * for it and, when [replacing] is given, sets that plan Cancelled and keeps the cursor its header captured (ADR-007
     * §5). Without [replacing] the mode must be Normal; with it, Plan Open for that plan, Awaiting Confirmation.
     */
    suspend fun preparePlan(budgetId: Long, replacing: Long?, build: (UploadPlanGround) -> UploadPlanToStore?): PlanStored

    /** The plan `coordinator_state.upload_plan_id` names while the mode is Plan Open, or null. */
    suspend fun openPlan(): StoredUploadPlan?

    suspend fun plan(id: Long): StoredUploadPlan?

    /** The header line of plan [id], or null when it has none. */
    suspend fun headerOf(id: Long): UploadPlanHeader?

    /** The items of plan [id] in their order, without the header line. */
    suspend fun itemsOf(id: Long): List<UploadPlanItem>

    suspend fun eligibleOf(id: Long): List<PlannedEligibleTransaction>

    /**
     * Ends plan [id] before its confirmation (ADR-007 §5): its state becomes [to] (Cancelled or Expired) and the mode
     * Normal, in one transaction, only while the mode is Plan Open for it and it awaits confirmation. False otherwise.
     */
    suspend fun endPlan(id: Long, to: UploadPlanState): Boolean

    /**
     * ADR-007 §8, in one transaction: every plan Awaiting Confirmation becomes Expired, every Sent Record Not Yet Known
     * becomes Unknown, and the mode becomes Normal with no plan named, also for a plan in restored data whose
     * `upload_plan_id` O-12 emptied.
     */
    suspend fun restart(): UploadRestart
}
