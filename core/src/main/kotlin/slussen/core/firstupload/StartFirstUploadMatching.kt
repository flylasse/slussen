package slussen.core.firstupload

import kotlinx.coroutines.CancellationException
import slussen.core.comparison.BudgetReadOutcome
import slussen.core.comparison.Comparison
import slussen.core.comparison.ComparisonReport
import slussen.core.comparison.ComparisonStart
import slussen.core.journal.DecisionJournal
import slussen.core.operation.OperationCoordinator
import slussen.core.operation.OperationKind
import slussen.core.operation.OperationRefusal
import slussen.core.operation.OperationResult
import slussen.core.port.ChecksConfirmed
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.FirstUploadMatchingStore
import slussen.core.port.JournalEventKind
import slussen.core.port.StartedBy
import java.time.Clock
import java.time.Instant

/**
 * UC-008 A9 step 2: one served Budget as the Comparison of First Upload Matching left it, from stored data: when it was
 * last read, how many of its Bank Transactions the Budget App already holds (Already In Budget App), how many would be
 * uploaded (Eligible Transactions) and how many wait for the Operator's decision.
 */
data class BudgetCompared(
    val budgetId: Long,
    val name: String,
    val readAt: Instant?,
    val alreadyInBudgetApp: Int,
    val eligible: Int,
    val waitingForDecision: Int,
    /** UC-008 A9 step 2: its Bank Transactions not compared yet (UC-003 A1), which stop the confirmation. */
    val notComparedYet: Int = 0,
)

/** Where First Upload Matching stands, from stored data only (UC-008 A9). */
sealed interface FirstUploadMatchingStep {
    /** None is open: Uploads do not wait for one. */
    data object NoneOpen : FirstUploadMatchingStep

    /** A9 step 1: no Comparison that read every Budget the Budget App lists has run since one opened; nothing can be confirmed yet. */
    data class AwaitsComparison(val notice: FirstUploadMatchingNotice) : FirstUploadMatchingStep

    /**
     * A9 steps 2-3: that Comparison ran, last at [comparedAt]; the result of every served Budget ([budgets]) is shown and
     * the Operator can confirm.
     */
    data class ToConfirm(val notice: FirstUploadMatchingNotice, val comparedAt: Instant, val budgets: List<BudgetCompared>) : FirstUploadMatchingStep
}

/** What A9 step 1, Compare With the Budget App for First Upload Matching, came to. */
sealed interface CompareOutcome {
    /** Every Budget the Budget App lists was read: the result, or [FirstUploadMatchingStep.NoneOpen] when none is open. */
    data class Compared(val step: FirstUploadMatchingStep) : CompareOutcome

    /**
     * A9 step 1, UC-003 A1, BR-019: a Budget could not be read, so First Upload Matching stays open; [notRead] names the
     * served Budgets whose read failed (empty when only one Slussen does not serve failed).
     */
    data class NotEveryBudgetRead(val notRead: List<String>, val notServed: List<String> = emptyList()) : CompareOutcome

    /** UC-014 BR-005: no credentials of the Budget App are entered; nothing was read. */
    data object CredentialsMissing : CompareOutcome

    /** UC-003 A2: the Budget App refused Slussen's credentials; nothing more was read. */
    data object CredentialsRefused : CompareOutcome

    /** UC-006 BR-005: the coordinator did not admit the Comparison. */
    data class Unavailable(val reason: OperationRefusal) : CompareOutcome

    /** NFR-023: the stored data could not be read or written; First Upload Matching stays as it was. */
    data object NotStored : CompareOutcome
}

/** What the Operator's confirmation came to (UC-008 A9 steps 3-4). */
sealed interface ConfirmOutcome {
    /** A9 step 4: every open First Upload Matching, of [causes], closed at [at]; recorded in the Decision Journal. */
    data class Confirmed(val causes: List<FirstUploadMatchingCause>, val at: Instant) : ConfirmOutcome

    /** BR-009: no Comparison that read every Budget has run since one opened; none is closed. */
    data object NotCompared : ConfirmOutcome

    /** None is open. */
    data object NoneOpen : ConfirmOutcome

    /** BR-009: [count] Bank Transactions of mapped Bank Accounts are not compared yet; none is closed. */
    data class NotEveryTransactionCompared(val count: Int) : ConfirmOutcome

    /** UC-006 BR-005: the coordinator did not admit the confirmation. */
    data class Unavailable(val reason: OperationRefusal) : ConfirmOutcome

    /** NFR-023: the confirmation could not be stored; none is closed. */
    data object NotStored : ConfirmOutcome
}

/**
 * UC-008 A9, Operator Confirms First Upload Matching, `:core` `firstupload` (ADR-001 §7): the action "Start First Upload
 * Matching" reads every Budget the Budget App lists through Compare With the Budget App (UC-003 BR-019) when no such
 * Comparison has run since First Upload Matching opened, shows its result per Budget, and stores the Operator's
 * confirmation with O-12 `confirmChecks`, all or nothing, on the coordinator's lane (ADR-007 §2), recorded in the
 * Decision Journal. It writes nothing to the Budget App. [compared] gives each served Budget's result from stored data.
 */
