package slussen.core.comparison

import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BudgetAppTransactionState
import slussen.core.port.ComparisonData
import slussen.core.port.EnteredBy
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.SentRecordSettled
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredBudget
import slussen.core.port.StoredBudgetAppTransaction
import slussen.core.port.StoredReviewDecision
import slussen.core.port.StoredSentRecord
import slussen.core.port.TransactionStatus
import slussen.core.port.StoredTransferCounterpart
import slussen.core.port.TransferCounterpartState
import slussen.core.transfer.CounterpartStanding
import java.time.Instant

/** The reasons that say a Bank Transaction is never New (UC-003 BR-001, UC-004 BR-006; S-B-89), each shown as the reason. */
enum class NeverNewKind {
    /** UC-003 BR-003: its Import Identifier is held only in another Budget Account. */
    HeldElsewhere,

    /** UC-003 BR-008: it resembles an Import of Slussen's own that no Bank Transaction and no Sent Record holds, or one in a form not supported. */
    UnknownOwnImport,

    /** UC-005 BR-010: it could be a side not settled of a Transfer. */
    SideNotSettled,

    /** UC-003 BR-006: it matches a Typed Entry while a First Upload Matching is open. */
    TypedEntryWhileMatching,
}

/** One reason that says never New, with the Budget App Transactions it rests on (none for a side whose counterpart is not in the copy). */
data class NeverNewReason(val kind: NeverNewKind, val restsOn: List<StoredBudgetAppTransaction>)

/** What the next Re-upload of a Bank Transaction sends (ADR-008 §5, UC-004 BR-003). */
sealed interface ReUploadOccurrence {
    /** The occurrence to send, with its Import Identifier; it is free in every Budget Account Slussen holds a copy of. */
    data class Next(val occurrence: Int, val importIdentifier: String) : ReUploadOccurrence

    /** A present Budget App Transaction holds the Import Identifier of the occurrence it would send: it was made already, and nothing is sent. */
    data object UsedUp : ReUploadOccurrence
}

/** Whether a send whose outcome is not known can be sent again (UC-006 BR-007, UC-004 A10, A13), from stored data. */
enum class UnknownRetry {
    /** Retried on its own, under the same Import Identifier to the same Budget Account, in a plan of that Budget only (BR-017). */
    Retried,

    /** The Budget App does not refuse a reused Import Identifier: it waits for the Operator's Review Decision (UC-004 A10, BR-008). */
    WaitsForDecision,

    /** Its Sent Record's Budget is not served, or the Budget App no longer lists its Budget Account (UC-004 A13). */
    CannotBeRetried,
}

/**
 * The stored data the rules of the Sent Records read in one conclusion (UC-003 BR-001, BR-003, BR-004, BR-017, BR-021):
 * every stored Budget with the time of its last read, the stored copy of every Budget, and the Sent Records as the stored
 * copy settles them ([settled], BR-017), each Bank Transaction's own. Built once from [data]; pure.
 */
class SentGround(val data: ComparisonData) {
    /** Every stored Budget, the compared ones and the others. */
    val budgets: List<StoredBudget> = (data.budgets + data.elsewhere).distinctBy { it.id }
    private val budgetOfAccount: Map<Long, StoredBudget> = budgets.flatMap { budget -> budget.budgetAccounts.map { it.id to budget } }.toMap()

    /** The stored copy of every Budget Slussen holds one of. */
    val copy: List<StoredBudgetAppTransaction> = (data.budgetAppTransactions + data.elsewhereCopy).distinctBy { it.id }
    private val byIdentifier: Map<String, List<StoredBudgetAppTransaction>> = copy.filter { it.importIdentifier != null }.groupBy { it.importIdentifier!! }
    private val byReference: Map<String, StoredBudgetAppTransaction> = copy.associateBy { it.budgetAppReference }
    private val matches = BudgetAppMatches(copy)
    private val transactions: Map<Long, StoredBankTransaction> = data.bankTransactions.associateBy { it.id }

    /** UC-004 BR-006: the Budget App Transaction each Bank Transaction's Import Anyway keeps, by the Bank Transaction. */
    private val keptByImportAnyway: Map<Long, String> = data.reviewDecisions
        .filter { it.choice == ReviewChoice.ImportAnyway && it.ruledOn != null }
        .associate { it.storedBankTransaction to it.ruledOn!! }

