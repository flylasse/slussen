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
    /** For a retry, when that Sent Record was last sent at preparation: an item in no request puts it back (S-B-129, UC-006 A8). */
    val reusedSentAt: Instant? = null,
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
    /** The confirmed plan whose Upload the mode Uploading was for when the process ended, null when none was written. */
    val interruptedPlan: Long? = null,
)

/** O-7 found the plan past its expiry at the `now` the coordinator took after its read (ADR-002 §4 step 0, B-07): nothing changed. */
class PlanExpired : Exception("The Upload Plan expired before its confirmation was stored.")

/**
 * O-7 could not store the Sent Record of every transaction-send item (ADR-002 §4): a failure, a reused Sent Record that no
 * longer has the outcome captured at preparation, a resend an Import Anyway no longer allows (S-B-106), or a plan or mode
 * that is no longer the one confirmed. Nothing changed (UC-006 A7).
 */
class SentRecordNotStored(why: String) : Exception(why)

/**
 * What one transaction-send item at [position] of a plan came to, as O-8 stores it in its Sent Record (ADR-007 §6 step
 * 7). A Rejected answer to a retry of a send whose outcome was not known is never given here: the core gives Unknown for
 * it (UC-006 BR-020).
 */
sealed interface OutcomeToStore {
    val position: Int

    /** The Budget App created it: Written, with its identifier in the Budget App. */
    data class Written(override val position: Int, val budgetAppReference: String) : OutcomeToStore

    /** The Budget App already held its Import Identifier: Already Present, with its identifier when the answer gave one. */
    data class AlreadyPresent(override val position: Int, val budgetAppReference: String?) : OutcomeToStore

    /** The Budget App refused it by itself; the reason is never stored (UC-006 A9). */
    data class Rejected(override val position: Int) : OutcomeToStore

    /** Whether it reached the Budget App is not known (A8). */
    data class Unknown(override val position: Int) : OutcomeToStore

    /**
     * It was in no request (S-B-85, S-B-129): the Sent Record gets back the outcome and the `sent_at` the item kept from
     * preparation and the item's Budget Account, nothing more; a new send's Sent Record, which had none before, is deleted.
     * The `first_sent_at` O-7 set for it is emptied when no send of that O-7 through the Account Mapping is left.
     */
    data class NotSent(override val position: Int) : OutcomeToStore
}

/** The result of one clearing (ADR-007 §6 step 8), as O-14 stores it; it never inserts, resets or changes a Sent Record. */
sealed interface ClearingToStore {
    /**
     * The Transfer Counterpart the linked transfer at [position] of plan [planId] created, resolved by the read of its
     * created leg: recorded with that leg's Sent Record in [budgetAccountId] under [budgetAppReference], Cleared at [at]
     * when [cleared], else Uncleared.
     */
    data class NewCounterpart(
        val planId: Long,
        val position: Int,
        val budgetAccountId: Long,
        val budgetAppReference: String,
        val cleared: Boolean,
        val at: Instant,
    ) : ClearingToStore

    /** The stored Transfer Counterpart [transferCounterpartId], marked Cleared at [at]. */
    data class Cleared(val transferCounterpartId: Long, val at: Instant) : ClearingToStore
}

/**
 * The outcome of the latest confirmed Upload Plan of a Budget read back from what is stored (UC-006 step 13, BR-019,
 * S-B-74): the plan, its items, the Sent Records it last sent and the Transfer Counterparts of those.
 */
data class UploadReadBack(
    val plan: StoredUploadPlan,
    val items: List<UploadPlanItem>,
    /** The Sent Records whose `upload_plan_id` is this plan. */
    val sentRecords: List<StoredSentRecord>,
    val transferCounterparts: List<StoredTransferCounterpart>,
)

