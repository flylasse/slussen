package slussen.core.port

import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.value.Amount
import java.time.Instant
import java.time.LocalDate

/** The `Values:` of `BUDGET_APP_TRANSACTION.entered_by`: how the transaction came into the Budget App. */
enum class EnteredBy(val text: String) {
    TypedEntry("Typed Entry"),
    Slussen("Slussen"),
    SlussenUnsupportedFormat("Slussen Unsupported Format"),
    OtherImportPath("Other Import Path"),
    TransferCounterpart("Transfer Counterpart"),
}

/** The `Values:` of `BUDGET_APP_TRANSACTION.state`. */
enum class BudgetAppTransactionState(val text: String) {
    Present("Present"),
    Deleted("Deleted"),
    Merged("Merged"),
}

/** `BUDGET_APP_TRANSACTION` (entity model) as stored: Slussen's copy of one transaction as the Budget App last reported it. */
data class StoredBudgetAppTransaction(
    val id: Long,
    val budgetAccountId: Long,
    val budgetAppReference: String,
    val transactionDate: LocalDate,
    val amount: Amount,
    val payee: String?,
    val memo: String?,
    val importIdentifier: String?,
    val enteredBy: EnteredBy,
    val transferLinkReference: String?,
    val mergedIntoReference: String?,
    val cleared: Boolean,
    val approved: Boolean,
    val state: BudgetAppTransactionState,
    /** The transaction the Budget App matched this one to, whether or not the match is approved (S-B-128). */
    val matchedReference: String? = null,
)

/** One Budget App Transaction as O-4 stores it, upserted by [budgetAppReference] (ADR-002 §3). */
data class BudgetAppTransactionToStore(
    val budgetAccountId: Long,
    val budgetAppReference: String,
    val transactionDate: LocalDate,
    val amount: Amount,
    val payee: String?,
    val memo: String?,
    val importIdentifier: String?,
    val enteredBy: EnteredBy,
    val transferLinkReference: String?,
    val mergedIntoReference: String?,
    val cleared: Boolean,
    val approved: Boolean,
    val state: BudgetAppTransactionState,
    /** The transaction the Budget App matched this one to, whether or not the match is approved (S-B-128). */
    val matchedReference: String? = null,
)

/**
 * What one read of one Budget brought (UC-003 step 1), for O-4: the changed Budget App Transactions as the plug-in read
 * them, the next cursor, the balance of each Budget Account by its reference, and the time of the read. [startedFrom]
 * is the cursor the read started from, null for the first read of the Budget (BR-016).
 */
data class BudgetReadToStore(
    val budgetId: Long,
    val startedFrom: ChangeCursor?,
    val transactions: List<BudgetAppTransactionRead>,
    val next: ChangeCursor,
    val balances: Map<String, Amount>,
    val readAt: Instant,
    /**
     * UC-003 BR-004: the first day of the read period of a first read (no cursor) that the Budget App answered completely;
     * O-4 takes every stored Present transaction of the Budget dated from it on that the read did not return as Deleted.
     * Null for a read from a cursor, which reports its deletions itself.
     */
    val firstReadFrom: java.time.LocalDate? = null,
    /**
     * UC-003 BR-016 (S-B-116, proposed): how many days back from its day a read that covered the read period reached (a
     * first read, or a read of the period owed), which O-4 stores with the cursor; null for a read of the changes since
     * the cursor alone, which keeps the stored one.
     */
    val readPeriodDays: Int? = null,
)

/** What O-4 did with a read. */
sealed interface ChangeSetApplied {
    /** The read is stored with its cursor; [transactions] Budget App Transactions were written. */
    data class Stored(val transactions: Int) : ChangeSetApplied

    /** The stored cursor is no longer the one the read started from: nothing is stored. */
    data object CursorMoved : ChangeSetApplied
}

/**
 * O-4 `BudgetAppCopyStore.applyChangeSet` (ADR-002 §3) and the reads of the stored copy, in `slussen.db`. The copy and the
 * cursor are stored together, so that nothing the Budget App reported is lost when Slussen stops between two steps
 * (UC-003 BR-020).
 */
