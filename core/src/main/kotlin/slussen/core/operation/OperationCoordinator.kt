package slussen.core.operation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import slussen.core.port.CoordinatorMode
import slussen.core.port.CoordinatorStore
import slussen.core.port.StartedBy

/** The operations of this slice that need admission (ADR-007 §2). */
enum class OperationKind {
    /** Entering, changing or removing service credentials (UC-014). */
    ServiceCredentialChange,

    /** Reading the Budgets, choosing served Budgets and adding Bank Accounts (UC-013). */
    BudgetAndBankAccountChange,

    /** Confirming First Upload Matching (UC-008 A9). */
    FirstUploadMatchingConfirmation,

    /** Changing an Operator Setting (UC-010). */
    OperatorSettingChange,

    /** Changing a Bank Account or its Account Mapping (UC-009). */
    AccountMappingChange,

    /** A Fetch the Operator starts, of one Data Provider or of several (UC-001), with its Comparison (step 10). */
    Fetch,

    /** Reading the Budget App again and comparing (UC-003), or concluding a Comparison left pending (ADR-007 §3a). */
    Comparison,

    /** Importing a Transaction File for one Bank Account (UC-002), with its Comparison (step 9); admitted only in Normal. */
    FileImport,

    /** A Review Decision, its change or its clearing, and deferring an Unreadable Transaction (UC-004). */
    ReviewDecision,

    /** A Transfer Decision or its change, with the Funded By or Transfer Partner the Operator keeps from it (UC-005). */
    TransferDecision,

    /**
     * The read of the Budget App for a Journal Export (UC-011 step 3), admitted as a Comparison's read is (ADR-007 §2).
     * Only that read runs on the lane: the export notes the Decision Journal before it and writes the file after it,
     * with the lane free, so that no decision waits for them.
     */
    JournalExport,

    /**
     * Listing the Banks of a Data Provider, starting, answering, abandoning or revoking a Consent Request or Bank Consent
     * (UC-007): admitted only in Normal (ADR-007 §2). Each is one operation on the lane, holding it only for its own
     * requests and storage: never while the Operator is at the Bank's Strong Customer Authentication.
     */
    BankConsent,

    /**
     * Start Over (UC-010 A12): admitted only while nothing else runs or waits (ADR-007 §2); it ends each Bank Consent,
     * records that the next start deletes everything (ADR-002 §3 O-17) and holds the lane until its process ends.
     */
    StartOver,

    /**
     * Preparing an Upload Plan (UC-006 steps 1-2): admitted only in Normal and only when ADR-007 §3 allows it, with the
     * read of the plan's one Budget and its Comparison on the same lane operation, then O-6.
     */
    UploadPreparation,

    /**
     * Cancelling or leaving an Upload Plan, or its expiry (UC-006 A2, A4, BR-019; ADR-007 §5), and the restart of §8:
     * admitted only in Plan Open and for that plan only ([OperationCoordinator.runOnPlan]).
     */
    UploadPlanCommand,
}

/** Why the coordinator refused an operation (ADR-007 §2): a typed reason the screen shows. */
enum class OperationRefusal {
    /** An Upload Plan awaits confirmation (UC-006 BR-005). */
    UploadPlanAwaitingConfirmation,

    /** A confirmed Upload Plan is being written (UC-006 BR-005). */
    UploadBeingWritten,

    /**
     * ADR-007 §8: the start has not handled the stored mode, a plan the previous process left among it; until it has,
     * nothing is admitted.
     */
    StartNotFinished,
}

/** The result of asking the coordinator to run an operation; nothing is half started (ADR-007 §2). */
sealed interface OperationResult<out T> {
    data class Ran<T>(val value: T) : OperationResult<T>

    data class Refused(val reason: OperationRefusal) : OperationResult<Nothing>
}

/**
 * The result of asking the coordinator for a Scheduled Fetch (UC-001 A12, ADR-007 §2): it ran, it is deferred and
 * remembered until the mode is Normal again, or, asked after a pause ended, none was deferred.
 */
sealed interface ScheduledAdmission<out T> {
    data class Ran<T>(val value: T) : ScheduledAdmission<T>

    /** Deferred while an Upload Plan awaits confirmation or its Upload is written; `scheduled_fetch_deferred` is set. */
    data class Deferred(val reason: OperationRefusal) : ScheduledAdmission<Nothing>

