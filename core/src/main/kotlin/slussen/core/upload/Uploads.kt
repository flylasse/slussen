package slussen.core.upload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slussen.core.comparison.BudgetAppMatches
import slussen.core.comparison.Comparison
import slussen.core.comparison.OneBudgetRead
import slussen.core.comparison.SentRecords
import slussen.core.comparison.UnchangedCheck
import slussen.core.comparison.UnknownSendCount
import slussen.core.credential.ServiceCredentials
import slussen.core.firstupload.FirstUploadMatching
import slussen.core.journal.DecisionJournal
import slussen.core.operation.OperationCoordinator
import slussen.core.operation.OperationKind
import slussen.core.operation.OperationPermit
import slussen.core.operation.OperationRefusal
import slussen.core.operation.OperationResult
import slussen.core.operation.PlanAdmission
import slussen.core.plugin.RegisteredPlugins
import slussen.core.port.BudgetAppCopyStore
import slussen.core.port.ConnectionStore
import slussen.core.port.JournalEventKind
import slussen.core.port.OperatorSettingsStore
import slussen.core.port.PlanExpired
import slussen.core.port.PlanStored
import slussen.core.port.SentRecordOutcome
import slussen.core.port.ServiceKey
import slussen.core.port.StartedBy
import slussen.core.port.StoredBudget
import slussen.core.port.StoredSentRecord
import slussen.core.port.StoredUploadPlan
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadPlanState
import slussen.core.port.UploadReadBack
import slussen.core.port.UploadRestart
import slussen.core.port.UploadStore
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.budgetapp.BudgetAppWriter
import slussen.pluginapi.request.FailureKind
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** What an Upload Plan covers (UC-006 BR-002): one Budget, or one Bank Account of a Budget. */
sealed interface UploadScope {
    data class WholeBudget(val budgetId: Long) : UploadScope

    /** One Bank Account, in the Budget its Account Mapping names. */
    data class OneBankAccount(val bankAccountId: Long) : UploadScope
}

/** Why no Upload Plan was prepared (ADR-007 §2, §3; UC-006 A13 to A15): a typed reason the screen shows. */
sealed interface PreparationRefusal {
    /** UC-006 BR-001: a Scheduled Fetch, or anything but the Operator, never prepares an Upload Plan. */
    data object NotByTheOperator : PreparationRefusal

    /** ADR-001 §4.2.4, ADR-008 §6: the Budget App's part failed the composition checks; every Upload is refused. */
    data class BudgetAppPartUnfit(val problems: List<CompositionProblem>) : PreparationRefusal

    /** BR-005: an Upload Plan awaits confirmation (one plan at a time) or an Upload is written. */
    data class Paused(val reason: OperationRefusal) : PreparationRefusal

    /** A13 (BR-017): a First Upload Matching is open, or whether one is could not be read. */
    data object FirstUploadMatchingOpen : PreparationRefusal

    /** ADR-007 §3: a Consent Request is unanswered and within its lifetime (UC-007 A10 abandons it). */
    data object ConsentRequestUnanswered : PreparationRefusal

    /** ADR-007 §3a: a Comparison's read is stored and its conclusions could not be stored yet. */
    data object ComparisonPending : PreparationRefusal

    /** A14: the Budget owes a read of its read period (UC-003 BR-016). */
    data object PeriodReadOwed : PreparationRefusal

    /** Something the preparation reads from storage could not be read; nothing was prepared (NFR-023). */
    data object StoredDataUnreadable : PreparationRefusal

    /** The Budget is not stored, or the Bank Account has no Account Mapping (UC-009 A11). */
    data object NoSuchScope : PreparationRefusal

    /** The Budget is not one Slussen serves (UC-013). */
    data object BudgetNotServed : PreparationRefusal

    /** A15: the read of the Budget failed ([kind], null when the read was not sent or the Budget is not listed). */
    data class BudgetAppNotRead(val kind: FailureKind?) : PreparationRefusal

    /** A15: the Budget App refused Slussen's credentials (UC-014 BR-005). */
    data object CredentialsRefused : PreparationRefusal

    /** UC-014 BR-005: no credentials of the Budget App are entered. */
    data object CredentialsMissing : PreparationRefusal
}

/** What a request for an Upload Plan came to (UC-006 steps 1 to 3). */
sealed interface Preparation {
    /** Step 3: the plan, which awaits confirmation, with its items in their order. */
    data class Prepared(val plan: StoredUploadPlan, val items: List<UploadPlanItem>) : Preparation

    /** A1: nothing to upload; no plan exists. */
    data object NothingToUpload : Preparation

    data class Refused(val reason: PreparationRefusal) : Preparation
}

/** What a cancel, a leave or an expiry of a plan came to (UC-006 A2, A4, BR-019; ADR-007 §5). */
sealed interface PlanEnd {
    /** The plan is [state] (Cancelled or Expired) and the pause ended. */
    data class Ended(val state: UploadPlanState) : PlanEnd

    /** The plan has not reached its expiry: it still awaits confirmation. */
    data object NotDue : PlanEnd

    /** No plan awaits confirmation, or another one does: nothing changed. */
    data object NotOpen : PlanEnd

    /** An Upload is being written: nothing changed (no second confirmation). */
    data class Refused(val reason: OperationRefusal) : PlanEnd

    /** The end could not be stored; the plan awaits confirmation still, and its expiry or a confirmation's checks follow. */
    data object NotStored : PlanEnd
}

/** Why a confirmed plan wrote nothing (UC-006 A5 to A7; ADR-007 §6 steps 1 to 6). */
sealed interface NotWrittenReason {
    /** A5: the plan reached its expiry before the transition to writing; it is Expired. */
    data object Expired : NotWrittenReason

    /** A5: the Bank Transactions, the decisions or the configuration, or the Budget App, changed since it was prepared; it is Changed Before Writing. */
    data object ChangedBeforeWriting : NotWrittenReason

    /** A6: the Budget App could not be read for the check ([kind], null when the read was not sent). */
    data class BudgetAppNotRead(val kind: FailureKind?) : NotWrittenReason

    /** A6: the Budget App refused Slussen's credentials (UC-014 BR-005). */
    data object CredentialsRefused : NotWrittenReason

    /** UC-014 BR-005: no credentials of the Budget App are entered. */
    data object CredentialsMissing : NotWrittenReason