    /** Entity model `SENT_RECORD`: the Sent Record that holds each Budget Account and Import Identifier, which no other may hold. */
    private val heldBySentRecord: Map<Pair<Long, String>, Long> = data.sentRecords
        .mapNotNull { record -> identifierOf(record)?.let { (record.budgetAccountId to it) to record.id } }
        .toMap()

    /** BR-017, A6: the stored Sent Records that the copy settles, as O-5 writes them. */
    val settled: List<SentRecordSettled> = data.sentRecords.mapNotNull(::settle)

    /** Every stored Sent Record as the copy settles it: what the rules of this conclusion read. */
    val records: List<StoredSentRecord> = settled.associateBy { it.record }.let { byRecord ->
        data.sentRecords.map { record ->
            byRecord[record]?.let { record.copy(outcome = it.outcome, budgetAppReference = it.budgetAppReference, budgetAccountId = it.budgetAccountId ?: record.budgetAccountId) } ?: record
        }
    }
    private val recordsOf: Map<Long, List<StoredSentRecord>> = records.groupBy { it.storedBankTransaction }
    private val sentIdentifiers: Set<String> = records.mapNotNull(::identifierOf).toSet()
    private val identifiers = mutableMapOf<Long, List<String>>()

    private val copyByAccount: Map<Long, List<StoredBudgetAppTransaction>> = copy.groupBy { it.budgetAccountId }
    private val transactionsByBankAccount: Map<Long, List<StoredBankTransaction>> = data.bankTransactions.groupBy { it.bankAccountId }

    /** The stored Bank Transactions of one Bank Account among the data. */
    fun transactionsOf(bankAccountId: Long): List<StoredBankTransaction> = transactionsByBankAccount[bankAccountId].orEmpty()

    /** The Budget a Budget Account lies in, among every stored one. */
    fun budgetOf(budgetAccountId: Long?): StoredBudget? = budgetAccountId?.let(budgetOfAccount::get)

    /** The stored copy of one Budget Account. */
    fun copyOf(budgetAccountId: Long?): List<StoredBudgetAppTransaction> = budgetAccountId?.let(copyByAccount::get).orEmpty()

    /** The Budget App Transaction the Budget App gave [reference], as the copy holds it. */
    fun byReference(reference: String?): StoredBudgetAppTransaction? = reference?.let(byReference::get)

    /** The Sent Records of [transaction], as the copy settles them. */
    fun recordsOf(transaction: Long): List<StoredSentRecord> = recordsOf[transaction].orEmpty()

    /** The Import Identifier [record] was sent under: its own, or, for a first send planted without one, its Bank Transaction's. */
    fun identifierOf(record: StoredSentRecord): String? =
        record.importIdentifier ?: transactions[record.storedBankTransaction]?.importIdentifier?.takeIf { record.occurrence == 0 }

    /** The Budget App Transactions of the copy that carry [importIdentifier], present first. */
    fun holding(importIdentifier: String): List<StoredBudgetAppTransaction> =
        byIdentifier[importIdentifier].orEmpty().sortedBy { it.state != BudgetAppTransactionState.Present }