    /** Asked when a pause ended, and no Scheduled Fetch is deferred: nothing runs. */
    data object NoneDeferred : ScheduledAdmission<Nothing>
}

/**
 * The result of asking the coordinator for an operation that runs only alone (Start Over, ADR-007 §2): it ran, it was
 * refused by the mode, or another operation held the lane, which it never waits for.
 */
sealed interface AloneAdmission<out T> {
    data class Ran<T>(val value: T) : AloneAdmission<T>

    data class Refused(val reason: OperationRefusal) : AloneAdmission<Nothing>

    /** Another operation held the lane, or waited for it: [running] is the one on the lane when asked, if any. */
    data class Busy(val running: RunningOperation?) : AloneAdmission<Nothing>
}

/**
 * The result of asking the coordinator for an operation on one Upload Plan (ADR-007 §2, "Confirm, cancel or leave"):
 * admitted only in Plan Open for that plan; refused while an Upload is written; [NotOpen] in Normal, where it does not
 * apply, and for any plan other than the open one.
 */
sealed interface PlanAdmission<out T> {
    data class Ran<T>(val value: T) : PlanAdmission<T>

    data class Refused(val reason: OperationRefusal) : PlanAdmission<Nothing>

    /** No Upload Plan awaits confirmation, or the one that does is another one. */
    data object NotOpen : PlanAdmission<Nothing>
}

/**
 * The operation that runs on the lane now, and what it works on, such as the Data Provider a Fetch reads ([subject],
 * null until the operation names it), and who started it ([startedBy]): the Operator, or the Fetch Schedule for a
 * Scheduled Fetch. ADR-007 §1: the screen shows what is running, so that an action waiting behind a Scheduled Fetch
 * says why (NFR-023).
 */
data class RunningOperation(val kind: OperationKind, val subject: String?, val startedBy: StartedBy = StartedBy.Operator)

/**
 * Held by a running operation. Every request gate of the operation asks [active] and refuses once the operation has
 * ended, so that no request leaves after its operation (ADR-001 §4.0).
 */
class OperationPermit internal constructor(
    val kind: OperationKind,
    private val working: (String) -> Unit = {},
    /** Who started the operation: the Operator, or the Fetch Schedule (ADR-007 §2); a write permit is never issued to the latter. */
    val startedBy: StartedBy = StartedBy.Operator,
) {
    @Volatile
    var active: Boolean = true
        internal set

    /** Names what the operation works on now, such as the Data Provider a Fetch reads, for the screens (ADR-007 §1). */
    fun workingOn(subject: String) {
        if (active) working(subject)
    }
}

/**
 * The only way to start an operation that reads a Source or the Budget App or writes to storage (ADR-007 §1). One
 * instance per app process, constructed only in `slussen.app.di` (Konsist K-16). Operations run on one exclusive lane.
 */
class OperationCoordinator(private val store: CoordinatorStore) {
    private val lane = Mutex()

    private val runningNow = MutableStateFlow<RunningOperation?>(null)

    /** The operation on the lane, or null while none runs (ADR-007 §1: the screen shows what is running). */
    val running: StateFlow<RunningOperation?> = runningNow.asStateFlow()

    private val endedCount = MutableStateFlow(0L)

    /**
     * How many operations have ended since the start, so that every screen shows the stored data again when one ends,
     * whichever screen started it (NFR-023); unlike [running], no ending is lost when two changes come quickly.
     */
    val ended: StateFlow<Long> = endedCount.asStateFlow()

    private companion object {
        /**
         * ADR-007 §2: the operations admitted while an Upload Plan awaits confirmation. Their storage operation raises
         * `state_version` (ADR-002 §3), so that the plan prepared before the decision is never written unchanged; its
         * replacement by a newly prepared plan (§5, UC-004 A8) comes with the Uploads.
         */
        val ADMITTED_WHILE_A_PLAN_IS_OPEN = setOf(OperationKind.ReviewDecision, OperationKind.TransferDecision)
    }

    /** ADR-007 §5: what replaces the open Upload Plan after a decision admitted in Plan Open, on the same lane operation. */
    @Volatile
    private var planReplacement: (suspend () -> Unit)? = null

