package slussen.core.comparison

import slussen.core.operation.OperationRefusal
import slussen.pluginapi.request.FailureKind
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** What the read of one Budget came to in a Comparison (UC-003 step 1, A1). */
sealed interface BudgetReadOutcome {
    val budgetId: Long
    val budgetName: String

    /** Step 1: the Budget was read at [readAt] and its stored copy replaced; its Bank Transactions were compared. */
    data class Read(override val budgetId: Long, override val budgetName: String, val readAt: Instant) : BudgetReadOutcome

    /**
     * A1: the Budget App did not answer, was unavailable or refused the read of this Budget ([kind], null when the read
     * was not sent). Its Transaction Statuses and stored copy are those of the last successful read at [lastReadAt],
     * null before any; a Bank Transaction stored since then is not compared yet.
     */
    data class NotRead(
        override val budgetId: Long,
        override val budgetName: String,
        val kind: FailureKind?,
        val lastReadAt: Instant?,
    ) : BudgetReadOutcome
}

/** UC-008 A9 step 1 (`first-upload-matching.html#comparing`): one Budget a Comparison reads, as it is read. */
data class BudgetProgress(val budgetName: String, val state: State) {
    enum class State { Waiting, Reading, Read, NotRead }
}

/** What a Comparison came to (UC-003), as the screens show it. */
sealed interface ComparisonReport {
    /**
     * Steps 1-7 for every Budget that a Bank Account is mapped to: each Budget read or not (A1), and how many
     * Transaction Statuses changed (step 6).
     */
    data class Compared(
        val budgets: List<BudgetReadOutcome>,
        val statusesChanged: Int,
        /** UC-003 BR-019: while a First Upload Matching is open, this Comparison read every Budget the Budget App lists. */
        val everyListedRead: Boolean = false,
        /** UC-008 A9 step 1: the Budgets Slussen does not serve that this Comparison could not read. */
        val notServedNotRead: List<String> = emptyList(),
    ) : ComparisonReport

    /** A2: the Budget App refused Slussen's credentials; every status and stored copy is kept; "credentials refused". */
    data object CredentialsRefused : ComparisonReport

    /** UC-014 BR-005: no credentials of the Budget App are entered, so it is not contacted; "credentials missing". */
    data object CredentialsMissing : ComparisonReport

    /** No served Budget has a mapped Bank Account: there is nothing to compare and the Budget App is not contacted. */
    data object NothingToCompare : ComparisonReport
}

/** The outcome of asking for a Comparison on its own (the Operator reads the Budget App again). */
sealed interface ComparisonStart {
    data class Ran(val report: ComparisonReport) : ComparisonStart

    /** Precondition (UC-006 BR-005): an Upload Plan awaits confirmation or an Upload is written. */
    data class Unavailable(val reason: OperationRefusal) : ComparisonStart
}

/** A1: the read of one Budget that failed at [failedAt], with what the Budget App did ([kind], null when it was not sent). */
data class BudgetReadFailure(val failedAt: Instant, val kind: FailureKind?)

/**
 * UC-003 A1 step 2: the read of each Budget that failed since its last successful read, kept in memory while the app runs.
 * The entity model keeps only the time of a Budget's last successful read (`BUDGET.last_read_at`), so a failed read is
 * shown until a later read of that Budget succeeds, or the app restarts; its statuses are shown as of the last successful
 * read either way.
 */
class ComparisonNotices {
    private val failures = ConcurrentHashMap<Long, BudgetReadFailure>()

    /** The read of [budgetId] that failed since its last successful read, or null. */
    fun failedRead(budgetId: Long): BudgetReadFailure? = failures[budgetId]

    internal fun noteRead(budgetId: Long) {
        failures.remove(budgetId)
    }

    internal fun noteFailed(budgetId: Long, failure: BudgetReadFailure) {
        failures[budgetId] = failure
    }

    private val notListed = ConcurrentHashMap.newKeySet<Long>()

    /**
     * UC-004 A13, UC-008 BR-006 (G-45): the stored Budget Accounts that the Budget App's latest list of their Budget's
     * Budget Accounts lacked, known only to the process that read the list, since `slussen.db` keeps no mark of them.
     */
    fun budgetAccountsNotListed(): Set<Long> = notListed.toSet()

    private val budgetsNotListed = ConcurrentHashMap.newKeySet<Long>()

    /** UC-008 BR-006 (S-B-88): whether the Budget App's latest list of Budgets lacked the stored Budget [budgetId], for this process. */
    fun budgetNotListed(budgetId: Long): Boolean = budgetId in budgetsNotListed

    internal fun noteBudgetListed(budgetId: Long, listed: Boolean) {
        if (listed) budgetsNotListed -= budgetId else budgetsNotListed += budgetId
    }

    /** The list of one Budget's Budget Accounts holds [present] and lacks [missing]. */
    internal fun noteListed(present: Set<Long>, missing: Set<Long>) {
        notListed -= present
        notListed += missing
    }
}

/**
 * What [Comparison.statusesAgainAfter] did (UC-009 BR-015, ADR-007 §3a): [change] is what the change answered, and
 * [statusesGiven] says that no Comparison is pending now: the change left no marker, or the conclusions from stored data
 * followed within the operation. False means that the marker is still set, or could not be read: the Transaction
 * Statuses are those from before the change, no Upload Plan is prepared from them, and the conclusions follow at the
 * next start, or with the next Comparison.
 */
data class StatusesAgain<out T>(val change: T, val statusesGiven: Boolean)

/** How the read of one Budget before an Upload Plan went (UC-006 step 2, A15). */
sealed interface OneBudgetRead {
    /** The Budget was read and compared; its statuses are those of this read. */
    data class Read(val outcome: BudgetReadOutcome.Read) : OneBudgetRead

    /** A15: the Budget App did not answer, was unavailable, did not list the Budget or the read was not sent. */
    data class NotRead(val outcome: BudgetReadOutcome.NotRead) : OneBudgetRead

    /** A15: the Budget App refused Slussen's credentials (UC-014 BR-005). */
    data object CredentialsRefused : OneBudgetRead

    /** UC-014 BR-005: no credentials of the Budget App are entered. */
    data object CredentialsMissing : OneBudgetRead
}

/** How the check of ADR-007 §6 step 4 went: whether the Budget App changed since the plan's captured cursor (UC-006 step 5, A5, A6). */
sealed interface UnchangedCheck {
    /** The answer held no changed transaction; nothing of it is stored. */
    data object Unchanged : UnchangedCheck

    /** A5: at least one transaction changed; [changes] is the answer to store once the plan is Changed Before Writing, null when there is none to store. */
    data class Changed(val changes: slussen.pluginapi.budgetapp.ChangeSet?) : UnchangedCheck

    /** A6: the Budget App did not answer or was unavailable ([kind], null when the read was not sent). */
    data class NotRead(val kind: FailureKind?) : UnchangedCheck

    /** A6: the Budget App refused Slussen's credentials (UC-014 BR-005). */
    data object CredentialsRefused : UnchangedCheck

    /** UC-014 BR-005: no credentials of the Budget App are entered. */
    data object CredentialsMissing : UnchangedCheck
}
