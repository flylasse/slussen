package slussen.core.port

import slussen.core.consent.ConsentNotEnded

import java.time.Instant

/** How this start began (ADR-002 §6). */
enum class StartKind { Normal, NewInstallation, RestoredBackup, LastGoodCopy }

/** The three stored parts of ADR-002 §1, named for the Operator in ADR-002 §8. */
enum class StoredPart {
    /** `slussen.db`: stored transactions, decisions and settings; holds all Decision-Critical Data. */
    TransactionsDecisionsAndSettings,

    /** `device.db`: service credentials, Bank Consents and Offered Bank Accounts. */
    CredentialsConsentsAndOfferedBankAccounts,

    /** `journal.db`: the Decision Journal. */
    DecisionJournal,
}

/** A part that could not be read at this start, and what Slussen started it from instead (UC-008 A1). */
data class UnreadablePart(val part: StoredPart, val startedFromLastGoodCopy: Boolean)

/** The result of the start sequence of ADR-002 §6, reported by `:persistence` (ADR-001 §3). */
interface StartState {
    val startKind: StartKind
    val unreadableParts: List<UnreadablePart>

    /** What this start read from the record of a Start Over it finished (ADR-002 §3 O-17 step 6), or null for any other start. */
    val startOver: StartOverRecord? get() = null

    /** This start finished a Start Over (UC-010 A12, ADR-002 §3 O-17): the start of a new installation. */
    val startedOver: Boolean get() = startOver != null
}

/**
 * The Banks a Start Over recorded with itself (ADR-002 §3 O-17 steps 2, 6): [notEnded] null when the list could not be
 * read, and [complete] false when an entry was left out or could not be read. [noneStored]: no Bank Consent was stored.
 */
data class StartOverRecord(val notEnded: List<ConsentNotEnded>?, val complete: Boolean, val noneStored: Boolean = false)

/** The size of the data Slussen includes in device backups, and the limit Android sets (ADR-002 §5, C-015). */
interface BackupSizeMonitor {
    /** The size of everything that is backed up: `slussen.db` only. */
    fun backedUpBytes(): Long

    /** Android's Auto Backup limit, 25 MB (C-015); a number Android sets, not Slussen. */
    val limitBytes: Long
}

/**
 * The `Values:` of `FIRST_UPLOAD_MATCHING.cause` (stored in the table `recovery_check`, ADR-002 §2), which decides the
 * reason shown for First Upload Matching (UC-008 BR-009).
 */
enum class FirstUploadMatchingCause(val text: String) {
    LastGoodCopy("Last Good Copy"),
    RestoredBackup("Restored Backup"),
    NewInstallation("New Installation"),

    /** UC-010 step 5, S-B-104: a change made the read period longer while no First Upload Matching was open; never a start. */
    ReadPeriodLengthened("Read Period Lengthened"),
}

/** `FIRST_UPLOAD_MATCHING` (entity model) as stored. */
data class StoredFirstUploadMatching(
    val id: Long,
    val cause: FirstUploadMatchingCause,
    val openedAt: Instant,
    val comparedAt: Instant?,
    val confirmedAt: Instant?,
)

/** What O-12 `confirmChecks` came to (UC-008 A9 step 4, BR-009). */
sealed interface ChecksConfirmed {
    /** Every open First Upload Matching, [checks] as they were, now has `confirmed_at`. */
    data class Confirmed(val checks: List<StoredFirstUploadMatching>) : ChecksConfirmed

    /** One open First Upload Matching has no `compared_at`: none is confirmed (UC-003 BR-019). */
    data object NotCompared : ChecksConfirmed

    /** None is open. */
    data object NoneOpen : ChecksConfirmed

    /** [count] Bank Transactions of mapped Bank Accounts that are not Retired Accounts have no status: none is confirmed (UC-008 BR-009). */
    data class NotEveryTransactionCompared(val count: Int) : ChecksConfirmed
}

/** The First Upload Matchings (ADR-002 §3, O-12). The start sequence of `:persistence` opens them (ADR-002 §6). */
interface FirstUploadMatchingStore {
    /** Every First Upload Matching without `confirmed_at`, oldest first. */
    suspend fun openChecks(): List<StoredFirstUploadMatching>

    /**
     * O-12 `openCheck` (ADR-002 §6 step 5), in one transaction: a First Upload Matching with [cause] opened at [at], the
     * coordinator's mode reset, and every `budget_read_state` row deleted, so that the next read of every Budget is a
     * first read over the read period (UC-003 BR-016); the stored copy is kept.
     */
    suspend fun openCheck(cause: FirstUploadMatchingCause, at: Instant)

    /**
     * O-12 `confirmChecks` (UC-008 A9 step 4, BR-009), all or nothing: every open First Upload Matching confirmed at [at]
     * when each has `compared_at`, else none; with them, `period_read_owed` cleared on every Budget not served, which owes
     * no read of its read period once First Upload Matching is confirmed (review C3), and `state_version` raised.
     */
    suspend fun confirmChecks(at: Instant): ChecksConfirmed
}

/** The coordinator's mode, kept in `coordinator_state` so that a restart sees it (ADR-007 §2). */
enum class CoordinatorMode { Normal, PlanOpen, Uploading }

/**
 * Reads the coordinator's mode and keeps the deferral of a Scheduled Fetch (ADR-002 §2, `coordinator_state`;
 * ADR-007 §2, §8).
 */
interface CoordinatorStore {
    suspend fun mode(): CoordinatorMode

    /**
     * `coordinator_state.upload_plan_id`: the Upload Plan the mode Plan Open or Uploading is for, null in Normal (ADR-007
     * §2: a confirmation, cancel or leave is admitted for that plan only).
     */
    suspend fun openPlanId(): Long?

    /**
     * `scheduled_fetch_deferred`: a Scheduled Fetch fell due while an Upload Plan awaited confirmation or its Upload was
     * written, and no Scheduled Fetch has started since (UC-001 BR-013).
     */
    suspend fun scheduledFetchDeferred(): Boolean

    /** Sets `scheduled_fetch_deferred`; one flag however many Scheduled Fetches fall due meanwhile (UC-001 BR-013). */
    suspend fun deferScheduledFetch()

    /**
     * Records the start of a Scheduled Fetch: in one storage transaction, clears `scheduled_fetch_deferred` and returns
     * whether it was set, so that an ended process neither loses a deferral nor runs it twice (ADR-007 §2, §8).
     */
    suspend fun recordScheduledFetchStart(): Boolean
}