    /**
     * Set once by `slussen.core.upload` (UC-006 A3, UC-004 A8): after a Review Decision or Transfer Decision admitted while
     * an Upload Plan awaits confirmation has stored its change and its conclusions, [replace] runs before the lane is
     * left, so that the decision and the new plan are one exclusive step.
     */
    internal fun replacesOpenPlanWith(replace: suspend () -> Unit) {
        planReplacement = replace
    }

    /** ADR-007 §5: what expires the open Upload Plan once it is due, on the lane; true when it did. */
    @Volatile
    private var duePlanExpiry: (suspend () -> Boolean)? = null

    /**
     * Set once by `slussen.core.upload` (UC-006 A4): before an operation is refused because a plan awaits confirmation,
     * [expire] runs on the lane and expires that plan when its expiry has passed, so that a timer that never fired leaves
     * no plan open past its expiry.
     */
    internal fun expiresDuePlanWith(expire: suspend () -> Boolean) {
        duePlanExpiry = expire
    }

    /** ADR-007 §8: set once the start has handled the stored mode ([runAtStart]); until then nothing is admitted. */
    @Volatile
    private var started = false

    /** The stored mode, held on the lane, after a due open plan is expired (UC-006 A4). */
    private suspend fun modeNow(): CoordinatorMode {
        val mode = store.mode()
        if (mode != CoordinatorMode.PlanOpen) return mode
        // UC-006 BR-003: An Upload Plan expires when the Upload Plan lifetime has passed after it was prepared; a plan past it holds back no operation.
        return if (duePlanExpiry?.invoke() == true) store.mode() else mode
    }

    suspend fun <T> run(
        kind: OperationKind,
        startedBy: StartedBy,
        block: suspend (OperationPermit) -> T,
    ): OperationResult<T> = lane.withLock {
        if (!started) return OperationResult.Refused(OperationRefusal.StartNotFinished)
        // UC-006 BR-005: While an Upload Plan awaits confirmation or an Upload is written, credential changes, choosing Budgets, adding or changing Bank Accounts, changing Operator Settings, a Fetch the Operator starts and confirming First Upload Matching are unavailable.
        val planOpen = when (modeNow()) {
            // ADR-007 §2: a Review Decision and a Transfer Decision are admitted while an Upload Plan awaits confirmation; every other operation is refused, a second preparation and a plan command among them (runOnPlan).
            CoordinatorMode.PlanOpen -> if (kind !in ADMITTED_WHILE_A_PLAN_IS_OPEN) return OperationResult.Refused(OperationRefusal.UploadPlanAwaitingConfirmation) else true
            CoordinatorMode.Uploading -> return OperationResult.Refused(OperationRefusal.UploadBeingWritten)
            CoordinatorMode.Normal -> false
        }
        // ADR-007 §3: origin Schedule is admitted only as a Scheduled Fetch (runScheduledFetch); it never prepares an Upload Plan.
        check(startedBy == StartedBy.Operator) { "Only the Operator starts the operations of $kind (ADR-007 §2)." }
        // ADR-007 §2: a command on one plan is not applicable in Normal; it runs only through runOnPlan.
        check(kind != OperationKind.UploadPlanCommand) { "A command on an Upload Plan runs through runOnPlan (ADR-007 §2)." }
        OperationResult.Ran(
            onLane(kind, StartedBy.Operator) { permit ->
                block(permit).also {
                    // UC-006 BR-005: While the plan awaits confirmation, a changed Review Decision or Transfer Decision replaces the plan with a new one, in one exclusive step (A3, ADR-007 §5).
                    if (planOpen) planReplacement?.invoke()
                }
            },
        )
    }

    /**
     * An operation on the Upload Plan [planId] (ADR-007 §2: confirm, cancel or leave): admitted only while the mode is Plan
     * Open for that plan; refused while an Upload is written (no second confirmation); not applicable in Normal.
     */
    /**
     * ADR-002 §8 step 4 (S-B-110): runs [block] once no Upload is being written, holding the lane, so that none starts
     * while it runs. An Upload holds the lane from the commit of O-7 to O-9 (ADR-007 §6), so waiting for the lane is
     * waiting for its end; [block] is what ends the process after damage to a part that holds no Decision-Critical Data.
     */
    suspend fun whenNoUploadIsWritten(block: suspend () -> Unit) {
        lane.withLock { block() }
    }

