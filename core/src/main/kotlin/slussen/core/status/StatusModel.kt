package slussen.core.status

import slussen.core.comparison.BudgetReadFailure
import slussen.core.credential.CredentialStatusReader
import slussen.core.fetch.AccessLimitHeld
import slussen.core.fetch.BalanceInOtherCurrency
import slussen.core.firstupload.FirstUploadMatchingNotice
import slussen.core.journal.DecisionJournal
import slussen.core.port.BackupSizeMonitor
import slussen.core.port.BankAccountType
import slussen.core.port.ConnectionStore
import slussen.core.port.FetchOutcome
import slussen.core.port.FetchResultOutcome
import slussen.core.port.ImportStatusStore
import slussen.core.port.OperatorSettingsStore
import slussen.core.port.ProviderRequestStore
import slussen.core.port.StartState
import slussen.core.port.StartedBy
import slussen.core.port.StoredDataProvider
import slussen.core.port.StoredFileFormat
import slussen.core.port.StoredPart
import slussen.core.port.TransactionFileOutcome
import slussen.core.settings.NextThing
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

/** The Blocked Reasons of UC-008 BR-006. */
enum class BlockedReason {
    MissingBankConsent,
    ExpiredBankConsent,
    UnrecognisedBankAccount,
    WaitingForProvider,
    FailedFetch,
    RequestLimitReached,
    AccessLimitReached,
    CredentialsRefused,
    CredentialsMissing,
    CurrencyMismatch,
    UploadsWaitForFirstUploadMatching,

    /** UC-001 A19: "not delivered by the Data Provider". */
    NotDelivered,

    /** UC-001 A20: "the Bank's sign-in at the Data Provider needs you". */
    SignInNeeded,

    /** UC-008 BR-006 (S-B-88): the Budget App's latest list of Budgets no longer holds this Budget; nothing of it is read or sent. */
    BudgetNoLongerInBudgetApp,

    /** UC-008 BR-006 (S-B-100): the Bank Account has no identifier key, so nothing of it is uploaded. */
    NoImportIdentifierKey,
}

/** The action that removes a Blocked Reason (UC-008 BR-006, A6). */
enum class Remedy {
    /** Grant Bank Consent (UC-007). */
    GrantBankConsent,

    /** Confirm or identify the Bank Account (UC-009). */
    IdentifyBankAccount,

    /** No action: the reason ends at the time given with it. */
    WaitUntilItEnds,

    /** Fetch again (UC-001). */
    FetchAgain,

    /** Enter the credentials (UC-014). */
    EnterCredentials,

    /** Move the Account Mapping (UC-009 A8). */
    MoveAccountMapping,

    /** "Start First Upload Matching": compare with the Budget App and confirm (BR-006, BR-009, A9). */
    StartFirstUploadMatching,

    /** UC-001 A20: sign in to the Bank again at the Data Provider, then fetch again. */
    SignInAtDataProvider,

    /** UC-008 BR-006, UC-010 A12: Start Over, which gives every Bank Account an identifier key. */
    StartOver,
}

/**
 * One Blocked Reason of a Source, a Bank Account or a Budget, with its remedy and the time it ends or happened, and the
 * Data Provider it names when its words name one (UC-001 A19, A20).
 */
data class Blocked(
    val reason: BlockedReason,
    val remedy: Remedy,
    val at: Instant?,
    val subject: String,
    val dataProviderName: String? = null,
    /**
     * For an expired Bank Consent: true when the Bank refused it before its reported expiry, [at] then being the time of
     * the refusal (UC-008 BR-006, UC-001 A9); false for an ordinary expiry and every other Blocked Reason.
     */
    val refusedByBank: Boolean = false,
    /**
     * For a reached access limit (UC-001 A13, BR-012): which read waits, its transactions, its balance or both, each with
     * the time it is free again; null for every other Blocked Reason.
     */
    val accessLimit: AccessLimitHeld? = null,
)