    // UC-003 BR-017: A send not yet known, unknown or Rejected that its Budget Account holds becomes Written with the Budget App's identifier; an Already Present one without that identifier gets it.
    private fun settle(record: StoredSentRecord): SentRecordSettled? {
        val identifier = identifierOf(record) ?: return null
        // UC-004 BR-001: "It is in the Budget App" (A13) is kept as it is; a read neither confirms nor overturns it.
        if (record.outcome == SentRecordOutcome.OperatorConfirmed) return null
        // UC-003 BR-017: A send is never settled on the Budget App Transaction its Bank Transaction's Import Anyway keeps, the one the Operator chose to import beside (S-B-90 as amended).
        val kept = keptByImportAnyway[record.storedBankTransaction]
        val holders = holding(identifier).filter { it.budgetAppReference != kept }
        // UC-003 BR-017: nor onto a Budget Account and Import Identifier another Sent Record holds: the send then stays unsettled.
        fun free(budgetAccountId: Long) = heldBySentRecord[budgetAccountId to identifier].let { it == null || it == record.id }
        val presentInOwn = holders.firstOrNull { it.state == BudgetAppTransactionState.Present && it.budgetAccountId == record.budgetAccountId }
        // UC-003 BR-017: A present transaction of another Budget Account holding the Import Identifier of a send, when its own holds none present (the Operator moved it there by hand), settles it as Written there: never retried, never Deleted In Budget App (S-B-90).
        val moved = holders.firstOrNull { it.state == BudgetAppTransactionState.Present && it.budgetAccountId != record.budgetAccountId }.takeIf { presentInOwn == null }
        // UC-003 BR-001: What a read shows wins over "It is not" (UC-004 A13): a set-aside send found present, in its Budget Account or anywhere in the copy, is settled as Written there.
        if (record.outcome == SentRecordOutcome.OperatorSetAside) {
            val found = presentInOwn ?: moved ?: return null
            return SentRecordSettled(record, SentRecordOutcome.Written, found.budgetAppReference, found.budgetAccountId).takeIf { free(found.budgetAccountId) }
        }
        if (moved != null) return SentRecordSettled(record, SentRecordOutcome.Written, moved.budgetAppReference, moved.budgetAccountId).takeIf { free(moved.budgetAccountId) }
        val held = holders.firstOrNull { it.budgetAccountId == record.budgetAccountId } ?: return null
        return when (record.outcome) {
            SentRecordOutcome.NotYetKnown, SentRecordOutcome.Unknown, SentRecordOutcome.Rejected ->
                SentRecordSettled(record, SentRecordOutcome.Written, held.budgetAppReference)
            SentRecordOutcome.AlreadyPresent -> if (record.budgetAppReference == null) SentRecordSettled(record, SentRecordOutcome.AlreadyPresent, held.budgetAppReference) else null
            // UC-004 BR-001: The Operator's word (A13) is kept as it is; a read neither confirms nor overturns it.
            SentRecordOutcome.Written, SentRecordOutcome.OperatorConfirmed, SentRecordOutcome.OperatorSetAside -> null
        }
    }

    // UC-003 BR-001: A transaction is looked for under its Import Identifier and that of each Re-upload of it, up to the first occurrence that neither a Sent Record nor the stored copy holds (ADR-008 §5).
    /** Every Import Identifier of [transaction]: its own, and those of its Re-uploads up to the first occurrence nothing holds. */
    fun identifiersOf(transaction: StoredBankTransaction): List<String> = identifiers.getOrPut(transaction.id) {
        val ofRecords = recordsOf(transaction.id).mapNotNull(::identifierOf).toSet()
        val walked = mutableListOf(transaction.importIdentifier)
        var occurrence = 1
        while (true) {
            val reUploaded = reUploadIdentifier(transaction.importIdentifier, occurrence)
            if (reUploaded !in ofRecords && byIdentifier[reUploaded] == null) break
            walked += reUploaded
            occurrence++
        }
        (walked + ofRecords).distinct()
    }

    // UC-003 BR-004: A send is concluded deleted only from a read of its Budget Account's Budget made after the send.
    /** Whether a read of [record]'s Budget was made after it was sent: `last_read_at` later than `sent_at`. */
    fun readAfter(record: StoredSentRecord): Boolean {
        val sentAt = record.sentAt ?: return false
        return budgetOf(record.budgetAccountId)?.lastReadAt?.isAfter(sentAt) == true
    }

    // UC-003 BR-008: A Slussen Import is known when a Bank Transaction of a Bank Account mapped to its Budget Account, or a Sent Record, holds its Import Identifier.
    /** Whether [importIdentifier] is held by one of [ofBankAccount], the Bank Transactions of the Bank Account mapped to its Budget Account, or by a Sent Record. */
    fun known(importIdentifier: String, ofBankAccount: List<StoredBankTransaction>): Boolean =
        importIdentifier in sentIdentifiers || ofBankAccount.any { importIdentifier in identifiersOf(it) }