    suspend fun <T> runOnPlan(planId: Long, block: suspend (OperationPermit) -> T): PlanAdmission<T> = lane.withLock {
        if (!started) return PlanAdmission.Refused(OperationRefusal.StartNotFinished)
        // UC-006 BR-005: While the plan awaits confirmation, only confirming, cancelling and changing Review Decisions or Transfer Decisions are allowed.
        when (store.mode()) {
            CoordinatorMode.Normal -> return PlanAdmission.NotOpen
            CoordinatorMode.Uploading -> return PlanAdmission.Refused(OperationRefusal.UploadBeingWritten)
            CoordinatorMode.PlanOpen -> if (store.openPlanId() != planId) return PlanAdmission.NotOpen
        }
        PlanAdmission.Ran(onLane(OperationKind.UploadPlanCommand, StartedBy.Operator, block))
    }

    /**
     * ADR-007 §7: the write permit of the confirmed plan [planId], issued only to the plan command the Operator started that
     * holds the lane ([permit]), and only while the stored mode is Uploading for that plan, that is from the commit of O-7
     * on; null otherwise, so that a Scheduled Fetch, a facade or any other path gets none.
     */
    suspend fun writePermit(planId: Long, permit: OperationPermit): WritePermit? {
        // UC-006 BR-001: Slussen writes to the Budget App only after the Operator confirms an Upload Plan; nothing is uploaded automatically or on a schedule.
        if (!started || !permit.active || permit.kind != OperationKind.UploadPlanCommand || permit.startedBy != StartedBy.Operator) return null
        if (store.mode() != CoordinatorMode.Uploading || store.openPlanId() != planId) return null
        return WritePermit(planId, permit, store)
    }

    /**
     * ADR-007 §8: the handling of `coordinator_state` at a start, after the start sequence and before any other
     * operation is admitted, whatever the stored mode: it takes the lane without asking the mode, since it is what
     * returns the mode to Normal.
     */
    suspend fun <T> runAtStart(block: suspend (OperationPermit) -> T): T = lane.withLock {
        onLane(OperationKind.UploadPlanCommand, StartedBy.Operator, block).also { started = true }
    }

    /**
     * An operation that runs only alone, Start Over (UC-010 A12, ADR-007 §2): it takes the lane without waiting, so it is
     * [AloneAdmission.Busy] while another operation holds the lane or waits for it, and refused unless the mode is Normal.
     * While [block] runs every other operation waits for the lane.
     */
    suspend fun <T> runAlone(kind: OperationKind, block: suspend (OperationPermit) -> T): AloneAdmission<T> {
        // ADR-007 §2: Start Over is admitted only while no other operation runs or waits; it never waits for the lane.
        if (!lane.tryLock()) return AloneAdmission.Busy(runningNow.value)
        try {
            if (!started) return AloneAdmission.Refused(OperationRefusal.StartNotFinished)
            when (modeNow()) {
                CoordinatorMode.PlanOpen -> return AloneAdmission.Refused(OperationRefusal.UploadPlanAwaitingConfirmation)
                CoordinatorMode.Uploading -> return AloneAdmission.Refused(OperationRefusal.UploadBeingWritten)
                CoordinatorMode.Normal -> Unit
            }
            return AloneAdmission.Ran(onLane(kind, StartedBy.Operator, block))
        } finally {
            lane.unlock()
        }
    }