/** Source Health: only the outcome of the last Fetch or Transaction File import (BR-003). */
sealed interface SourceHealth {
    data class FetchHealth(val outcome: FetchOutcome, val at: Instant, val startedBy: StartedBy) : SourceHealth

    data class BankAccountFetchHealth(val outcome: FetchResultOutcome, val at: Instant, val startedBy: StartedBy) :
        SourceHealth

    /**
     * UC-002 BR-006: the outcome of the last Transaction File import with its time; [delivered] the Bank Transactions an
     * imported file delivered (UC-002 step 7), [rejectionReason] the reason a rejected file was recorded with.
     */
    data class FileImportHealth(
        val outcome: TransactionFileOutcome,
        val at: Instant,
        val delivered: Int = 0,
        val rejectionReason: String? = null,
    ) : SourceHealth

    /** No Fetch or import yet. */
    data object NoneYet : SourceHealth
}

/** How each Account Balance compares with its Budget Account (BR-004, BR-005, A2, A3, A4). */
sealed interface BalanceComparison {
    /** BR-005: the Account Balance minus the Budget Account's balance, with the time each was read. */
    data class Compared(
        val accountBalance: Amount,
        val budgetAccountBalance: Amount,
        val difference: Amount,
        val accountBalanceReadAt: Instant,
        val budgetAccountBalanceReadAt: Instant,
        /** S-B-139: the date the Data Provider gave instead of a time; shown in place of [accountBalanceReadAt]. */
        val accountBalanceReportedOn: LocalDate? = null,
    ) : BalanceComparison

    /**
     * A2: older than the outdated-balance limit; the difference is hidden. A newer one comes with a Fetch of
     * [dataProviderName], the Data Provider that reports the Account Balance (UX-24).
     */
    data class Outdated(
        val accountBalance: Amount,
        val budgetAccountBalance: Amount?,
        val accountBalanceReadAt: Instant,
        val budgetAccountBalanceReadAt: Instant? = null,
        val dataProviderName: String? = null,
        val accountBalanceReportedOn: LocalDate? = null,
    ) : BalanceComparison

    /** A3: the Bank Account's currency differs from its Budget's; the difference is hidden. */
    data class CurrencyMismatch(val bankAccountCurrency: CurrencyCode, val budgetCurrency: CurrencyCode) : BalanceComparison

    /** A4: which balance is not known; no difference. The one that is known keeps the time it was reported or read (BR-005). */
    data class NotKnown(
        val accountBalanceKnown: Boolean,
        val budgetAccountBalanceKnown: Boolean,
        val accountBalance: Amount?,
        val budgetAccountBalance: Amount?,
        val accountBalanceReadAt: Instant? = null,
        val budgetAccountBalanceReadAt: Instant? = null,
        val accountBalanceReportedOn: LocalDate? = null,
    ) : BalanceComparison
}

/** The Bank Transactions not yet uploaded: Eligible Transactions and those waiting for a decision (BR-003). */
data class NotYetUploaded(val eligible: Int, val waitingForDecision: Int)

/** One Bank Account of the selected Budget (steps 5-8). */
data class BankAccountStatus(
    val bankAccountId: Long,
    val name: String,
    val type: BankAccountType,
    val health: SourceHealth,
    val freshness: Instant?,
    val notYetUploaded: NotYetUploaded,
    val balance: BalanceComparison,
    val blocked: List<Blocked>,
    /** The Data Provider that fetches the Bank Account, whose Fetch removes a failed Fetch (BR-006, A6); null for a file-imported one. */
    val dataProviderId: Long?,
    /** UC-001 A21: the balance its last Fetch reported in another currency and did not store, or null. */
    val balanceInOtherCurrency: BalanceInOtherCurrency? = null,
    /** UC-003 A1, S-T-08: its Bank Transactions stored since its Budget's last successful read, without a Transaction Status. */
    val notComparedYet: Int = 0,
    /** The File Format whose Transaction Files bring its transactions (UC-002); null for one a Data Provider fetches. */
    val fileFormatId: Long? = null,
    /** BR-013: the name of its Budget Account in the Budget App. */
    val budgetAccountName: String = "",
    /** BR-013: its stored Account Balance, also while the difference is hidden or cannot be shown (A2, A3); null when none is known (A4). */
    val accountBalance: AccountBalanceShown? = null,
    /** BR-013: the start of the Fetch that brought its Account Balance; null while none did, or while that Fetch is no longer stored. */
    val checkedAt: Instant? = null,
)