    /** The Re-upload decision of [transaction] is not used up by the send it caused (UC-004 BR-003, entity model `REVIEW_DECISION`). */
    fun reUploadApplies(transaction: StoredBankTransaction, decision: StoredReviewDecision?): Boolean {
        if (decision?.choice != ReviewChoice.ReUpload) return false
        val usedBySend = recordsOf(transaction.id).any { record ->
            record.occurrence >= 1 &&
                (record.outcome == SentRecordOutcome.Written || record.outcome == SentRecordOutcome.AlreadyPresent || record.outcome == SentRecordOutcome.OperatorConfirmed) &&
                (record.sentAt == null || !record.sentAt.isBefore(decision.decidedAt))
        }
        return !usedBySend && nextReUpload(transaction) != ReUploadOccurrence.UsedUp
    }

    // UC-004 BR-003: The next occurrence skips one a Sent Record or a deleted or merged copy holds, and never one a present copy holds: that Re-upload was made already.
    /** The occurrence the next Re-upload of [transaction] sends. */
    fun nextReUpload(transaction: StoredBankTransaction): ReUploadOccurrence {
        var occurrence = (recordsOf(transaction.id).maxOfOrNull { it.occurrence } ?: 0) + 1
        while (true) {
            val reUploaded = reUploadIdentifier(transaction.importIdentifier, occurrence)
            val held = byIdentifier[reUploaded].orEmpty()
            if (held.any { it.state == BudgetAppTransactionState.Present }) return ReUploadOccurrence.UsedUp
            if (reUploaded !in sentIdentifiers && held.isEmpty()) return ReUploadOccurrence.Next(occurrence, reUploaded)
            occurrence++
        }
    }

    /** The stored Transfer Counterpart of [record], or null when none is recorded. */
    fun counterpartOf(record: StoredSentRecord): StoredTransferCounterpart? = data.transferCounterparts.firstOrNull { it.sentRecordId == record.id && record.id != 0L }

    /**
     * The Budget App Transaction [record] was sent as, in its Budget Account, as the copy holds it; of two present ones, as
     * after a match was approved, the one that holds a link (S-B-127).
     */
    fun sentAs(record: StoredSentRecord): StoredBudgetAppTransaction? =
        identifierOf(record)?.let { identifier ->
            val own = holding(identifier).filter { it.budgetAccountId == record.budgetAccountId }
            own.firstOrNull { it.state == BudgetAppTransactionState.Present && it.transferLinkReference != null } ?: own.firstOrNull()
        }

    // UC-005 BR-009: The Transfer Counterpart is Changed In Budget App when the link is gone, the other side is deleted, its amount is no longer the opposite of the leg's, or it is in another Budget Account (ADR-001 §4.2.3).
    /** The counterpart the linked send [record] created, as the copy holds it, and where it stands; [side] is the Budget Account its Transfer names for that side. */
    fun counterpartStanding(record: StoredSentRecord, side: Long?): Pair<StoredBudgetAppTransaction?, CounterpartStanding> {
        val recorded = counterpartOf(record)
        val sent = sentAs(record)
        val other = byReference(sent?.transferLinkReference) ?: byReference(recorded?.budgetAppReference)
        // UC-005 BR-009: So it is when the Budget App holds the sent transaction without a link in a read made after the send, whether or not a Transfer Counterpart was ever recorded.
        val unlinked = (record.outcome == SentRecordOutcome.Written || record.outcome == SentRecordOutcome.AlreadyPresent) &&
            sent != null && sent.state == BudgetAppTransactionState.Present && sent.transferLinkReference == null && readAfter(record) &&
            !matchedToATypedTransfer(record, side)
        val changed = when {
            recorded?.state == TransferCounterpartState.ChangedInBudgetApp || unlinked -> true
            sent == null || other == null -> recorded != null && sent != null && sent.transferLinkReference != recorded.budgetAppReference
            sent.transferLinkReference != other.budgetAppReference -> true
            other.transferLinkReference != null && other.transferLinkReference != sent.budgetAppReference -> true
            other.state != BudgetAppTransactionState.Present -> true
            other.amount.thousandths != -sent.amount.thousandths -> true
            else -> side != null && other.budgetAccountId != side
        }
        return other to when {
            changed -> CounterpartStanding.ChangedInBudgetApp
            other == null -> CounterpartStanding.NotKnown
            else -> CounterpartStanding.Unchanged
        }
    }