    /**
     * A Scheduled Fetch (UC-001 A12, ADR-007 §2), origin Schedule: admitted in Normal, where it first records its start,
     * which clears a stored deferral; deferred while an Upload Plan awaits confirmation or its Upload is written, by
     * setting `scheduled_fetch_deferred`, with nothing contacted. One that finds the lane busy waits for it (§1).
     */
    suspend fun <T> runScheduledFetch(block: suspend (OperationPermit) -> T): ScheduledAdmission<T> = lane.withLock {
        if (!started) {
            // ADR-007 §8: before the start has handled the stored mode, a Scheduled Fetch is remembered, not run.
            store.deferScheduledFetch()
            return ScheduledAdmission.Deferred(OperationRefusal.StartNotFinished)
        }
        // UC-001 BR-013: A Scheduled Fetch that falls due while an Upload Plan awaits confirmation or its Upload is being written starts when that pause ends, as one Scheduled Fetch however many fell due meanwhile.
        when (modeNow()) {
            CoordinatorMode.PlanOpen -> {
                store.deferScheduledFetch()
                return ScheduledAdmission.Deferred(OperationRefusal.UploadPlanAwaitingConfirmation)
            }
            CoordinatorMode.Uploading -> {
                store.deferScheduledFetch()
                return ScheduledAdmission.Deferred(OperationRefusal.UploadBeingWritten)
            }
            CoordinatorMode.Normal -> Unit
        }
        // UC-001 BR-013: The deferral is cleared in the storage transaction that records the start of a Scheduled Fetch.
        store.recordScheduledFetchStart()
        ScheduledAdmission.Ran(onLane(OperationKind.Fetch, StartedBy.Schedule, block))
    }

    /**
     * The deferred Scheduled Fetch, started once when the mode has returned to Normal in this running process (ADR-007
     * §2): the operation that ends the pause calls for it once it has left the lane. Nothing runs when none is deferred,
     * or when it was started already ([ScheduledAdmission.NoneDeferred]); it stays deferred while the mode is not Normal.
     * A start of Slussen never calls this (UC-008 BR-001, ADR-007 §8).
     */
    suspend fun <T> runDeferredScheduledFetch(block: suspend (OperationPermit) -> T): ScheduledAdmission<T> = lane.withLock {
        if (!started) return ScheduledAdmission.Deferred(OperationRefusal.StartNotFinished)
        if (!store.scheduledFetchDeferred()) return ScheduledAdmission.NoneDeferred
        when (modeNow()) {
            CoordinatorMode.PlanOpen -> return ScheduledAdmission.Deferred(OperationRefusal.UploadPlanAwaitingConfirmation)
            CoordinatorMode.Uploading -> return ScheduledAdmission.Deferred(OperationRefusal.UploadBeingWritten)
            CoordinatorMode.Normal -> Unit
        }
        // UC-001 BR-013: The deferral is cleared in the storage transaction that records the start of a Scheduled Fetch, so that an ended process neither loses it nor runs it twice.
        if (!store.recordScheduledFetchStart()) return ScheduledAdmission.NoneDeferred
        ScheduledAdmission.Ran(onLane(OperationKind.Fetch, StartedBy.Schedule, block))
    }

    /**
     * Runs [block] holding the lane: shown as running, with who started it ([startedBy]), with its permit ended and the
     * ending counted afterwards.
     */
    private suspend fun <T> onLane(kind: OperationKind, startedBy: StartedBy, block: suspend (OperationPermit) -> T): T {
        // ADR-007 §1: the operation on the lane is shown, with what it works on and who started it, until it ends.
        runningNow.value = RunningOperation(kind, subject = null, startedBy)
        val permit = OperationPermit(kind, { subject -> runningNow.value = RunningOperation(kind, subject, startedBy) }, startedBy)
        try {
            return block(permit)
        } finally {
            permit.active = false
            runningNow.value = null
            endedCount.value = endedCount.value + 1
        }
    }
}

/**
 * The right to write to the Budget App for one confirmed Upload Plan (ADR-007 §7), issued by [OperationCoordinator.writePermit]
 * only in mode Uploading for [planId], to the plan command that holds the lane. It holds from the commit of O-7 until it is
 * [revoke]d right before O-9 or its operation ends; while it holds, the stored mode must still be Uploading for this plan.
 */
class WritePermit internal constructor(
    val planId: Long,
    /** The operation that holds the lane for this Upload; its gate ends every request once it ends (ADR-001 §4.0). */
    val operation: OperationPermit,
    private val store: CoordinatorStore,
) {
    @Volatile
    private var revoked = false

    /** ADR-007 §7: the permit ends right before O-9 records the end of the Upload. */
    fun revoke() {
        revoked = true
    }

    /** Whether a write of this plan may be sent now: not revoked, its operation running, the stored mode Uploading for [planId]. */
    suspend fun holds(): Boolean =
        !revoked && operation.active && operation.kind == OperationKind.UploadPlanCommand && operation.startedBy == StartedBy.Operator &&
            store.mode() == CoordinatorMode.Uploading && store.openPlanId() == planId
}
