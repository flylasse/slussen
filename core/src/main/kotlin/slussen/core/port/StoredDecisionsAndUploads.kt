package slussen.core.port

import slussen.pluginapi.value.Amount
import java.time.Instant

/** The `Values:` of `REVIEW_DECISION.choice`: what the Operator decided for a doubtful Bank Transaction (UC-004). */
enum class ReviewChoice(val text: String) {
    AlreadyPresent("Already Present"),
    ImportAnyway("Import Anyway"),
    Defer("Defer"),
    ReUpload("Re-upload"),
}

/** The `Values:` of `UPLOAD_PLAN.state`: where an Upload Plan stands (UC-006). */
enum class UploadPlanState(val text: String) {
    AwaitingConfirmation("Awaiting Confirmation"),
    Confirmed("Confirmed"),
    Cancelled("Cancelled"),
    Expired("Expired"),
    ChangedBeforeWriting("Changed Before Writing"),
}

/** The `Values:` of `ELIGIBLE_TRANSACTION.upload_kind`: how an Eligible Transaction is written (UC-006). */
enum class UploadKind(val text: String) {
    New("New"),
    MatchForTypedEntry("Match For Typed Entry"),
    LinkedTransfer("Linked Transfer"),
}

/** The `Values:` of `SENT_RECORD.outcome`: what the Budget App confirmed of one send (UC-006). */
enum class SentRecordOutcome(val text: String) {
    NotYetKnown("Not Yet Known"),
    Written("Written"),
    AlreadyPresent("Already Present"),
    Rejected("Rejected"),
    Unknown("Unknown"),

    /**
     * UC-004 A13 (S-B-88): the Operator answered "It is in the Budget App" for a send whose outcome was not known; it
     * counts by its Sent Record whatever a read of the Budget App shows, and is never sent again.
     */
    OperatorConfirmed("Operator Confirmed"),

    /**
     * UC-004 A13 (S-B-91): the Operator answered "It is not" for a send whose outcome was not known: settled, read no
     * more, counted in no lock and for no Transfer Counterpart; the Bank Transaction counts it as no send.
     */
    OperatorSetAside("Operator Set Aside"),
}

/** The `Values:` of `TRANSFER_COUNTERPART.state`: where a Transfer Counterpart stands (UC-005, UC-006). */
enum class TransferCounterpartState(val text: String) {
    Uncleared("Uncleared"),
    Cleared("Cleared"),
    ChangedInBudgetApp("Changed In Budget App"),
}

/**
 * The Budget App Transaction an Already Present decision names (UC-004 BR-002), as `REVIEW_DECISION` keeps it: its
 * identifier in the Budget App, the Budget Account that held it and its amount when the Operator decided, so that UC-003
 * BR-009 can recheck the decision.
 */
data class ChosenBudgetAppTransaction(val budgetAppReference: String, val budgetAccountId: Long, val amount: Amount)

/**
 * `REVIEW_DECISION` (entity model) as stored: the Operator's current choice for the Bank Transaction
 * [storedBankTransaction]. [chosen] is filled exactly when [choice] is Already Present.
 */
data class StoredReviewDecision(
    val storedBankTransaction: Long,
    val choice: ReviewChoice,
    val chosen: ChosenBudgetAppTransaction?,
    /** The time the Operator made or last changed the decision. */
    val decidedAt: Instant,
    /**
     * UC-004 BR-006 (S-B-89): for an Import Anyway decided against a reason that says never New, the Budget App
     * Transaction that reason rested on (`chosen_budget_app_reference`); null otherwise.
     */
    val ruledOn: String? = null,
)

/**
 * `SENT_RECORD` (entity model) as stored: that Slussen sent the Bank Transaction [storedBankTransaction] to
 * [budgetAccountId], as a linked transfer ([sentAsTransfer]) or as an ordinary transaction, under [importIdentifier] and
 * [occurrence], recorded at [sentAt], and what the Budget App confirmed of it ([outcome], [budgetAppReference]). The
 * Uploads that write Sent Records come with their own phases; until then a test plants them.
 */
data class StoredSentRecord(
    val storedBankTransaction: Long,
    val budgetAccountId: Long,
    val sentAsTransfer: Boolean,
    val outcome: SentRecordOutcome,
    /**
     * `import_identifier`, never empty in storage. Null only for a record a test plants for a first send (`occurrence`
     * 0), whose Import Identifier is its Bank Transaction's own (entity model `SENT_RECORD`).
     */
    val importIdentifier: String? = null,
    /** `occurrence`: 0 for the first send, raised by one for each Re-upload (ADR-008 §5). */
    val occurrence: Int = 0,
    /**
     * `sent_at`, never empty in storage. Null only for a record a test plants without it, which no read counts as made
     * after the send (UC-003 BR-004): the conservative side.
     */
    val sentAt: Instant? = null,
    /** `budget_app_reference`: the Budget App's identifier of the created transaction, empty until it is confirmed. */
    val budgetAppReference: String? = null,
    /** `id`; 0 only for a record a test plants without one. */
    val id: Long = 0,
    /**
     * `upload_plan_id`: the Upload Plan that last sent it, whose linked-transfer line names the other Budget Account of a
     * send made as a linked transfer (ADR-007 §4); null only for a record a test plants without one.
     */
    val uploadPlanId: Long? = null,
)

/** `TRANSFER_COUNTERPART` (entity model) as stored: the other side the Budget App created for the send [sentRecordId]. */
data class StoredTransferCounterpart(
    val id: Long,
    val sentRecordId: Long,
    val budgetAccountId: Long,
    val budgetAppReference: String,
    val state: TransferCounterpartState,
    val clearedAt: Instant?,
    /** `settled_by_bank_transaction_id`: the Bank Transaction of the other side whose arrival settled it (UC-005 BR-010). */
    val settledByBankTransaction: Long?,
)

/**
 * UC-003 BR-017, A6: the stored Sent Record [record] settled from the stored copy, as O-5 writes it: its [outcome]
 * becomes Written (it was not yet known, unknown or Rejected), or stays Already Present, with the Budget App's
 * identifier [budgetAppReference] of the transaction its Budget Account holds under its Import Identifier.
 */
data class SentRecordSettled(
    val record: StoredSentRecord,
    val outcome: SentRecordOutcome,
    val budgetAppReference: String,
    /** UC-003 BR-017 (S-B-90): the Budget Account a present transaction holding its Import Identifier lies in, when not the record's own; null otherwise. */
    val budgetAccountId: Long? = null,
)

/**
 * A Transfer Counterpart as O-5 reconciles it from the stored links (ADR-001 §4.2.3, ADR-002 §3 O-5, UC-003 BR-017,
 * UC-005 BR-009, BR-010): [existing] is the stored one it replaces, null for one recorded now.
 */
data class TransferCounterpartToStore(
    val existing: Long?,
    val sentRecordId: Long,
    val budgetAccountId: Long,
    val budgetAppReference: String,
    val state: TransferCounterpartState,
    val clearedAt: Instant?,
    val settledByBankTransaction: Long?,
)