/**
 * O-6 to O-9 and O-14 of `UploadStore` (ADR-002 §3, §4; ADR-007 §4 to §8), in `slussen.db`: the plan, its end before
 * its confirmation, the Sent Record before every send, the outcomes, the clearings and the end of the Upload. A plan,
 * its Eligible Transactions and its write set raise no `state_version`; a change of a Sent Record or a Transfer
 * Counterpart does.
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
     * Ends plan [id] before its confirmation (ADR-007 §5, §6 steps 1 to 6): its state becomes [to] (Cancelled, Expired or
     * Changed Before Writing) and the mode Normal, in one transaction, only while the mode is Plan Open for it and it
     * awaits confirmation. False otherwise.
     */
    suspend fun endPlan(id: Long, to: UploadPlanState): Boolean

    /**
     * O-7 (ADR-002 §4), all or nothing, only while the mode is Plan Open for plan [id], it awaits confirmation, its header's
     * `state_version` is the stored one and [now] is before its `expires_at`: a Sent Record Not Yet Known for every new
     * send; every reused one updated (Not Yet Known, this plan, `sent_at`, date, amount, `sent_as_transfer` and the item's
     * Budget Account) only while its outcome is the one captured at preparation, and, when the Budget App does not refuse
     * a reused Import Identifier ([refusesReusedImportIdentifier] false), a resend of a send whose outcome was not known
     * only while an Import Anyway decided after its `sent_at` holds (S-B-106); `first_sent_at` of every Account Mapping a
     * new send or a retry of a Rejected send goes through, where empty; the plan Confirmed and the mode Uploading.
     * Clearing items are not touched. Throws [PlanExpired], or [SentRecordNotStored] when anything else fails.
     */
    suspend fun confirmPlan(id: Long, now: Instant, refusesReusedImportIdentifier: Boolean)

    /**
     * O-8, all or nothing: the [outcomes] of the transaction-send items of plan [id] in [budgetAccountId], each in the Sent
     * Record this plan's O-7 wrote for it, only while that record is still Not Yet Known for this plan.
     */
    suspend fun recordOutcomes(id: Long, budgetAccountId: Long, outcomes: List<OutcomeToStore>)

    /** O-14: one clearing's result; never a Sent Record. */
    suspend fun recordClearing(clearing: ClearingToStore)

    /**
     * O-9, all or nothing: the end of the Upload of plan [id]: every Sent Record of this plan still Not Yet Known becomes
     * Unknown (ADR-007 §8, as a restart does), and the mode Normal, while the mode is Uploading for it. Returns how many
     * became Unknown.
     */
    suspend fun finishUpload(id: Long): Int

    /** `coordinator_state.state_version` now, which the check before writing compares with the plan's header (ADR-007 §6 step 2). */
    suspend fun stateVersion(): Long

    /** The Bank Account of each of the stored Bank Transactions [bankTransactionIds], for the Decision Journal (UC-011 BR-001). */
    suspend fun bankAccountsOf(bankTransactionIds: Set<Long>): Map<Long, Long>

    /**
     * The other Budget Account each Sent Record sent as a linked transfer named, by the record's `id`, from the plan that
     * sent it (`sent_record.upload_plan_id`): the source O-6 reads as [UploadPlanGround.linkedTo], which the Review
     * Decision sheet uses too, so a send it says can be retried is one a plan sends again as it was sent (UC-004 A13).
     */
    suspend fun linkedSends(): Map<Long, Long>

    /**
     * The latest confirmed Upload Plan of Budget [budgetId] with what it wrote, read back (S-B-74), or null when there is
     * none or a later plan of the Budget was prepared since.
     */
    suspend fun latestConfirmed(budgetId: Long): UploadReadBack?

    /**
     * ADR-007 §8, in one transaction: every plan Awaiting Confirmation becomes Expired, every Sent Record Not Yet Known
     * becomes Unknown, and the mode becomes Normal with no plan named, also for a plan in restored data whose
     * `upload_plan_id` O-12 emptied; the plan the mode Uploading was for is named in the answer.
     */
    suspend fun restart(): UploadRestart
}