interface BudgetAppCopyStore {
    /** The cursor the last read of [budgetId] stored, or null before its first read (UC-003 BR-016). */
    suspend fun changeCursorOf(budgetId: Long): ChangeCursor?

    /**
     * Marks the next read of [budgetId] as owing the read period (UC-003 BR-016, S-T-18), when it has a cursor: run before
     * a served Budget gains a Budget Account, whose earlier transactions no read since the cursor would bring. The cursor
     * is kept, so that the changes since it, deletions and merges included, are still read.
     */
    suspend fun owePeriodRead(budgetId: Long)

    /** Whether the next read of [budgetId] owes the read period as well as the changes since its cursor (S-T-18). */
    suspend fun periodReadOwed(budgetId: Long): Boolean

    /**
     * O-4, all or nothing: only when the stored cursor of the Budget still equals [BudgetReadToStore.startedFrom], the
     * changed Budget App Transactions upserted by their reference with every field and their `entered_by` as the core
     * decides it ([slussen.core.comparison.BudgetAppCopy]), the balances of the Budget's stored Budget Accounts,
     * `budget.last_read_at`, the next cursor with no read of the period owed, and `coordinator_state.comparison_pending`
     * set (ADR-007 §3a).
     */
    suspend fun applyChangeSet(read: BudgetReadToStore): ChangeSetApplied

    /** The stored copy of the Budget App Transactions of [budgetId]'s Budget Accounts. */
    suspend fun budgetAppTransactionsOf(budgetId: Long): List<StoredBudgetAppTransaction>
}

/** Everything O-5 computes the Transaction Statuses from: stored data only (ADR-002 §3). */
data class ComparisonData(
    /** The Budgets the Comparison concludes for, with their Budget Accounts and the time of their last read. */
    val budgets: List<StoredBudget>,
    /**
     * The Bank Accounts mapped into those Budgets' Budget Accounts, and every other Bank Account that holds a Transfer Leg
     * of one of the [transfers], wherever it is mapped now, so that a Transfer is always judged with all its Transfer Legs
     * (UC-005 BR-015).
     */
    val bankAccounts: List<StoredBankAccount>,
    /**
     * The stored Bank Transactions of the Bank Accounts mapped into those Budgets, and of the other [bankAccounts] only
     * the Transfer Legs of the [transfers].
     */
    val bankTransactions: List<StoredBankTransaction>,
    /** The stored copy of the Budget App Transactions of those Budgets' Budget Accounts. */
    val budgetAppTransactions: List<StoredBudgetAppTransaction>,
    /**
     * The stored Transfers that one of those Bank Transactions is a Transfer Leg of (`bank_transaction.transfer_id`), and
     * every Transfer the Operator decided on that names a Budget Account of those Budgets as a side, also when none of
     * its Transfer Legs lies in a mapped Bank Account any more (UC-005 BR-015).
     */
    val transfers: List<StoredTransfer>,
    /** The Card Payment Descriptions and Bank Transfer Descriptions (`transfer_description`, UC-005 BR-012). */
    val transferDescriptions: List<StoredTransferDescription>,
    /** The Review Decisions of those Bank Transactions (`review_decision`, UC-004), at most one each. */
    val reviewDecisions: List<StoredReviewDecision>,
    /**
     * Every stored Sent Record (`sent_record`, UC-006), of these Bank Transactions and of any other: a Slussen Import is
     * known by the Sent Record that holds its Import Identifier wherever it was sent from (UC-003 BR-008).
     */
    val sentRecords: List<StoredSentRecord> = emptyList(),
    /**
     * The [budgets] that owe a read of their read period (`budget_read_state.period_read_owed`, UC-003 BR-016), read in
     * the same transaction, so that a decision is refused on what is stored now (UC-004 A12, UC-005 A11).
     */
    val periodReadOwed: Set<Long> = emptySet(),
    /**
     * Every other stored Budget, served or not, with its Budget Accounts and the time of its last read: where a Sent
     * Record's Budget Account lies, and whether its Budget was read after the send (UC-003 BR-004, BR-021).
     */
    val elsewhere: List<StoredBudget> = emptyList(),
    /**
     * The stored copy of the Budget App Transactions of the [elsewhere] Budgets (UC-003 BR-003, BR-019, BR-021): a Bank
     * Transaction is looked for under its Import Identifier in every Budget Slussen holds a copy of.
     */
    val elsewhereCopy: List<StoredBudgetAppTransaction> = emptyList(),
    /** Every stored Transfer Counterpart (`transfer_counterpart`, UC-005 BR-009, BR-010). */
    val transferCounterparts: List<StoredTransferCounterpart> = emptyList(),
    /** Whether a First Upload Matching is open (`recovery_check` without `confirmed_at`, UC-003 BR-006, BR-019). */
    val firstUploadMatchingOpen: Boolean = false,
    /**
     * Whether a First Upload Matching is open whose Comparison has not run (`compared_at` empty): no Review Decision is
     * taken then (UC-004 A12, S-B-89).
     */
    val firstUploadMatchingAwaitsComparison: Boolean = false,
    /** The name of every stored Bank by its id: what a Data Provider names for a Bank Account (`provider_bank_id`, UC-003 BR-022). */
    val bankNames: Map<Long, String> = emptyMap(),
)