class StartFirstUploadMatching(
    private val store: FirstUploadMatchingStore,
    private val comparison: Comparison,
    private val coordinator: OperationCoordinator,
    private val journal: DecisionJournal,
    private val clock: Clock,
    private val compared: suspend () -> List<BudgetCompared>,
) {
    /** Where First Upload Matching stands now, from stored data only (UC-008 BR-001). */
    suspend fun step(): FirstUploadMatchingStep {
        val open = store.openChecks()
        val notice = FirstUploadMatching.noticeOf(store) ?: return FirstUploadMatchingStep.NoneOpen
        // UC-008 BR-009: The Operator can confirm First Upload Matching only after a Comparison that read every Budget has run since it opened.
        if (open.any { it.comparedAt == null }) return FirstUploadMatchingStep.AwaitsComparison(notice)
        return FirstUploadMatchingStep.ToConfirm(notice, open.maxOf { checkNotNull(it.comparedAt) }, compared())
    }

    // A9 of UC-008: Slussen starts Compare With the Budget App, which reads every Budget the Budget App lists, when no Comparison that read every Budget has run since First Upload Matching opened; when the Budget App cannot be read, First Upload Matching stays open.
    /**
     * A9 steps 1-2: Compare With the Budget App on the coordinator's lane (UC-003), which reads every Budget the Budget
     * App lists while First Upload Matching is open and fills `compared_at` only when it read them all (BR-019); then the
     * result. Nothing is read while none is open.
     */
    suspend fun compare(onProgress: (List<slussen.core.comparison.BudgetProgress>) -> Unit = {}): CompareOutcome = answered {
        if (store.openChecks().isEmpty()) return@answered CompareOutcome.Compared(FirstUploadMatchingStep.NoneOpen)
        when (val start = comparison.readAgain(onProgress)) {
            is ComparisonStart.Unavailable -> CompareOutcome.Unavailable(start.reason)
            is ComparisonStart.Ran -> when (val report = start.report) {
                ComparisonReport.CredentialsMissing -> CompareOutcome.CredentialsMissing
                ComparisonReport.CredentialsRefused -> CompareOutcome.CredentialsRefused
                ComparisonReport.NothingToCompare -> afterTheRead(emptyList())
                // UC-003 BR-019: Only a Comparison that read every Budget the Budget App lists counts; one that failed says so, also after an earlier one completed.
                is ComparisonReport.Compared -> if (report.everyListedRead) {
                    CompareOutcome.Compared(step())
                } else {
                    CompareOutcome.NotEveryBudgetRead(report.budgets.filterIsInstance<BudgetReadOutcome.NotRead>().map { it.budgetName }, report.notServedNotRead)
                }
            }
        }
    }

    private suspend fun afterTheRead(notRead: List<String>): CompareOutcome = when (val step = step()) {
        is FirstUploadMatchingStep.AwaitsComparison -> CompareOutcome.NotEveryBudgetRead(notRead)
        else -> CompareOutcome.Compared(step)
    }

    /** NFR-023: a storage that fails is said as not stored, never a crash. */
    private suspend fun answered(block: suspend () -> CompareOutcome): CompareOutcome =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            CompareOutcome.NotStored
        }

    // UC-008 BR-009: One confirmation closes every open First Upload Matching, only after a Comparison that read every Budget has run since it opened; the confirmation is recorded in the Decision Journal.
    /**
     * A9 steps 3-4: the Operator confirms that they have looked at the result and checked the Budget App. O-12
     * `confirmChecks` closes every open First Upload Matching when each has `compared_at`, else none, so that Uploads are
     * available again; the confirmation is recorded in the Decision Journal after it is stored.
     */
    suspend fun confirm(): ConfirmOutcome = try {
        confirmed()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // NFR-023: a storage that fails before the operation is admitted is answered too, never thrown.
        ConfirmOutcome.NotStored
    }

    private suspend fun confirmed(): ConfirmOutcome {
        val result = coordinator.run(OperationKind.FirstUploadMatchingConfirmation, StartedBy.Operator) {
            val at = clock.instant()
            val confirmed = try {
                store.confirmChecks(at)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return@run ConfirmOutcome.NotStored
            }
            when (confirmed) {
                ChecksConfirmed.NoneOpen -> ConfirmOutcome.NoneOpen
                ChecksConfirmed.NotCompared -> ConfirmOutcome.NotCompared
                is ChecksConfirmed.NotEveryTransactionCompared -> ConfirmOutcome.NotEveryTransactionCompared(confirmed.count)
                is ChecksConfirmed.Confirmed -> {
                    val causes = confirmed.checks.map { it.cause }
                    journal.record(
                        JournalEventKind.OperatorDecision,
                        "First Upload Matching confirmed: the Operator looked at the result of the Comparison and checked the Budget App; " +
                            "Uploads are available again (cause ${causes.distinct().joinToString(", ") { it.text }})",
                    )
                    ConfirmOutcome.Confirmed(causes, at)
                }
            }
        }
        return when (result) {
            is OperationResult.Ran -> result.value
            is OperationResult.Refused -> ConfirmOutcome.Unavailable(result.reason)
        }
    }
}