/** One stored Account Balance as the balance list and the copied text show it (UC-008 BR-004, BR-013; UC-015 BR-001). */
data class AccountBalanceShown(
    val amount: Amount,
    val currency: CurrencyCode,
    val reportedAt: Instant,
    /** S-B-139: the date the Data Provider gave instead of a time; shown in place of [reportedAt]. */
    val reportedOn: LocalDate?,
    /** BR-004: older than the outdated-balance limit. */
    val outdated: Boolean,
    /** A3: in another currency than its Budget's. */
    val currencyMismatch: Boolean,
)

/** One Source of the selected Budget (steps 5-6). */
data class SourceStatus(
    val name: String,
    val isFileFormat: Boolean,
    val health: SourceHealth,
    val freshness: Instant?,
    val notYetUploaded: NotYetUploaded,
    val blocked: List<Blocked>,
    /** A Data Provider that reports only the Account Balance of the Budget's file-imported Bank Accounts (UC-001 BR-011). */
    val balanceOnly: Boolean = false,
    /** The File Format of a Transaction File Source, whose Bank Accounts of this Budget import from it (UC-002 step 1); null for a Data Provider. */
    val fileFormatId: Long? = null,
    /** The Data Provider; null for a Transaction File Source. */
    val dataProviderId: Long? = null,
)

/** The overview line of one Budget: counts and blocked states only (step 1, BR-007). */
data class BudgetSummary(
    val budgetId: Long,
    val name: String,
    val currency: CurrencyCode,
    val notYetUploaded: NotYetUploaded,
    val blocked: List<Blocked>,
    val lastReadAt: Instant?,
    /** UC-008 A9 step 2: its Bank Transactions the Budget App already holds (Already In Budget App). */
    val alreadyInBudgetApp: Int = 0,
    /** UC-003 A1 step 2, step 7: when its Transaction Statuses were given, and a read that failed since. */
    val statusesAsOf: StatusesAsOf = StatusesAsOf.NothingToCompare,
    /** UC-003 A1, S-T-08: its Bank Transactions not compared yet, counted neither as Eligible nor as waiting. */
    val notComparedYet: Int = 0,
    /**
     * UC-014 BR-005, UC-003 A2: credentials missing or credentials refused when the Budget App cannot be read for want of
     * credentials, so that entering them is the next action before a read; null while they are accepted.
     */
    val budgetAppCredentials: BlockedReason? = null,
    /**
     * UC-003 BR-016, UC-010 step 5: the Budget owes a read of its read period, because the read period became longer or
     * the Budget gained a Budget Account, so Slussen's copy of the Budget App lacks transactions of it: its statuses stay
     * as the latest Comparison that read it left them, and that read gives them again (`budget.html#period-read-owed`).
     */
    val periodReadOwed: Boolean = false,
)

/** When the Transaction Statuses of one Budget were given (UC-003 step 7, A1 step 2). */
sealed interface StatusesAsOf {
    /** No Bank Account of the Budget is compared: there is nothing to read the Budget App for. */
    data object NothingToCompare : StatusesAsOf

    /** No read of the Budget has succeeded yet; its Bank Transactions are not compared yet. [failedRead] since, or null. */
    data class NotReadYet(val failedRead: BudgetReadFailure?) : StatusesAsOf