    /** A7: the Sent Record could not be stored completely; nothing was sent. */
    data object SentRecordNotStored : NotWrittenReason

    /** What the check reads from storage could not be read; nothing was sent (NFR-023). */
    data object StoredDataUnreadable : NotWrittenReason

    /** The process's work was cancelled before the Sent Records were stored, so nothing was sent; the plan is Cancelled. */
    data object Cancelled : NotWrittenReason
}

/** What the Operator's confirmation of a plan came to (UC-006 steps 4 to 13). */
sealed interface Confirmation {
    /**
     * Steps 6 to 12 ran: what each transaction-send item came to ([items]), each clearing the plan states ([clearings]),
     * why the sending stopped early ([stopped], null when it did not), whether the Comparison after it read the Budget
     * ([compared]; false is A12) and whether its end was stored ([finished]).
     */
    data class Written(
        val plan: StoredUploadPlan,
        val items: List<ItemWritten>,
        val clearings: List<ClearingDone>,
        val stopped: UploadStop?,
        val compared: Boolean,
        val finished: Boolean,
    ) : Confirmation

    /** A5 to A7: nothing was written, the plan is discarded and the pause ended. */
    data class NotWritten(val reason: NotWrittenReason) : Confirmation

    /** No plan awaits confirmation, or another one does: a second confirmation, or a plan that ended (ADR-007 §6 step 1). */
    data object NotOpen : Confirmation

    /** An Upload is being written, or the start has not finished: nothing changed. */
    data class Refused(val reason: OperationRefusal) : Confirmation
}

/** What the outcome read back says of one transaction-send item of the latest confirmed plan (UC-006 step 13, BR-019, S-B-74). */
enum class ReadBackOutcome {
    Written,
    AlreadyPresent,

    /** Not written: the Budget App refused it; its reason was shown only by the process that received it. */
    Rejected,

    /** Not confirmed: whether it reached the Budget App is not known. */
    Unknown,

    /** Still being written (Not Yet Known). */
    BeingWritten,

    /** It was in no request (S-B-85, S-B-129): a new send, whose Sent Record was deleted, or a retry of a Rejected one; it is eligible again. */
    NotSent,

    /** A retry that was in no request (S-B-129): its earlier send is still Outcome Unknown. */
    NotSentStillUnknown,

    /** A retry that was in no request (S-B-129): its earlier send was settled since by what the Budget App holds. */
    NotSentFoundSince,

    /** A13: the Operator settled it since. */
    SettledByTheOperator,

    /** A later Upload Plan sent it again. */
    SentAgainLater,
}

/** The outcome of the latest confirmed plan of a Budget, read back from what is stored (UC-006 step 13, BR-019). */
data class UploadOutcome(
    val plan: StoredUploadPlan,
    val items: List<Pair<UploadPlanItem, ReadBackOutcome>>,
    /** Each clearing the plan states, and what is stored of it. */
    val clearings: List<Pair<UploadPlanItem, ClearingResult>>,
    /**
     * When the plan was confirmed: the `sent_at` O-7 stored on its Sent Records (ADR-007 §6 step 6); null for a plan of
     * clearings alone, which stores none.
     */
    val confirmedAt: Instant? = null,
)

/**
 * Upload to the Budget App (UC-006), `:core` `upload` (ADR-001 §7), as far as phase C5a builds it: the preparation of
 * an Upload Plan after the conditions of ADR-007 §3 and the read of the plan's one Budget (steps 1 to 3, A1, A13 to A15),
 * O-6's write set by the retry table of §4, the plan replaced when a decision changes while it awaits confirmation (A3,
 * §5), cancelled, left or expired (A2, A4, BR-019), the restart of §8, and the deferred Scheduled Fetch started when a
 * pause ends (UC-001 BR-013); and, phase C5b, the confirmation (steps 4 to 13, A5 to A12; ADR-007 §6): the checks
 * before writing, O-7, the write permit and the admitted writer, the writing per Budget Account with each outcome stored
 * at once (O-8), the clearing (O-14), the Comparison after, O-9, and the outcome read back (BR-019).
 */
