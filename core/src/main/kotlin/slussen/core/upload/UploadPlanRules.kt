package slussen.core.upload

import slussen.core.comparison.EligibleTransactions
import slussen.core.comparison.ReUploadOccurrence
import slussen.core.comparison.SentGround
import slussen.core.comparison.UnknownRetry
import slussen.core.identity.IdentifierKeys
import slussen.core.port.PlannedEligibleTransaction
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredBudget
import slussen.core.port.StoredSentRecord
import slussen.core.port.TransactionStatus
import slussen.core.port.TransferCounterpartState
import slussen.core.port.UploadKind
import slussen.core.port.UploadPlanGround
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadPlanToStore
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.budgetapp.BudgetAppProfile
import slussen.pluginapi.value.Amount
import java.time.Duration
import java.time.Instant

/**
 * What an Upload Plan is worked out with, taken once when it is prepared (UC-006 BR-016, BR-018; ADR-007 §4): the plan's
 * one Budget and, for a plan of one Bank Account, that Bank Account; the Budget App's declarations; Upload as Cleared and
 * the Upload Plan lifetime as they stand; the time of the preparation; and the Budget Accounts the Budget App's latest
 * list lacked, known only to this process (G-45).
 */
data class PlanTerms(
    val budgetId: Long,
    val bankAccountId: Long?,
    val profile: BudgetAppProfile,
    val uploadAsCleared: Boolean,
    val uploadPlanMinutes: Int,
    val preparedAt: Instant,
    val notListed: Set<Long>,
)

/**
 * O-6's rules (ADR-007 §4, UC-006 BR-002, BR-006 to BR-010, BR-015 to BR-018, BR-020): which send each Eligible
 * Transaction of the plan's scope becomes, by the retry table, with its exact payload, and which Transfer Counterparts
 * the plan marks Cleared. Pure: applied inside O-6's transaction to what is stored, from the statuses the Comparison of
 * the preparation, or the latest completed one, gave on the date of the preparation.
 */
object UploadPlanRules {
    /** One transaction-send item before its position is known. */
    private data class Send(
        val transaction: StoredBankTransaction,
        val kind: UploadWriteKind,
        val uploadKind: UploadKind,
        val budgetAccountId: Long,
        val importIdentifier: String,
        val occurrence: Int,
        val transferBudgetAccountId: Long? = null,
        val clearCounterpart: Boolean = false,
        val reused: StoredSentRecord? = null,
    )

    /** How the Bank Transaction is written when it is a new send or a retry of a Rejected one. */
    private data class Shape(val kind: UploadWriteKind, val uploadKind: UploadKind, val transferBudgetAccountId: Long?, val clearCounterpart: Boolean)

    /** Settled sends that count as made, or that the Operator set aside (UC-004 A13): only a Re-upload sends again. */
    private val COUNTED = setOf(SentRecordOutcome.Written, SentRecordOutcome.AlreadyPresent, SentRecordOutcome.OperatorConfirmed, SentRecordOutcome.OperatorSetAside)