    /** The present transaction the Budget App matched the send [record] to, as the copy names it from either of the two (S-B-128), or null. */
    fun matchOf(record: StoredSentRecord): StoredBudgetAppTransaction? = matches.of(sentAs(record), record.budgetAppReference)

    // UC-005 BR-009: It is not so while the stored match joins the send to a present transaction linked to one in the Budget Account of the other side, or to one the copy does not hold.
    /** Whether the Budget App matched the linked send [record] to a transfer typed by hand whose other side lies in [side], whatever its date and amount now. */
    private fun matchedToATypedTransfer(record: StoredSentRecord, side: Long?): Boolean {
        val match = matchOf(record) ?: return sentAs(record)?.matchedReference.let { it != null && byReference(it) == null }
        if (match.transferLinkReference == null) return false
        val other = byReference(match.transferLinkReference) ?: return true
        return other.state == BudgetAppTransactionState.Present && (side == null || other.budgetAccountId == side)
    }

    // UC-005 BR-010: when the Budget App matched the send to a transfer typed by hand (BR-009), the other side of that transfer stands for the side of the send; it is no Transfer Counterpart of it and is never recorded as one.
    /** The present other side, in [side], of the typed transfer the Budget App matched the linked send [record] to, or null. */
    fun typedSideOf(record: StoredSentRecord, side: Long?): StoredBudgetAppTransaction? =
        byReference(matchOf(record)?.transferLinkReference)?.takeIf { it.state == BudgetAppTransactionState.Present && (side == null || it.budgetAccountId == side) }

    /** The present sides in [budgetAccountId] of the transfers typed by hand whose other side is present in [side], or in any Budget Account when null. */
    fun typedTransfers(budgetAccountId: Long, side: Long?): List<StoredBudgetAppTransaction> = copyOf(budgetAccountId).filter { typed ->
        typed.state == BudgetAppTransactionState.Present && typed.enteredBy == EnteredBy.TypedEntry && typed.importIdentifier == null &&
            byReference(typed.transferLinkReference)?.let { it.state == BudgetAppTransactionState.Present && (side == null || it.budgetAccountId == side) } == true
    }

    /**
     * Whether the send [record], not yet known or unknown, can be sent again (UC-006 BR-007): [refusesReusedImportIdentifier]
     * is what the Budget App's part declares; [notListed] are the Budget Accounts the Budget App's latest list lacked.
     */
    fun retry(
        record: StoredSentRecord,
        refusesReusedImportIdentifier: Boolean,
        notListed: Set<Long>,
        linkedTransfers: Boolean = true,
        linkedTo: Map<Long, Long>? = null,
    ): UnknownRetry = when {
        // UC-004 BR-001: An Outcome Unknown cannot be retried when the Budget of its Sent Record's Budget Account is not served or the Budget App no longer lists that Budget Account.
        budgetOf(record.budgetAccountId)?.served != true || record.budgetAccountId in notListed -> UnknownRetry.CannotBeRetried
        // UC-004 BR-001: nor when the Upload Plan never sends it again as it was sent (UC-006 BR-007), so that the Operator is offered A13 instead of waiting for a retry that never comes.
        neverResent(record, notListed, linkedTransfers, linkedTo) -> UnknownRetry.CannotBeRetried
        refusesReusedImportIdentifier -> UnknownRetry.Retried
        else -> UnknownRetry.WaitsForDecision
    }

    /**
     * Whether no Upload Plan can send [record] again as it was sent (ADR-007 §4): its Bank Account is a Retired Account
     * (UC-009 A4) or not of its Budget's currency, or it was sent as a linked transfer and the Budget App's part links
     * none ([linkedTransfers] false), or its other Budget Account is not known, not in that Budget, or not listed. The
     * other Budget Account is the one the plan that last sent it named ([linkedTo], by the record's `id`, as O-6 reads it)
     * or, where that is not read, the other side of the Transfer of its Bank Transaction, which no decision changes once a
     * Transfer Leg is sent (UC-005 BR-008).
     */
    private fun neverResent(record: StoredSentRecord, notListed: Set<Long>, linkedTransfers: Boolean, linkedTo: Map<Long, Long>?): Boolean {
        val budget = budgetOf(record.budgetAccountId) ?: return true
        val transaction = transactions[record.storedBankTransaction]
        val bankAccount = transaction?.let { sent -> data.bankAccounts.firstOrNull { it.id == sent.bankAccountId } }
        if (bankAccount != null && (bankAccount.retired || bankAccount.currency != budget.currency)) return true
        if (!record.sentAsTransfer) return false
        if (!linkedTransfers) return true
        val other = if (linkedTo != null) linkedTo[record.id] else otherSideOf(transaction)
        return other == null || other == record.budgetAccountId || budget.budgetAccounts.none { it.id == other } || other in notListed
    }