    /** The statuses come from the last successful read at [readAt]; [failedRead] is a read that failed since, or null. */
    data class LastRead(val readAt: Instant, val failedRead: BudgetReadFailure?) : StatusesAsOf
}

/**
 * The line of the Budget App on the Overview (FR-040, UC-003 A1): the latest successful read of any Budget, the
 * Budgets whose read failed since their last successful one, and when the latest of those failed.
 */
data class BudgetAppRead(val lastReadAt: Instant?, val notRead: List<String>, val failedAt: Instant?)

/** A Bank Consent that expires within the consent warning lead time (step 2, BR-002), with its renew action. */
data class ExpiringBankConsent(
    val bankName: String,
    val dataProviderName: String,
    val expiresAt: Instant,
    /** The Bank and Data Provider of the Bank Consent, for the renew action (UC-007 BR-003). */
    val bankId: Long = 0,
    val dataProviderId: Long = 0,
)

/** A7, BR-010: the backed-up data nears Android's backup limit. */
data class BackupWarning(val backedUpBytes: Long, val limitBytes: Long)

/** A1: a stored part that could not be read, and what Slussen started from instead. */
data class UnreadableNotice(val part: StoredPart, val startedFromLastGoodCopy: Boolean)

/** What opening Slussen shows (steps 1-3, A1, A7, A8). */
data class Overview(
    val unreadable: List<UnreadableNotice>,
    /** A8, BR-009: Uploads wait for First Upload Matching; null while none is open. */
    val firstUploadMatching: FirstUploadMatchingNotice?,
    val backupWarning: BackupWarning?,
    val expiringBankConsents: List<ExpiringBankConsent>,
    val budgets: List<BudgetSummary>,
    /** A10: no Bank Account is added yet. */
    val noBankAccountAdded: Boolean,
    val budgetAppName: String,
    /** A10, BR-011: while no Bank Account is added, the one card that leads to Settings, with the next thing to do; else null. */
    val firstRun: FirstRunCard? = null,
    /** FR-040, UC-003 A1: when the Budget App was last read, and which Budgets were not. */
    val budgetAppRead: BudgetAppRead = BudgetAppRead(null, emptyList(), null),
    /** UC-001 BR-014: the stored Fetch Schedule, so that the question about notifications is asked only while it is above 0. */
    val fetchSchedule: Int = 0,
)

/** A10, BR-011: the only card shown while no Bank Account is added; it leads to Settings and names [next] (UC-013 BR-008). */
data class FirstRunCard(val next: NextThing?)

/**
 * BR-003 (`budget.html#sent-before-the-move`): the Outcome Unknown sends counted in this Budget whose Bank Account
 * [name] is no longer mapped into it, but into the Budget [mappedInto], or into none when it is null.
 */
data class SentBeforeTheMove(val bankAccountId: Long, val name: String, val mappedInto: String?, val notYetUploaded: NotYetUploaded)

/** The workspace of one Budget (steps 4-8, BR-007). */
data class BudgetWorkspace(
    val summary: BudgetSummary,
    val sources: List<SourceStatus>,
    val bankAccounts: List<BankAccountStatus>,
    /** A8, BR-009 (`budget.html#recovery-blocked`): Uploads of this Budget wait for First Upload Matching; null while none is open. */
    val firstUploadMatching: FirstUploadMatchingNotice?,
    val budgetAppName: String,
    /** BR-003: what is counted in this Budget and on no line of its [bankAccounts]. */
    val sentBeforeTheMove: List<SentBeforeTheMove> = emptyList(),
    /** BR-013: when the [bankAccounts] were last checked, the shared time above their list; null while no Fetch brought an Account Balance. */
    val checkedAt: Instant? = null,
)

/** One Bank Account of a served Budget (steps 5-8), with its Budget's [summary] and the name of its Source. */
data class BankAccountInBudget(val summary: BudgetSummary, val status: BankAccountStatus, val sourceName: String?)