    /**
     * The plan of [terms]' scope from [ground], or null when it holds no Eligible Transaction and no Transfer Counterpart to
     * mark Cleared (UC-006 A1).
     */
    fun plan(ground: UploadPlanGround, terms: PlanTerms): UploadPlanToStore? {
        val data = ground.data
        val budget = data.budgets.firstOrNull { it.id == terms.budgetId } ?: return null
        val accountIds = budget.budgetAccounts.map { it.id }.toSet()
        val sent = SentGround(data)
        val bankAccounts = data.bankAccounts.associateBy { it.id }
        val transferLegs = data.bankTransactions.filter { it.transferId != null }
        val withRetiredSide = EligibleTransactions.withARetiredSide(data.transfers, transferLegs, data.bankAccounts)
        // UC-006 BR-008: marked Cleared while Upload as Cleared is on, and only when the Budget App supports the Cleared marker (BR-016).
        val cleared = terms.uploadAsCleared && terms.profile.supportsClearedMarker
        val context = Context(ground, terms, budget, accountIds, sent, transferLegs, withRetiredSide, cleared)

        val sends = mutableListOf<Send>()
        // UC-006 BR-006: At most one item for a Bank Transaction in a plan (ELIGIBLE_TRANSACTION is keyed by both): each stored Bank Transaction is looked at once.
        for (transaction in data.bankTransactions.distinctBy { it.id }.sortedWith(compareBy({ it.bankAccountId }, { it.bookedDate }, { it.id }))) {
            val bankAccount = bankAccounts[transaction.bankAccountId] ?: continue
            // UC-006 BR-002: A plan for one Bank Account holds the transactions written through that Bank Account's Bank Transactions.
            if (terms.bankAccountId != null && bankAccount.id != terms.bankAccountId) continue
            val send = context.sendOf(transaction, bankAccount) ?: continue
            // ADR-008 §2a, UC-008 BR-006: No Bank Transaction is ever sent under an Import Identifier of version 1, nor from a Bank Account without an identifier key.
            if (!IdentifierKeys.mayBePlanned(bankAccount, send.importIdentifier)) continue
            sends += send
        }
        // UC-005 BR-010: (S-B-97) One plan never holds an ordinary item of a Bank Transaction that is the side not settled of one of its linked transfers, in the other Budget Account that item names with the amount of that side.
        val linkedSides = sends.filter { it.kind == UploadWriteKind.LinkedTransfer }.map { it.transferBudgetAccountId to -it.transaction.amount.thousandths }.toSet()
        sends.removeAll { it.kind == UploadWriteKind.Create && (it.budgetAccountId to it.transaction.amount.thousandths) in linkedSides }

        val clearings = context.clearings()
        if (sends.isEmpty() && clearings.isEmpty()) return null
        val ordered = sends.sortedWith(compareBy({ it.budgetAccountId }, { it.transaction.bookedDate }, { it.transaction.id }))
        val items = ordered.mapIndexed { index, send -> send.item(index + 1, terms.profile, cleared) } +
            clearings.mapIndexed { index, clearing -> clearing.copy(position = ordered.size + index + 1) }
        val amounts = ordered.map { it.transaction.amount.thousandths }
        return UploadPlanToStore(
            budgetId = budget.id,
            bankAccountId = terms.bankAccountId,
            preparedAt = terms.preparedAt,
            // UC-006 BR-003: An Upload Plan expires when the Upload Plan lifetime has passed after it was prepared.
            expiresAt = terms.preparedAt.plus(Duration.ofMinutes(terms.uploadPlanMinutes.toLong())),
            newCount = ordered.count { it.uploadKind != UploadKind.MatchForTypedEntry },
            matchCount = ordered.count { it.uploadKind == UploadKind.MatchForTypedEntry },
            // ADR-007 §4: counterpart_count counts the clearing items plus the linked transfers whose clear_counterpart is true.
            counterpartCount = clearings.size + ordered.count { it.kind == UploadWriteKind.LinkedTransfer && it.clearCounterpart },
            totalInflow = Amount(amounts.filter { it > 0 }.sum()),
            totalOutflow = Amount(-amounts.filter { it < 0 }.sum()),
            eligible = ordered.map { PlannedEligibleTransaction(it.transaction.id, it.uploadKind, it.clearCounterpart) },
            items = items,
        )
    }

    // UC-006 BR-015: A payee or memo longer than the Budget App accepts is sent shortened to the accepted length; the stored Bank Transaction keeps the full text.
    /**
     * [text] cut at a code point boundary to at most [maxLength] UTF-16 code units, never inside a surrogate pair (ADR-001
     * §4.2.4); the Import Identifier is computed from the full text.
     */
    fun shortened(text: String?, maxLength: Int): String? {
        if (text == null || text.length <= maxLength) return text
        var end = maxOf(maxLength, 0)
        if (end > 0 && Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) end--
        return text.substring(0, end)
    }

    private fun Send.item(position: Int, profile: BudgetAppProfile, cleared: Boolean) = UploadPlanItem(
        position = position,
        kind = kind,
        storedBankTransaction = transaction.id,
        budgetAccountId = budgetAccountId,
        importIdentifier = importIdentifier,
        occurrence = occurrence,
        bookedDate = transaction.bookedDate,
        amount = transaction.amount,
        payeeSent = shortened(transaction.payee, profile.payeeMaxLength),
        memoSent = shortened(transaction.memo, profile.memoMaxLength),
        cleared = cleared,
        transferBudgetAccountId = transferBudgetAccountId,
        clearCounterpart = clearCounterpart.takeIf { kind == UploadWriteKind.LinkedTransfer },
        reusedSentRecordId = reused?.id,
        reusedOutcome = reused?.outcome,
        reusedSentAt = reused?.sentAt,
    )