    /** The Budget Account of the other side of the Transfer [transaction] is a Transfer Leg of, or null. */
    private fun otherSideOf(transaction: StoredBankTransaction?): Long? {
        val transfer = transaction?.transferId?.let { id -> data.transfers.firstOrNull { it.id == id } } ?: return null
        return if (transaction.amount.thousandths < 0) transfer.inflowBudgetAccountId else transfer.outflowBudgetAccountId
    }

    /** The send of [transaction] whose outcome is not known, the latest first, or null when it has none. */
    fun unknownSendOf(transaction: Long): StoredSentRecord? = recordsOf(transaction)
        .filter { it.outcome == SentRecordOutcome.NotYetKnown || it.outcome == SentRecordOutcome.Unknown }
        .maxWithOrNull(compareBy<StoredSentRecord>({ it.occurrence }, { it.sentAt ?: Instant.MAX }, { it.id }))

    /**
     * The Budget whose Comparison gives [transaction] of [bankAccount] its Transaction Status (UC-003 step 2, BR-021): the
     * one it is mapped into when that was read; otherwise, while it has a Sent Record that is not Rejected, the Budget of
     * that record's Budget Account when that was read; null when neither was: it is not compared yet (A1).
     */
    fun comparedIn(transaction: StoredBankTransaction, bankAccount: StoredBankAccount): StoredBudget? {
        budgetOf(bankAccount.mapping?.budgetAccountId)?.takeIf { it.lastReadAt != null }?.let { return it }
        return recordsOf(transaction.id)
            .filter { it.outcome != SentRecordOutcome.Rejected && it.outcome != SentRecordOutcome.OperatorSetAside }
            .maxWithOrNull(compareBy<StoredSentRecord>({ it.occurrence }, { it.sentAt ?: Instant.MAX }, { it.id }))
            ?.let { budgetOf(it.budgetAccountId) }
            ?.takeIf { it.lastReadAt != null }
    }

    private companion object {
        fun reUploadIdentifier(own: String, occurrence: Int): String =
            ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.ReUpload(own, occurrence))
    }
}

/**
 * One Bank Transaction that is Outcome Unknown as the counts of UC-008 BR-003 take it: counted in the Budget of its Sent
 * Record's Budget Account ([budgetId]), as an Eligible Transaction ([eligible]) or as one waiting for a decision.
 */
data class UnknownSendCount(val bankAccountId: Long, val storedBankTransaction: Long, val budgetId: Long, val eligible: Boolean)