class Uploads(
    private val plugins: RegisteredPlugins,
    private val connections: ConnectionStore,
    private val copies: BudgetAppCopyStore,
    private val uploads: UploadStore,
    private val comparison: Comparison,
    private val coordinator: OperationCoordinator,
    private val settings: OperatorSettingsStore,
    private val journal: DecisionJournal,
    private val clock: Clock,
    private val firstUploadMatching: FirstUploadMatching,
    /** ADR-007 §3: whether a Consent Request is unanswered and within its lifetime (`BankConsents.holdsBackUploadPlan`). */
    private val consentRequestWaiting: suspend () -> Boolean,
    /** UC-004 A13, G-45: the Budget Accounts the Budget App's latest list lacked, known only to this process. */
    private val notListed: () -> Set<Long>,
    /** The process's scope, which outlives every screen: the expiry timer and the deferred Scheduled Fetch run in it. */
    private val processScope: CoroutineScope,
    /** UC-001 BR-013: the deferred Scheduled Fetch (`FetchTransactions.scheduledFetchAfterPause`). */
    private val afterPause: suspend () -> Unit,
    /** The request context of the Budget App's calls, its credentials, and their refusal (UC-014 BR-005). */
    private val credentials: ServiceCredentials,
    /** The Budget App part's writer, handed by `slussen.app.di` and wrapped at once (ADR-001 §5, ADR-007 §7). */
    writer: BudgetAppWriter,
) {
    /** ADR-007 §7: the raw writer, wrapped at once; nothing else here holds it. */
    private val admitted = AdmittedBudgetAppWriter(writer, uploads, connections)

    init {
        // UC-006 BR-005: A changed decision replaces the open plan: the coordinator calls for the new plan within the decision's own lane operation (A3, ADR-007 §5).
        coordinator.replacesOpenPlanWith(::replaceOpenPlan)
        coordinator.expiresDuePlanWith(::expireDueOnLane)
    }

    // UC-006 BR-001: Slussen writes to the Budget App only after the Operator confirms an Upload Plan; a Scheduled Fetch never prepares one.
    /**
     * Step 1-3: the Operator asks to upload [scope]. Admitted only in Normal and when ADR-007 §3 allows it; then the
     * plan's Budget is read and compared and O-6 prepares the plan, recorded in the Decision Journal, which pauses other
     * work until it is confirmed, cancelled, left or expired.
     */
    suspend fun prepare(scope: UploadScope, startedBy: StartedBy = StartedBy.Operator): Preparation {
        if (startedBy != StartedBy.Operator) return Preparation.Refused(PreparationRefusal.NotByTheOperator)
        // ADR-001 §4.2.4: A Budget App part that failed the composition checks has every Upload refused.
        val problems = BudgetAppCompositionCheck.problems(plugins.budgetApp.profile)
        if (problems.isNotEmpty()) return Preparation.Refused(PreparationRefusal.BudgetAppPartUnfit(problems))
        val result = coordinator.run(OperationKind.UploadPreparation, StartedBy.Operator) { permit -> prepareOnLane(scope, permit) }
        return when (result) {
            is OperationResult.Ran -> result.value
            // UC-006 BR-005: At most one Upload Plan awaits confirmation at a time.
            is OperationResult.Refused -> Preparation.Refused(PreparationRefusal.Paused(result.reason))
        }
    }

    private suspend fun prepareOnLane(scope: UploadScope, permit: OperationPermit): Preparation {
        val budget = when (val admitted = admitted(scope)) {
            is Admitted.Yes -> admitted.budget
            is Admitted.No -> return Preparation.Refused(admitted.reason)
        }
        permit.workingOn(budget.name)
        // UC-006 BR-018: The plan is decided when it is prepared, from what the Budget App holds now: Slussen first reads the Budget and compares its Bank Transactions, for that Budget only (step 2).
        val read = try {
            comparison.compareBudget(permit, budget)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // NFR-023: what the read and its Comparison need from storage could not be read or written; no plan.
            return Preparation.Refused(PreparationRefusal.StoredDataUnreadable)
        }
        when (read) {
            is OneBudgetRead.Read -> Unit
            // A15: no plan, nothing written, the previous statuses kept.
            is OneBudgetRead.NotRead -> return Preparation.Refused(PreparationRefusal.BudgetAppNotRead(read.outcome.kind))
            OneBudgetRead.CredentialsRefused -> return Preparation.Refused(PreparationRefusal.CredentialsRefused)
            OneBudgetRead.CredentialsMissing -> return Preparation.Refused(PreparationRefusal.CredentialsMissing)
        }
        val bankAccountId = (scope as? UploadScope.OneBankAccount)?.bankAccountId
        return when (val stored = store(budget, bankAccountId, replacing = null) ?: return Preparation.Refused(PreparationRefusal.StoredDataUnreadable)) {
            is PlanStored.Prepared -> {
                // UC-006 BR-003: The plan's expiry is watched from the moment it is stored, whatever follows.
                watchExpiry(stored.plan)
                shown(stored.plan, budget)
            }
            // A1: The scope holds no Eligible Transaction and no Transfer Counterpart to be marked Cleared.
            PlanStored.NothingToPlan -> Preparation.NothingToUpload
            PlanStored.NotAdmitted -> Preparation.Refused(PreparationRefusal.Paused(OperationRefusal.UploadPlanAwaitingConfirmation))
        }
    }

    /**
     * The plan O-6 stored, recorded and read back with its items; when they cannot be read, nothing is shown and the plan
     * is Cancelled on this lane operation, so that no plan the Operator cannot see holds the pause (NFR-023).
     */
    private suspend fun shown(plan: StoredUploadPlan, budget: StoredBudget): Preparation = try {
        recordPrepared(plan, budget, replaced = false)
        Preparation.Prepared(plan, uploads.itemsOf(plan.id))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        val ended = try {
            uploads.endPlan(plan.id, UploadPlanState.Cancelled)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (again: Exception) {
            // Its timer expires it.
            false
        }
        if (ended) {
            journal.record(JournalEventKind.UploadPlan, "Upload Plan cancelled: it could not be read back to be shown; nothing was written")
            pauseEnded()
        }
        Preparation.Refused(PreparationRefusal.StoredDataUnreadable)
    }

    private sealed interface Admitted {
        data class Yes(val budget: StoredBudget) : Admitted

        data class No(val reason: PreparationRefusal) : Admitted
    }

    /** ADR-007 §3, in its order, before the Budget App is read: each condition that refuses a preparation. */
    private suspend fun admitted(scope: UploadScope): Admitted {
        // UC-006 BR-017: While a First Upload Matching is open, Slussen prepares no Upload Plan; a read that fails counts as open.
        val matchingOpen = try {
            firstUploadMatching.uploadsWait()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            true
        }
        if (matchingOpen) return Admitted.No(PreparationRefusal.FirstUploadMatchingOpen)
        return try {
            // ADR-007 §3: no Upload Plan is prepared while a Consent Request is unanswered and within its lifetime.
            if (consentRequestWaiting()) return Admitted.No(PreparationRefusal.ConsentRequestUnanswered)
            val budget = budgetOf(scope) ?: return Admitted.No(PreparationRefusal.NoSuchScope)
            if (!budget.served) return Admitted.No(PreparationRefusal.BudgetNotServed)
            // ADR-007 §3a: A Comparison found pending is concluded from stored data; while it cannot be, no Upload Plan is prepared.
            if (!comparison.noComparisonPending()) return Admitted.No(PreparationRefusal.ComparisonPending)
            // UC-003 BR-016: Until the read of its read period, no Upload Plan is prepared for the Budget and the Budget App is not read for one (UC-006 A14).
            if (copies.periodReadOwed(budget.id)) return Admitted.No(PreparationRefusal.PeriodReadOwed)
            Admitted.Yes(budget)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Admitted.No(PreparationRefusal.StoredDataUnreadable)
        }
    }

    /** The Budget of [scope]: the one named, or the one the Bank Account's Account Mapping lies in. */
    private suspend fun budgetOf(scope: UploadScope): StoredBudget? {
        val budgets = connections.budgets()
        return when (scope) {
            is UploadScope.WholeBudget -> budgets.firstOrNull { it.id == scope.budgetId }
            is UploadScope.OneBankAccount -> {
                val mappedTo = connections.bankAccounts().firstOrNull { it.id == scope.bankAccountId }?.mapping?.budgetAccountId ?: return null
                budgets.firstOrNull { budget -> budget.budgetAccounts.any { it.id == mappedTo } }
            }
        }
    }

    // UC-008 BR-003: A Bank Transaction that is Outcome Unknown is counted in the Budget of its Sent Record's Budget Account.
    /**
     * The Outcome Unknown Bank Transactions of every stored Budget as the counts of UC-008 BR-003 and the New Transaction
     * Notification (UC-001 BR-014) take them, by the same answer the Upload Plan gives ([SentRecords.unknownSendCounts]),
     * from stored data only; read by the import status ([ImportStatus]).
     */
    suspend fun unknownSendCounts(): List<UnknownSendCount> {
        val budgets = connections.budgets()
        if (budgets.isEmpty()) return emptyList()
        val profile = plugins.budgetApp.profile
        return SentRecords.unknownSendCounts(
            comparison.storedDataOf(budgets.map { it.id }.toSet()),
            profile.refusesReusedImportIdentifier,
            notListed(),
            profile.supportsLinkedTransfers,
            uploads.linkedSends(),
        )
    }

    /** O-6 of [budget] with the terms of now; null when what it reads could not be read. */
    private suspend fun store(budget: StoredBudget, bankAccountId: Long?, replacing: Long?): PlanStored? = try {
        val current = settings.current()
        // UC-006 BR-018: Which transactions an Upload Plan holds is decided once, when the plan is prepared, from the current date at that moment.
        val terms = PlanTerms(
            budgetId = budget.id,
            bankAccountId = bankAccountId,
            profile = plugins.budgetApp.profile,
            uploadAsCleared = current.uploadAsCleared,
            uploadPlanMinutes = current.uploadPlanMinutes,
            preparedAt = clock.instant(),
            notListed = notListed(),
        )
        uploads.preparePlan(budget.id, replacing) { ground -> UploadPlanRules.plan(ground, terms) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        null
    }

    // UC-011 BR-001: The Upload Plan is recorded in the Decision Journal, in Slussen's own words, never a payee or memo.
    private suspend fun recordPrepared(plan: StoredUploadPlan, budget: StoredBudget, replaced: Boolean) {
        val items = try {
            uploads.itemsOf(plan.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            emptyList()
        }
        val resends = items.count { it.reusedSentRecordId != null }
        val bankAccount = try {
            plan.bankAccountId?.let { id -> connections.bankAccounts().firstOrNull { it.id == id }?.name ?: "of this plan" }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            plan.bankAccountId?.let { "of this plan" }
        }
        val cleared = items.firstOrNull { it.kind != UploadWriteKind.ClearCounterpart }?.cleared
        journal.record(
            JournalEventKind.UploadPlan,
            (if (replaced) "Upload Plan prepared again after a changed decision" else "Upload Plan prepared") +
                " for the Budget ${budget.name}" + (bankAccount?.let { ", the Bank Account $it only" } ?: "") +
                ": ${plan.newCount} to create (${resends} of them sent again), ${plan.matchCount} to send as a match for a Typed Entry, " +
                "${plan.counterpartCount} Transfer Counterparts to mark Cleared" +
                (cleared?.let { if (it) "; the transactions arrive Cleared" else "; the transactions arrive uncleared" } ?: "") +
                "; it expires at ${plan.expiresAt}",
        )
    }

    /**
     * UC-006 A3, UC-004 A8 (ADR-007 §5): within the lane operation of a decision admitted while a plan awaits
     * confirmation, after its storage and its conclusions: the open plan is replaced by one prepared from stored data,
     * without a read, with a new expiry and the cursor the old one captured; the old one becomes Cancelled. When no plan
     * can be prepared now, or the scope holds nothing any more, the old plan is Cancelled and the pause ends.
     */
    private suspend fun replaceOpenPlan() {
        val open = try {
            uploads.openPlan()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            null
        } ?: return
        val budget = try {
            connections.budgets().firstOrNull { it.id == open.budgetId }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            null
        }
        // ADR-007 §5: the new plan is prepared only after the conclusions the decision owes are committed (§3a).
        val noneLeftPending = try {
            comparison.noComparisonPending()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            false
        }
        val replaced = if (budget != null && noneLeftPending) store(budget, open.bankAccountId, replacing = open.id) else null
        when (replaced) {
            is PlanStored.Prepared -> {
                // UC-006 BR-003: The replacing plan's expiry is watched from the moment it is stored.
                watchExpiry(replaced.plan)
                try {
                    recordPrepared(replaced.plan, budget!!, replaced = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // The decision is stored and the plan prepared; the screen reads the plan from what is stored.
                }
            }
            PlanStored.NothingToPlan -> {
                journal.record(JournalEventKind.UploadPlan, "Upload Plan cancelled: after the changed decision nothing is left to upload")
                pauseEnded()
            }
            PlanStored.NotAdmitted, null -> {
                // Assumed (most conservative): a plan that cannot be prepared again is cancelled, never left open on stale decisions.
                val ended = try {
                    uploads.endPlan(open.id, UploadPlanState.Cancelled)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    false
                }
                if (ended) {
                    journal.record(JournalEventKind.UploadPlan, "Upload Plan cancelled: it could not be prepared again after the changed decision")
                    pauseEnded()
                }
            }
        }
    }

    // UC-006 BR-019: Leaving the Upload Plan without confirming discards it as on cancelling (A2): nothing is written and the pause ends.
    /** A2: the Operator cancels plan [planId]: it becomes Cancelled and the mode Normal; the pause ends. */
    suspend fun cancel(planId: Long): PlanEnd = end(planId, UploadPlanState.Cancelled, "cancelled by the Operator")

    /** BR-019: the Operator leaves the plan's screen before confirming: the same command as [cancel]. */
    suspend fun leave(planId: Long): PlanEnd = end(planId, UploadPlanState.Cancelled, "cancelled: the Operator left it")

    // UC-006 BR-003: An Upload Plan expires when the Upload Plan lifetime has passed after it was prepared.
    /** A4: plan [planId] reached its expiry: it becomes Expired and the mode Normal; [PlanEnd.NotDue] before its expiry. */
    suspend fun expireIfDue(planId: Long): PlanEnd = end(planId, UploadPlanState.Expired, "expired before its confirmation") { plan ->
        clock.instant().isBefore(plan.expiresAt)
    }

    private suspend fun end(planId: Long, to: UploadPlanState, why: String, notDue: (StoredUploadPlan) -> Boolean = { false }): PlanEnd {
        val result = coordinator.runOnPlan(planId) {
            try {
                val plan = uploads.plan(planId) ?: return@runOnPlan PlanEnd.NotOpen
                if (notDue(plan)) return@runOnPlan PlanEnd.NotDue
                if (uploads.endPlan(planId, to)) PlanEnd.Ended(to) else PlanEnd.NotOpen
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                PlanEnd.NotStored
            }
        }
        val end = when (result) {
            is PlanAdmission.Ran -> result.value
            is PlanAdmission.Refused -> PlanEnd.Refused(result.reason)
            PlanAdmission.NotOpen -> PlanEnd.NotOpen
        }
        if (end is PlanEnd.Ended) {
            journal.record(JournalEventKind.UploadPlan, "Upload Plan $why; nothing was written")
            pauseEnded()
        }
        return end
    }

    // UC-006 BR-019: Once the Operator has confirmed the Upload Plan, leaving its screen is not cancelling: Slussen finishes the Upload.
    /**
     * Step 4: the Operator confirms plan [planId]. The confirmation runs in the process's scope, which outlives the
     * screen, so that a caller that goes away cancels nothing of it; the answer is what it came to. What it throws is
     * thrown from that scope too, whether or not a caller still waits, so that an `Error` such as unreadable stored data
     * reaches the process's handler (ADR-002 §8 step 4) and is never kept unseen for a caller that left.
     */
    suspend fun confirm(planId: Long): Confirmation {
        val answer = CompletableDeferred<Confirmation>()
        processScope.launch {
            try {
                answer.complete(confirmOnLane(planId))
            } catch (cancelled: CancellationException) {
                answer.cancel(cancelled)
                throw cancelled
            } catch (failure: Throwable) {
                answer.completeExceptionally(failure)
                throw failure
            }
        }
        return answer.await()
    }

    private suspend fun confirmOnLane(planId: Long): Confirmation {
        // ADR-007 §6 step 1: admitted only while the mode is Plan Open for exactly this plan; a second confirmation is refused.
        val result = coordinator.runOnPlan(planId) { permit -> confirmed(planId, permit) }
        val confirmation = when (result) {
            is PlanAdmission.Ran -> result.value
            is PlanAdmission.Refused -> Confirmation.Refused(result.reason)
            PlanAdmission.NotOpen -> Confirmation.NotOpen
        }
        // UC-006 BR-005: The pause ends whichever way the confirmation ended: written, or nothing written (A5 to A7).
        if (confirmation is Confirmation.Written || confirmation is Confirmation.NotWritten) pauseEnded()
        return confirmation
    }

    /** Steps 5 to 12 of the confirmation of [planId] on the lane, in the order of ADR-007 §6. */
    private suspend fun confirmed(planId: Long, permit: OperationPermit): Confirmation {
        val plan = try {
            uploads.plan(planId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return discarded(planId, UploadPlanState.Cancelled, NotWrittenReason.StoredDataUnreadable)
        }
        if (plan == null || plan.state != UploadPlanState.AwaitingConfirmation) return Confirmation.NotOpen
        // UC-006 BR-003: Confirming an expired plan writes nothing (A5), whether or not its timer fired.
        if (!clock.instant().isBefore(plan.expiresAt)) return discarded(planId, UploadPlanState.Expired, NotWrittenReason.Expired)
        val checked = try {
            val header = uploads.headerOf(planId) ?: return discarded(planId, UploadPlanState.Cancelled, NotWrittenReason.StoredDataUnreadable)
            // UC-006 BR-004: Immediately before writing, the Bank Transactions and the configuration must be unchanged since the plan was prepared: every change raised state_version (ADR-007 §6 steps 2, 3).
            if (uploads.stateVersion() != header.stateVersion) return discarded(planId, UploadPlanState.ChangedBeforeWriting, NotWrittenReason.ChangedBeforeWriting)
            val budget = connections.budgets().firstOrNull { it.id == plan.budgetId }
                ?: return discarded(planId, UploadPlanState.Cancelled, NotWrittenReason.StoredDataUnreadable)
            Triple(header, budget, comparison.unchangedSince(permit, budget, header.changeCursor))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return discarded(planId, UploadPlanState.Cancelled, NotWrittenReason.StoredDataUnreadable)
        }
        val (header, budget, check) = checked
        when (check) {
            UnchangedCheck.Unchanged -> Unit
            is UnchangedCheck.Changed -> {
                // UC-006 BR-004: and the Budget App unchanged: a change in any Budget Account of the Budget makes the plan Changed Before Writing, and the statuses are given again from the answer before the Operator returns to review (A5).
                val ended = discarded(planId, UploadPlanState.ChangedBeforeWriting, NotWrittenReason.ChangedBeforeWriting)
                val cursor = header.changeCursor
                if (check.changes != null && cursor != null) {
                    try {
                        comparison.storeChangedAndConclude(budget, cursor, check.changes)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // ADR-007 §3a: a Comparison left pending is concluded at the next start or preparation.
                    }
                }
                return ended
            }
            // A6 of UC-006: the Budget App cannot be read or refuses the credentials: nothing is written.
            is UnchangedCheck.NotRead -> return discarded(planId, UploadPlanState.Cancelled, NotWrittenReason.BudgetAppNotRead(check.kind))
            UnchangedCheck.CredentialsRefused -> return discarded(planId, UploadPlanState.Cancelled, NotWrittenReason.CredentialsRefused)
            UnchangedCheck.CredentialsMissing -> return discarded(planId, UploadPlanState.Cancelled, NotWrittenReason.CredentialsMissing)
        }
        // UC-006 BR-003: At the transition to writing the expiry is checked with one time taken after the read, and again inside O-7 (ADR-007 §6 step 5).
        val now = clock.instant()
        if (!now.isBefore(plan.expiresAt)) return discarded(planId, UploadPlanState.Expired, NotWrittenReason.Expired)
        // ADR-007 §6: any failure before step 6 writes nothing; a confirmation cancelled before O-7 discards the plan, uncancellably.
        if (!currentCoroutineContext().isActive) {
            return withContext(NonCancellable) { discarded(planId, UploadPlanState.Cancelled, NotWrittenReason.Cancelled) }
        }
        // UC-006 BR-006: Each transaction is recorded in the Sent Record before it is sent (step 6, O-7).
        try {
            uploads.confirmPlan(planId, now, plugins.budgetApp.profile.refusesReusedImportIdentifier)
        } catch (expired: PlanExpired) {
            return discarded(planId, UploadPlanState.Expired, NotWrittenReason.Expired)
        } catch (failure: Exception) {
            // Whether O-7 committed decides, read uncancellably: a committed one is written as confirmed (or, cancelled, ended by O-9); otherwise nothing was stored (A7).
            val committed = withContext(NonCancellable) {
                try {
                    uploads.plan(planId)?.state == UploadPlanState.Confirmed
                } catch (again: Exception) {
                    null
                }
            }
            when {
                committed == false -> return withContext(NonCancellable) {
                    discarded(planId, UploadPlanState.Cancelled, if (failure is CancellationException) NotWrittenReason.Cancelled else NotWrittenReason.SentRecordNotStored)
                }
                // Not known: O-9 changes only an Upload of this plan, and the end of a plan only one awaiting confirmation; nothing is sent.
                committed == null -> return withContext(NonCancellable) {
                    finish(planId)
                    discarded(planId, UploadPlanState.Cancelled, NotWrittenReason.SentRecordNotStored)
                }
                else -> Unit
            }
        }
        withContext(NonCancellable) {
            journal.record(JournalEventKind.Upload, "Upload Plan confirmed by the Operator; its Sent Records are stored before anything is sent")
        }
        return written(plan.copy(state = UploadPlanState.Confirmed), budget, permit)
    }

    /**
     * Steps 7 to 12 of the confirmed [plan]: the sending through the write permit, the clearing, the Comparison after,
     * O-9 and the Decision Journal. Nothing here is sent again on its own after a failure (ADR-007 §6).
     */
    private suspend fun written(plan: StoredUploadPlan, budget: slussen.core.port.StoredBudget, permit: OperationPermit): Confirmation {
        // ADR-007 §7: the write permit is issued for this plan only in mode Uploading, from the commit of O-7 until O-9.
        val writePermit = try {
            coordinator.writePermit(plan.id, permit)
        } catch (failure: Exception) {
            null
        }
        val items = try {
            uploads.itemsOf(plan.id)
        } catch (failure: Exception) {
            // From here on nothing escapes before O-9: a failure or a cancellation sends nothing more and ends the Upload.
            null
        }
        val credential = try {
            credentials.stored(ServiceKey.budgetApp)
        } catch (failure: Exception) {
            null
        }
        val sending = if (writePermit == null || items == null || credential == null) {
            // Nothing could be sent: O-9 makes every Sent Record of this plan Unknown, as a restart would (ADR-007 §8).
            Sending(emptyList(), emptyList(), UploadStop.NotAdmitted)
        } else {
            try {
                val context = credentials.context(ServiceKey.budgetApp, permit, credential)
                UploadExecutor(admitted, plugins.budgetApp.reader, uploads, clock).send(writePermit, budget, items, context)
            } catch (failure: Exception) {
                // Whatever was answered is stored already (O-8); O-9 below makes the rest Unknown, so the Upload always ends.
                Sending(emptyList(), emptyList(), if (failure is CancellationException) UploadStop.Cancelled else UploadStop.Failed)
            }
        }
        // UC-014 BR-005: a refusal of the credentials is recorded, and the Budget App is not contacted again until new ones are accepted.
        if (sending.stopped == UploadStop.CredentialsRefused) credentials.markRefused(ServiceKey.budgetApp)
        // UC-006 BR-013: Right after an Upload, Slussen compares the uploaded Budget with the Budget App again (step 11); A12 keeps the outcomes when it cannot read.
        val compared = if (!currentCoroutineContext().isActive) {
            false
        } else {
            try {
                comparison.compareBudget(permit, budget) is OneBudgetRead.Read
            } catch (failure: Exception) {
                // A12, and a cancellation too: the outcomes are kept and the Upload is ended below, uncancellably.
                false
            }
        }
        // ADR-007 §6 step 10: the permit ends, then O-9 records the end and the mode Normal, uncancellably.
        writePermit?.revoke()
        return withContext(NonCancellable) {
            val finished = finish(plan.id)
            recordUpload(plan, budget, sending, compared)
            Confirmation.Written(plan, sending.items, toldAsMatched(plan, sending.clearings), sending.stopped, compared, finished)
        }
    }

    /**
     * O-9, called uncancellably and tried a second time when the first try fails, so that the pause does not outlast the
     * Upload; the restart ends it otherwise (ADR-007 §8).
     */
    private suspend fun finish(planId: Long): Boolean {
        repeat(2) {
            try {
                uploads.finishUpload(planId)
                return true
            } catch (failure: Exception) {
                // Tried again once; then the next start ends it.
            }
        }
        return false
    }

    // UC-011 BR-001: The Upload is recorded with the outcome of each transaction, naming its Bank Account and its Import Identifier, never a payee, a memo or the Budget App's reason.
    private suspend fun recordUpload(plan: StoredUploadPlan, budget: slussen.core.port.StoredBudget, sending: Sending, compared: Boolean) {
        val bankAccountNames = try {
            val ofTransactions = uploads.bankAccountsOf(sending.items.mapNotNull { it.item.storedBankTransaction }.toSet())
            val names = connections.bankAccounts().associate { it.id to it.name }
            ofTransactions.mapValues { (_, bankAccountId) -> names[bankAccountId] }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            emptyMap()
        }
        sending.items.forEach { written ->
            val name = written.item.storedBankTransaction?.let { bankAccountNames[it] } ?: return@forEach
            val identifier = written.item.importIdentifier ?: return@forEach
            journal.record(JournalEventKind.BudgetAppOutcome, "Sent to the Budget App: ${outcomeText(written)}", identifier, name)
        }
        val clearedCount = sending.clearings.count { it.result == ClearingResult.Cleared }
        journal.record(
            JournalEventKind.Upload,
            "Upload written for the Budget ${budget.name}: ${sending.items.size} transactions sent or stopped, " +
                "${sending.items.count { it.result == ItemResult.Written }} written, ${sending.items.count { it.result == ItemResult.AlreadyPresent }} already present, " +
                "${sending.items.count { it.result is ItemResult.Rejected }} rejected, ${sending.items.count { it.result is ItemResult.Unknown }} unknown, " +
                "${sending.items.count { it.result is ItemResult.NotSent }} not sent; $clearedCount of ${sending.clearings.size} Transfer Counterparts marked Cleared" +
                (sending.stopped?.let { "; sending stopped: ${it.name}" } ?: "") +
                (if (compared) "" else "; the Transaction Statuses are updated at the next Comparison"),
        )
    }

    private fun outcomeText(written: ItemWritten): String = when (val result = written.result) {
        ItemResult.Written -> "outcome Written"
        ItemResult.AlreadyPresent -> "outcome Already Present"
        is ItemResult.Rejected -> "outcome Rejected"
        is ItemResult.Unknown -> "outcome Unknown"
        is ItemResult.NotSent -> "not sent; its Sent Record is as it was before this plan"
    } + if (written.stored) "" else " (not stored; Unknown until the next read)"

    /**
     * A5 to A7: plan [planId] wrote nothing; it becomes [to] and the pause ends. When the end cannot be stored, the timer or
     * the next start ends it.
     */
    private suspend fun discarded(planId: Long, to: UploadPlanState, reason: NotWrittenReason): Confirmation {
        val ended = try {
            uploads.endPlan(planId, to)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            false
        }
        if (ended) journal.record(JournalEventKind.UploadPlan, "Upload Plan not written at its confirmation: ${reason.text()}; nothing was written")
        return Confirmation.NotWritten(reason)
    }

    private fun NotWrittenReason.text(): String = when (this) {
        NotWrittenReason.Expired -> "it expired"
        NotWrittenReason.ChangedBeforeWriting -> "something changed since it was prepared"
        is NotWrittenReason.BudgetAppNotRead -> "the Budget App could not be read"
        NotWrittenReason.CredentialsRefused -> "the Budget App refused the credentials"
        NotWrittenReason.CredentialsMissing -> "no credentials of the Budget App are entered"
        NotWrittenReason.SentRecordNotStored -> "the Sent Record could not be stored"
        NotWrittenReason.StoredDataUnreadable -> "what it needs could not be read from storage"
        NotWrittenReason.Cancelled -> "Slussen stopped before anything was sent"
    }

    // UC-006 BR-019: The outcome is read back from the latest confirmed Upload Plan of the Budget with the Sent Records and Transfer Counterparts of its transactions, until the next Upload Plan of that Budget is prepared.
    /** Step 13 after Slussen stopped or the Operator came back: the outcome of the latest confirmed plan of [budgetId], or null. */
    suspend fun outcome(budgetId: Long): UploadOutcome? {
        val readBack = uploads.latestConfirmed(budgetId) ?: return null
        val records = readBack.sentRecords
        val items = readBack.items.filter { it.kind != UploadWriteKind.ClearCounterpart }.map { item ->
            val record = item.reusedSentRecordId?.let { id -> records.firstOrNull { it.id == id } }
                ?: records.firstOrNull { it.storedBankTransaction == item.storedBankTransaction && it.budgetAccountId == item.budgetAccountId && it.importIdentifier == item.importIdentifier }
            item to readBackOf(item, record)
        }
        // S-B-129: these have the time of their earlier send again, which says nothing of this plan.
        val restored = readBack.items.filter { item -> records.any { it.id == item.reusedSentRecordId && inNoRequest(item, it) } }.mapNotNull { it.reusedSentRecordId }.toSet()
        val matched = matchedOf(readBack)
        val clearings = readBack.items.mapNotNull { item ->
            when {
                item.kind == UploadWriteKind.ClearCounterpart ->
                    item to clearedOrLeft(readBack.transferCounterparts.firstOrNull { it.id == item.transferCounterpartId })
                item.kind == UploadWriteKind.LinkedTransfer && item.clearCounterpart == true -> {
                    val record = records.firstOrNull { it.storedBankTransaction == item.storedBankTransaction && it.importIdentifier == item.importIdentifier }
                    item to if (item.position in matched) ClearingResult.MatchedByTheBudgetApp else clearedOrLeft(readBack.transferCounterparts.firstOrNull { it.sentRecordId == record?.id })
                }
                else -> null
            }
        }
        return UploadOutcome(readBack.plan, items, clearings, records.filter { it.uploadPlanId == readBack.plan.id }.filterNot { it.id in restored }.mapNotNull { it.sentAt }.minOrNull())
    }

    /** [clearings] with each linked transfer left uncleared that the Comparison after the Upload shows matched told so (S-B-131); as they are when that cannot be read. */
    private suspend fun toldAsMatched(plan: StoredUploadPlan, clearings: List<ClearingDone>): List<ClearingDone> {
        if (clearings.none { it.result == ClearingResult.LeftUncleared && it.item.kind == UploadWriteKind.LinkedTransfer }) return clearings
        val matched = try {
            uploads.latestConfirmed(plan.budgetId)?.takeIf { it.plan.id == plan.id }?.let { matchedOf(it) }.orEmpty()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            emptySet()
        }
        return clearings.map { if (it.result == ClearingResult.LeftUncleared && it.item.position in matched) it.copy(result = ClearingResult.MatchedByTheBudgetApp) else it }
    }

    // A11 of UC-006 (S-B-131): When the Comparison after the Upload shows that the Budget App matched the linked transfer to a transaction it already held (UC-005 BR-009), there is no Transfer Counterpart to clear, now or in a later Upload Plan.
    /** The positions of the linked transfers of [readBack] that the stored copy shows matched, with no Transfer Counterpart recorded; none when the copy cannot be read. */
    private suspend fun matchedOf(readBack: UploadReadBack): Set<Int> {
        val linked = readBack.items.filter { it.kind == UploadWriteKind.LinkedTransfer && it.clearCounterpart == true }
        if (linked.isEmpty()) return emptySet()
        val copy = try {
            copies.budgetAppTransactionsOf(readBack.plan.budgetId)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return emptySet()
        }
        val matches = BudgetAppMatches(copy)
        return linked.filter { item ->
            val record = readBack.sentRecords.firstOrNull { it.storedBankTransaction == item.storedBankTransaction && it.importIdentifier == item.importIdentifier }
            val sent = copy.firstOrNull { it.budgetAccountId == item.budgetAccountId && it.importIdentifier == item.importIdentifier }
            record != null && (record.outcome == SentRecordOutcome.Written || record.outcome == SentRecordOutcome.AlreadyPresent) &&
                readBack.transferCounterparts.none { it.sentRecordId == record.id } && sent?.transferLinkReference == null &&
                matches.of(sent, record.budgetAppReference)?.let { matches.isATransferTo(it, item.transferBudgetAccountId) } == true
        }.map { it.position }.toSet()
    }

    private fun clearedOrLeft(counterpart: slussen.core.port.StoredTransferCounterpart?): ClearingResult =
        if (counterpart?.state == slussen.core.port.TransferCounterpartState.Cleared) ClearingResult.Cleared else ClearingResult.LeftUncleared

    /** Whether the retry [item] was in no request: [record] has again the time of its earlier send, captured with the plan, whatever the device's clock said then (S-B-129). */
    private fun inNoRequest(item: UploadPlanItem, record: StoredSentRecord): Boolean =
        item.reusedSentRecordId != null && item.reusedSentAt != null && record.sentAt == item.reusedSentAt

    /**
     * S-B-74, S-B-85: what [record], the Sent Record this plan last sent for [item], says; a new send with none was in no
     * request (its record was deleted), so it is told as not sent, never as one that may have arrived. So is a retry that
     * was [inNoRequest] (S-B-129).
     */
    private fun readBackOf(item: UploadPlanItem, record: StoredSentRecord?): ReadBackOutcome = when {
        record == null -> if (item.reusedSentRecordId == null) ReadBackOutcome.NotSent else ReadBackOutcome.SentAgainLater
        inNoRequest(item, record) -> when (record.outcome) {
            SentRecordOutcome.Rejected -> ReadBackOutcome.NotSent
            SentRecordOutcome.NotYetKnown, SentRecordOutcome.Unknown -> ReadBackOutcome.NotSentStillUnknown
            SentRecordOutcome.Written, SentRecordOutcome.AlreadyPresent -> ReadBackOutcome.NotSentFoundSince
            SentRecordOutcome.OperatorConfirmed, SentRecordOutcome.OperatorSetAside -> ReadBackOutcome.SettledByTheOperator
        }
        else -> when (record.outcome) {
            SentRecordOutcome.Written -> ReadBackOutcome.Written
            SentRecordOutcome.AlreadyPresent -> ReadBackOutcome.AlreadyPresent
            SentRecordOutcome.Rejected -> ReadBackOutcome.Rejected
            SentRecordOutcome.Unknown -> ReadBackOutcome.Unknown
            SentRecordOutcome.NotYetKnown -> ReadBackOutcome.BeingWritten
            SentRecordOutcome.OperatorConfirmed, SentRecordOutcome.OperatorSetAside -> ReadBackOutcome.SettledByTheOperator
        }
    }

    /** The plan that awaits confirmation now, with its items, or null (UC-006 step 3, A3: the replacing plan). */
    suspend fun openPlan(): Preparation.Prepared? {
        val plan = uploads.openPlan() ?: return null
        return Preparation.Prepared(plan, uploads.itemsOf(plan.id))
    }

    // UC-006 BR-019: A process that ends makes the plan it showed expired: at every start a plan that awaited confirmation becomes Expired, a send not yet known becomes Unknown, and the mode Normal.
    /**
     * The start of ADR-007 §8, run once by the composition root after the start sequence of ADR-002 §6 and before any
     * other operation: the stored mode first, then a Comparison left pending (§3a). Null when the stored mode could not
     * be handled, so that the coordinator keeps every operation refused.
     */
    suspend fun atStart(): UploadRestart? {
        val restart = try {
            coordinator.runAtStart { uploads.restart() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return null
        }
        if (restart.expiredPlans > 0) {
            journal.record(JournalEventKind.UploadPlan, "Upload Plan expired: Slussen stopped while it awaited confirmation; nothing was written")
        }
        // ADR-007 §8: an Upload a stopped process cut short is ended here, recorded with what it left, and nothing is sent again on its own.
        if (restart.interruptedPlan != null || restart.unknownSends > 0) {
            journal.record(
                JournalEventKind.Upload,
                "Upload ended at the start: Slussen stopped while it was written; ${restart.unknownSends} sends whose outcome was not yet known are now unknown, " +
                    "and nothing is sent again without a new confirmed Upload Plan",
            )
        }
        // ADR-007 §3a: a Comparison left between storing its read and its conclusions is concluded from stored data, after the mode; while it cannot be, no Upload Plan is prepared.
        try {
            comparison.recomputePending()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Unit
        }
        return restart
    }

    /**
     * UC-006 A4 (ADR-007 §5), on the lane of an operation the open plan would refuse: the plan is Expired when its
     * expiry has passed, the pause ends; true when it was. A plan not yet due, or one that cannot be read, stays open.
     */
    private suspend fun expireDueOnLane(): Boolean {
        val ended = try {
            val open = uploads.openPlan() ?: return false
            if (clock.instant().isBefore(open.expiresAt)) return false
            uploads.endPlan(open.id, UploadPlanState.Expired)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            false
        }
        if (ended) {
            journal.record(JournalEventKind.UploadPlan, "Upload Plan expired before its confirmation; nothing was written")
            pauseEnded()
        }
        return ended
    }

    /**
     * UC-006 A4 (ADR-007 §5): when the plan's expiry passes, it becomes Expired; the timer runs in the process's scope.
     * A timer that does not fire changes nothing, since a confirmation checks the expiry again.
     */
    private fun watchExpiry(plan: StoredUploadPlan) {
        processScope.launch {
            repeat(EXPIRY_ATTEMPTS) {
                val left = Duration.between(clock.instant(), plan.expiresAt)
                if (!left.isNegative) delay(left.toMillis() + 1)
                when (expireIfDue(plan.id)) {
                    PlanEnd.NotDue -> Unit
                    else -> return@launch
                }
            }
        }
    }

    // UC-001 BR-013: A Scheduled Fetch that falls due while an Upload Plan awaits confirmation starts when that pause ends.
    /** ADR-007 §2: once the operation that ended the pause has left the lane, in the process's scope, the deferred Scheduled Fetch starts. */
    private fun pauseEnded() {
        processScope.launch {
            try {
                afterPause()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // The next run of the Fetch Schedule fetches (ADR-007 §2); the flag stays set.
            }
        }
    }

    private companion object {
        /** How often the expiry timer looks again when the clock had not reached the expiry yet. */
        const val EXPIRY_ATTEMPTS = 3
    }
}