    private class Context(
        val ground: UploadPlanGround,
        val terms: PlanTerms,
        val budget: StoredBudget,
        val accountIds: Set<Long>,
        val sent: SentGround,
        val transferLegs: List<StoredBankTransaction>,
        val withRetiredSide: Set<Long>,
        val cleared: Boolean,
    ) {
        private val data = ground.data
        private val transfers = data.transfers.associateBy { it.id }
        private val decisions = data.reviewDecisions.associateBy { it.storedBankTransaction }

        /** The send [transaction] becomes by the retry table of ADR-007 §4, or null when it yields no item. */
        fun sendOf(transaction: StoredBankTransaction, bankAccount: StoredBankAccount): Send? {
            // UC-006 BR-007: A send whose outcome is not known is resent only as its own retry, and never as anything else.
            sent.unknownSendOf(transaction.id)?.let { unsettled -> return retryOf(transaction, bankAccount, unsettled) }
            val mappedTo = bankAccount.mapping?.budgetAccountId ?: return null
            // UC-006 BR-002: A plan holds only what is written to its Budget; while a Bank Account has no Account Mapping into it (UC-009 A11), nothing of it is offered for Upload.
            if (sent.budgetOf(mappedTo)?.id != budget.id) return null
            // UC-008 BR-006: Nothing is planned into a Budget Account the Budget App no longer lists (G-45); the Blocked Reason says why.
            if (mappedTo in terms.notListed) return null
            val shape = shapeOf(transaction, bankAccount, mappedTo) ?: return null
            val records = sent.recordsOf(transaction.id)
            val decision = decisions[transaction.id]
            val reUpload = decision?.choice == ReviewChoice.ReUpload && sent.reUploadApplies(transaction, decision)
            val rejected = records.filter { it.outcome == SentRecordOutcome.Rejected }.maxByOrNull { it.occurrence }
            // UC-004 BR-001: A send the Operator confirmed offers no Re-upload: it is never sent again (S-B-107).
            if (records.any { it.outcome == SentRecordOutcome.OperatorConfirmed }) return null
            return when {
                // UC-004 BR-009: A Re-upload of a Bank Transaction never sent takes its own shape, a linked transfer when its Transfer holds both Transfer Legs, under the next occurrence, 1 or more (S-B-107).
                records.isEmpty() && reUpload -> {
                    val next = sent.nextReUpload(transaction) as? ReUploadOccurrence.Next ?: return null
                    Send(
                        transaction, shape.kind, shape.uploadKind, mappedTo, next.importIdentifier, next.occurrence,
                        shape.transferBudgetAccountId, shape.clearCounterpart,
                    )
                }
                records.any { it.outcome in COUNTED } || reUpload -> {
                    // UC-006 BR-006: A Bank Transaction whose Sent Record shows that the Budget App created it or already held it is never sent again, unless a Re-upload decision applies.
                    if (!reUpload) return null
                    // UC-004 BR-009: A Re-upload is sent as a new transaction of its own, never as a linked transfer, to the Budget Account of the current Account Mapping.
                    val ordinary = Shape(UploadWriteKind.Create, UploadKind.New, null, false)
                    // UC-006 BR-020: A Re-upload the Budget App rejected is sent again under its own Import Identifier (G-46 (a)).
                    val rejectedReUpload = rejected?.takeIf { candidate ->
                        candidate.occurrence >= 1 && records.none { it.outcome != SentRecordOutcome.Rejected && it.occurrence >= candidate.occurrence }
                    }
                    if (rejectedReUpload != null) {
                        retryOfRejected(transaction, rejectedReUpload, mappedTo, ordinary)
                    } else {
                        // UC-004 BR-003: A Re-upload is sent under the next occurrence that is free (ADR-008 §5).
                        val next = sent.nextReUpload(transaction) as? ReUploadOccurrence.Next ?: return null
                        Send(transaction, ordinary.kind, ordinary.uploadKind, mappedTo, next.importIdentifier, next.occurrence)
                    }
                }
                // UC-006 BR-020: A rejected transaction is sent again under the same Import Identifier to the Budget Account of the current Account Mapping.
                rejected != null -> retryOfRejected(transaction, rejected, mappedTo, shape)
                // ADR-007 §4: no Sent Record: a new send under the Bank Transaction's own Import Identifier, occurrence 0.
                else -> Send(
                    transaction, shape.kind, shape.uploadKind, mappedTo, transaction.importIdentifier, 0,
                    shape.transferBudgetAccountId, shape.clearCounterpart,
                )
            }
        }

        private fun retryOfRejected(transaction: StoredBankTransaction, rejected: StoredSentRecord, mappedTo: Long, shape: Shape): Send? {
            val identifier = sent.identifierOf(rejected) ?: return null
            return Send(
                transaction, shape.kind, shape.uploadKind, mappedTo, identifier, rejected.occurrence,
                shape.transferBudgetAccountId, shape.clearCounterpart, reused = rejected,
            )
        }

        /**
         * UC-006 BR-007, UC-004 BR-008 (ADR-007 §4, S-B-78): the retry of the send [unsettled], whose outcome is not known:
         * only while the Bank Transaction is Outcome Unknown, only in a plan of that send's Budget Account's Budget, served,
         * to that Budget Account under its own Import Identifier, sent as it was; whatever the Upload Window and the Start
         * Date.
         */
        private fun retryOf(transaction: StoredBankTransaction, bankAccount: StoredBankAccount, unsettled: StoredSentRecord): Send? {
            if (transaction.status != TransactionStatus.OutcomeUnknown) return null
            // UC-006 BR-007: It is sent again only by an Upload Plan of that Budget Account's Budget, whatever its Bank Account's Account Mapping now says.
            if (sent.budgetOf(unsettled.budgetAccountId)?.id != budget.id || !budget.served) return null
            if (bankAccount.retired || bankAccount.currency != budget.currency) return null
            // UC-004 BR-001: the same answer the review gives, from the plan lines O-6 reads, so that a send never retried here offers A13 there.
            val retry = sent.retry(unsettled, terms.profile.refusesReusedImportIdentifier, terms.notListed, terms.profile.supportsLinkedTransfers, ground.linkedTo)
            // UC-004 BR-008: With a Budget App that does not refuse a reused Import Identifier, it is sent again only on the Operator's Import Anyway.
            val decision = decisions[transaction.id]
            // UC-004 BR-008: Only an Import Anyway decided after that send allows the resend, so one decision allows one resend (S-B-106).
            val sentAt = unsettled.sentAt
            val allowed = retry == UnknownRetry.Retried ||
                (
                    retry == UnknownRetry.WaitsForDecision && decision?.choice == ReviewChoice.ImportAnyway &&
                        sentAt != null && decision.decidedAt.isAfter(sentAt)
                    )
            if (!allowed) return null
            val identifier = sent.identifierOf(unsettled) ?: return null
            if (!unsettled.sentAsTransfer) {
                return Send(transaction, UploadWriteKind.Create, UploadKind.New, unsettled.budgetAccountId, identifier, unsettled.occurrence, reused = unsettled)
            }
            // ADR-007 §4: a retry is sent as its record was: a linked transfer to the same other Budget Account.
            if (!terms.profile.supportsLinkedTransfers) return null
            val other = ground.linkedTo[unsettled.id]?.takeIf { it in accountIds && it !in terms.notListed } ?: return null
            return Send(
                transaction, UploadWriteKind.LinkedTransfer, UploadKind.LinkedTransfer, unsettled.budgetAccountId, identifier, unsettled.occurrence,
                transferBudgetAccountId = other, clearCounterpart = cleared && bothLegsPresent(transaction), reused = unsettled,
            )
        }

        /** How [transaction], eligible by its status (UC-003 BR-014), is written; null when it is not eligible. */
        private fun shapeOf(transaction: StoredBankTransaction, bankAccount: StoredBankAccount, mappedTo: Long): Shape? = when (transaction.status) {
            TransactionStatus.New, TransactionStatus.MatchForTypedEntry -> {
                // UC-003 BR-014: An Eligible Transaction is New or Match For Typed Entry of a Bank Account that is neither blocked nor a Retired Account; a New Transfer Leg is written as an ordinary transaction.
                if (!EligibleTransactions.isEligible(transaction, bankAccount, budget, transferLegs, withRetiredSide)) {
                    null
                } else if (transaction.status == TransactionStatus.MatchForTypedEntry) {
                    Shape(UploadWriteKind.Create, UploadKind.MatchForTypedEntry, null, false)
                } else {
                    Shape(UploadWriteKind.Create, UploadKind.New, null, false)
                }
            }
            TransactionStatus.TransferLeg -> transferShape(transaction, bankAccount, mappedTo)
            else -> null
        }

        private fun transferShape(transaction: StoredBankTransaction, bankAccount: StoredBankAccount, mappedTo: Long): Shape? {
            if (bankAccount.retired || bankAccount.currency != budget.currency) return null
            if (!terms.profile.supportsLinkedTransfers) {
                // UC-006 BR-009: (A10) Without linked transfers each Transfer Leg is planned as an ordinary transaction when its Transfer may be written at all.
                if (EligibleTransactions.keptOutBy(transaction, transferLegs) != null || transaction.transferId in withRetiredSide) return null
                return Shape(UploadWriteKind.Create, UploadKind.New, null, false)
            }
            // UC-006 BR-009: A Transfer is written as one linked transfer through exactly one Transfer Leg, the outflow side when both are present.
            if (!EligibleTransactions.isEligible(transaction, bankAccount, budget, transferLegs, withRetiredSide)) return null
            val transfer = transaction.transferId?.let(transfers::get) ?: return null
            val outflow = transaction.amount.thousandths < 0
            val own = if (outflow) transfer.outflowBudgetAccountId else transfer.inflowBudgetAccountId
            val other = (if (outflow) transfer.inflowBudgetAccountId else transfer.outflowBudgetAccountId) ?: return null
            // UC-005 BR-004: A Transfer never crosses Budgets; one whose sides are not this Budget Account and one of this Budget yields no item.
            if (own != mappedTo || other !in accountIds || other == mappedTo) return null
            // UC-008 BR-006: No linked transfer whose other side lies in a Budget Account the Budget App no longer lists (G-45).
            if (other in terms.notListed) return null
            // UC-006 BR-009: When both Transfer Legs are present and Upload as Cleared is on, the Transfer Counterpart is marked Cleared in the same Upload.
            return Shape(UploadWriteKind.LinkedTransfer, UploadKind.LinkedTransfer, other, cleared && bothLegsPresent(transaction))
        }

        private fun bothLegsPresent(transaction: StoredBankTransaction): Boolean {
            val transferId = transaction.transferId ?: return false
            return transferLegs.count { it.transferId == transferId } >= 2
        }

        // UC-006 BR-010: While Upload as Cleared is on, the next Upload Plan marks Cleared the Transfer Counterpart of an uploaded Lonely Transfer whose other side has arrived, and one whose clearing failed before (A11).
        /** The clearing items: Transfer Counterparts O-5 reconciled, uncleared, settled by their other side, in this scope. */
        fun clearings(): List<UploadPlanItem> {
            // UC-006 BR-016: While the setting is off, or the Budget App supports no Cleared marker, the plan lists no Transfer Counterpart to mark Cleared.
            if (!cleared) return emptyList()
            val scopeAccount = terms.bankAccountId?.let { id -> data.bankAccounts.firstOrNull { it.id == id } }
            return data.transferCounterparts
                .filter { it.state == TransferCounterpartState.Uncleared && it.settledByBankTransaction != null && it.budgetAccountId in accountIds }
                // UC-008 BR-006: No clearing in a Budget Account the Budget App no longer lists (G-45).
                .filter { it.budgetAccountId !in terms.notListed }
                .filter { counterpart ->
                    // UC-006 BR-002: a plan for one Bank Account marks Cleared those a send through that Bank Account created or that lie in its Budget Account.
                    scopeAccount == null || counterpart.budgetAccountId == scopeAccount.mapping?.budgetAccountId ||
                        sent.records.firstOrNull { it.id == counterpart.sentRecordId }?.let { record ->
                            data.bankTransactions.firstOrNull { it.id == record.storedBankTransaction }?.bankAccountId == scopeAccount.id
                        } == true
                }
                .sortedBy { it.id }
                .map { counterpart ->
                    UploadPlanItem(
                        position = 0,
                        kind = UploadWriteKind.ClearCounterpart,
                        budgetAccountId = counterpart.budgetAccountId,
                        transferCounterpartId = counterpart.id,
                        counterpartReference = counterpart.budgetAppReference,
                    )
                }
        }
    }
}