/** The rules of the Sent Records that the Uploads and the screens ask of stored data (UC-003, UC-004, UC-006). Pure. */
object SentRecords {
    // UC-008 BR-003: A Bank Transaction that is Outcome Unknown is counted in the Budget of its Sent Record's Budget Account, where alone it can be sent again (UC-006 BR-007), not in the Budget its Bank Account is now mapped into.
    /**
     * The Bank Transactions of [data] that are Outcome Unknown, each counted as the Upload Plan would take it (UC-003
     * BR-014, BR-017; UC-001 BR-014): eligible when it is retried on its own, or when it waits for a decision and the
     * Operator's Import Anyway was decided after the send (UC-004 BR-008, S-B-106); waiting for a decision when it waits
     * for one and has none, or one used up by a later send; not counted when it cannot be retried (UC-004 A13, which is no
     * Review Decision) or the Operator chose Defer (held back, UC-003 BR-010). The same answer the Upload Plan's retry gives
     * ([SentGround.retry]), from the same [notListed], [linkedTransfers] and [linkedTo].
     */
    fun unknownSendCounts(
        data: ComparisonData,
        refusesReusedImportIdentifier: Boolean,
        notListed: Set<Long>,
        linkedTransfers: Boolean,
        linkedTo: Map<Long, Long>?,
    ): List<UnknownSendCount> {
        val ground = SentGround(data)
        val decisions = data.reviewDecisions.associateBy { it.storedBankTransaction }
        return data.bankTransactions.filter { it.status == TransactionStatus.OutcomeUnknown }.mapNotNull { transaction ->
            val send = ground.unknownSendOf(transaction.id) ?: return@mapNotNull null
            val budget = ground.budgetOf(send.budgetAccountId) ?: return@mapNotNull null
            val decision = decisions[transaction.id]
            val eligible = when (ground.retry(send, refusesReusedImportIdentifier, notListed, linkedTransfers, linkedTo)) {
                UnknownRetry.Retried -> true
                UnknownRetry.CannotBeRetried -> return@mapNotNull null
                UnknownRetry.WaitsForDecision -> when (decision?.choice) {
                    ReviewChoice.Defer -> return@mapNotNull null
                    ReviewChoice.ImportAnyway -> send.sentAt != null && decision.decidedAt.isAfter(send.sentAt)
                    else -> false
                }
            }
            UnknownSendCount(transaction.bankAccountId, transaction.id, budget.id, eligible)
        }
    }

    // UC-003 BR-017: A Budget is read at every Comparison while a send not yet known or unknown names one of its Budget Accounts, mapped or not, served or not.
    /**
     * Step 1: the Budgets among [budgets] that a Comparison reads because of [records]: one of whose Budget Accounts a
     * send names that is not yet known or unknown, or that no read of it made after the send confirmed yet (BR-004,
     * S-B-78 as amended), whatever its outcome; a Rejected one included, since a refusal can come after part of a write
     * was stored (BR-017).
     */
    fun budgetsToRead(budgets: List<StoredBudget>, records: List<StoredSentRecord>): Set<Long> {
        val budgetOfAccount = budgets.flatMap { budget -> budget.budgetAccounts.map { it.id to budget } }.toMap()
        return records.mapNotNull { record ->
            val budget = budgetOfAccount[record.budgetAccountId] ?: return@mapNotNull null
            val unsettled = record.outcome == SentRecordOutcome.NotYetKnown || record.outcome == SentRecordOutcome.Unknown
            // UC-003 BR-004: until a read of its Budget made after the send, that Budget is read at the next Comparison; the Operator's answers (UC-004 A13) need no read.
            val byOperator = record.outcome == SentRecordOutcome.OperatorConfirmed || record.outcome == SentRecordOutcome.OperatorSetAside
            val notConfirmed = !byOperator && record.sentAt?.let { sentAt -> budget.lastReadAt?.isAfter(sentAt) != true } ?: !byOperator
            budget.id.takeIf { unsettled || notConfirmed }
        }.toSet()
    }

    // UC-004 BR-003: A Re-upload is sent under the next occurrence that is free, and never when a present copy holds the one it would send.
    /** The occurrence the next Re-upload of the stored Bank Transaction [storedBankTransaction] in [data] sends (ADR-008 §5). */
    fun nextReUploadOccurrence(storedBankTransaction: Long, data: ComparisonData): ReUploadOccurrence {
        val transaction = requireNotNull(data.bankTransactions.firstOrNull { it.id == storedBankTransaction }) { "The Bank Transaction is in the stored data." }
        return SentGround(data).nextReUpload(transaction)
    }

    // UC-004 BR-001: Whether an Outcome Unknown can be sent again is decided from stored data: its Budget served, its Budget Account listed, the Budget App refusing a reused Import Identifier.
    /** How the unknown send of [storedBankTransaction] in [data] can be sent again, or null when it has none. */
    fun unknownRetry(
        storedBankTransaction: Long,
        data: ComparisonData,
        refusesReusedImportIdentifier: Boolean,
        notListed: Set<Long> = emptySet(),
        linkedTransfers: Boolean = true,
        linkedTo: Map<Long, Long>? = null,
    ): UnknownRetry? {
        val ground = SentGround(data)
        return ground.unknownSendOf(storedBankTransaction)?.let { ground.retry(it, refusesReusedImportIdentifier, notListed, linkedTransfers, linkedTo) }
    }
}
