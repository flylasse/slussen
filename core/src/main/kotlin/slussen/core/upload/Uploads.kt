package slussen.core.upload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import slussen.core.comparison.Comparison
import slussen.core.comparison.OneBudgetRead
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
import slussen.core.port.PlanStored
import slussen.core.port.StartedBy
import slussen.core.port.StoredBudget
import slussen.core.port.StoredUploadPlan
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadPlanState
import slussen.core.port.UploadRestart
import slussen.core.port.UploadStore
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.request.FailureKind
import java.time.Clock
import java.time.Duration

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

/**
 * Upload to the Budget App (UC-006), `:core` `upload` (ADR-001 §7), as far as phase C5a builds it: the preparation of
 * an Upload Plan after the conditions of ADR-007 §3 and the read of the plan's one Budget (steps 1 to 3, A1, A13 to A15),
 * O-6's write set by the retry table of §4, the plan replaced when a decision changes while it awaits confirmation (A3,
 * §5), cancelled, left or expired (A2, A4, BR-019), the restart of §8, and the deferred Scheduled Fetch started when a
 * pause ends (UC-001 BR-013). Nothing is written to the Budget App here: the confirmation is phase C5b's.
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
) {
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
        if (restart.unknownSends > 0) {
            journal.record(
                JournalEventKind.Upload,
                "Slussen stopped while an Upload was written: ${restart.unknownSends} sends whose outcome was not yet known are now unknown",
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