/**
 * A Transaction Status that O-5 changed, for the Decision Journal (UC-003 step 6): [storedBankTransaction] is the id of the
 * stored Bank Transaction; [from] is null when it was not compared yet.
 */
data class StatusChange(
    val storedBankTransaction: Long,
    val bankAccountId: Long,
    val importIdentifier: String,
    val from: TransactionStatus?,
    val to: TransactionStatus,
)

/** O-5 `ComparisonStore.applyComparison` (ADR-002 §3) and the Comparison-pending marker (ADR-007 §3a). */
interface ComparisonStore {
    /** Whether a Comparison's read is stored (O-4) and its conclusions are not (O-5). */
    suspend fun comparisonPending(): Boolean

    /**
     * O-5, all or nothing: reads the [ComparisonData] of [budgetIds] from storage, computes the Transaction Statuses and
     * the Transfers with [conclude] (the core's rules, applied inside the transaction to what is stored), writes every
     * status that changed, removes each Transfer whose Transfer Decision the conclusions drop and releases its Transfer
     * Legs (UC-005 BR-015), stores each Transfer that holds with the decision Proposed and its Transfer Legs'
     * `transfer_id`, releases the Transfer Legs of every stored Proposed Transfer that no longer holds and removes it,
     * gives each Bank Transaction that joins a Transfer the Operator decided on that Transfer's `transfer_id` (UC-005
     * BR-005), writes each Sent Record the conclusions settle (UC-003 BR-017) and each Transfer Counterpart they
     * reconcile, fills `recovery_check.compared_at` of every open First Upload Matching that has none with
     * [firstUploadMatchingComparedAt] when it is given (UC-003 BR-019), and clears `comparison_pending`. A Transfer the
     * Operator decided on is changed in no other way here. Returns the status changes.
     */
    suspend fun applyComparison(
        budgetIds: Set<Long>,
        firstUploadMatchingComparedAt: Instant?,
        conclude: (ComparisonData) -> ComparisonConclusions,
    ): List<StatusChange>

    /** [applyComparison] that records nothing for First Upload Matching: every conclusion that is not a Comparison reading every listed Budget. */
    suspend fun applyComparison(budgetIds: Set<Long>, conclude: (ComparisonData) -> ComparisonConclusions): List<StatusChange> =
        applyComparison(budgetIds, null, conclude)

    /** Every stored Sent Record, for step 1 of UC-003: which Budgets a Comparison reads. */
    suspend fun sentRecords(): List<StoredSentRecord>

    /**
     * The [ComparisonData] of [budgetIds] exactly as O-5 reads it, in one transaction, for the screens that show why a
     * Bank Transaction has its Transaction Status (UC-008 step 5); nothing is written.
     */
    suspend fun comparisonDataOf(budgetIds: Set<Long>): ComparisonData
}
