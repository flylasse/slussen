package slussen.core.comparison

import slussen.core.port.BudgetAppTransactionState
import slussen.core.port.EnteredBy
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredReviewDecision
import slussen.core.port.StoredSentRecord
import slussen.core.port.StoredTransfer
import slussen.core.port.TransferCounterpartState
import slussen.core.port.TransferCounterpartToStore
import slussen.core.transfer.CounterpartStanding
import slussen.core.transfer.GoneSide
import slussen.core.transfer.KeptTransfer
import slussen.core.transfer.TransferRules
import slussen.core.transfer.TransfersDetected
import slussen.core.transfer.TransfersKept

/**
 * The Transfer Counterparts of linked sends, from stored data alone (ADR-001 §4.2.3, ADR-002 §3 O-5; UC-003 BR-017;
 * UC-005 BR-009, BR-010): where each stands, which sides are not settled yet, and what O-5 records of them. Pure.
 */
object TransferCounterparts {
    /** The Transfer Leg among [legs] that was sent as a linked transfer and not rejected, with that Sent Record. */
    fun linkedSendOf(ground: SentGround, legs: List<StoredBankTransaction>): Pair<StoredBankTransaction, StoredSentRecord>? =
        legs.firstNotNullOfOrNull { leg ->
            ground.recordsOf(leg.id).filter { it.sentAsTransfer && it.outcome != SentRecordOutcome.Rejected }.maxByOrNull { it.occurrence }?.let { leg to it }
        }

    /** The Budget Account [transfer] names for the side across from [leg]. */
    private fun sideAcross(transfer: StoredTransfer, leg: StoredBankTransaction): Long? =
        if (leg.amount.thousandths < 0) transfer.inflowBudgetAccountId else transfer.outflowBudgetAccountId

    // UC-005 BR-010: The other Transfer Leg of an uploaded Transfer takes its status from the Transfer Counterpart that send created.
    /**
     * Where the counterpart of the linked send of [transfer], with its Transfer Legs [legs], stands; null when no Transfer
     * Leg of it was sent as one. A send the Operator set aside (UC-004 A13) counts for no counterpart: Changed In Budget
     * App, so that its other side is Transfer Counterpart Changed and can be decided (UC-005 BR-009, S-B-88).
     */
    fun standingOf(ground: SentGround, transfer: StoredTransfer, legs: List<StoredBankTransaction>): CounterpartStanding? {
        val (leg, record) = linkedSendOf(ground, legs) ?: return null
        // UC-005 BR-009: A Bank Transaction whose Transfer Counterpart was changed or unlinked is shown for review: so is the other side of a send the Operator set aside (A13).
        if (record.outcome == SentRecordOutcome.OperatorSetAside) return CounterpartStanding.ChangedInBudgetApp
        val (counterpart, standing) = ground.counterpartStanding(record, sideAcross(transfer, leg))
        // UC-005 BR-009: and the other side of a linked send concluded Deleted or Merged In Budget App for which no Transfer Counterpart was ever known (S-B-92).
        val sentAs = ground.sentAs(record)
        val gone = (record.outcome == SentRecordOutcome.Written || record.outcome == SentRecordOutcome.AlreadyPresent) &&
            ((sentAs != null && sentAs.state != BudgetAppTransactionState.Present) || (sentAs == null && ground.readAfter(record)))
        // UC-005 BR-009: Nor is the other side changed while a present transaction names, as its match, a send the copy does not hold (UC-003 BR-004).
        if (sentAs == null && ground.matchOf(record) != null) return standing
        if (gone && counterpart == null && ground.counterpartOf(record) == null) return CounterpartStanding.ChangedInBudgetApp
        return standing
    }

    // UC-005 BR-010: The side of a linked send that is Written or Already Present is no longer a side not settled once its Transfer Counterpart is gone: changed as BR-009 says, with no transaction present for it any more, and the copy shows it.
    /**
     * The sides, of the Transfers [kept], whose Transfer Counterpart is gone (S-B-124), each with the Transfer Leg that
     * was sent. A send with no recorded counterpart that the Budget App matched, or may have, is none of these (S-B-127, S-B-128). A side with a Transfer Leg of its own follows its Transfer and is none of these.
     */
    fun goneSides(ground: SentGround, kept: TransfersKept): List<GoneSide> = kept.kept.mapNotNull { keeps ->
        val (leg, record) = linkedSendOf(ground, keeps.legs) ?: return@mapNotNull null
        if (record.outcome != SentRecordOutcome.Written && record.outcome != SentRecordOutcome.AlreadyPresent) return@mapNotNull null
        val side = sideAcross(keeps.transfer, leg) ?: return@mapNotNull null
        if (keeps.legs.any { it.id != leg.id && TransferRules.sideOf(keeps.transfer, it) == side }) return@mapNotNull null
        if (standingOf(ground, keeps.transfer, keeps.legs) != CounterpartStanding.ChangedInBudgetApp) return@mapNotNull null
        // UC-005 BR-010: It stays unsettled when no Transfer Counterpart was ever recorded and the copy never held the send, the Budget App matched it, or it is no longer present and a transfer typed by hand stands between the two Budget Accounts, whose match the Budget App then names no more.
        val sentAs = ground.sentAs(record)
        val mayBeMatched = sentAs == null || ground.matchOf(record) != null ||
            (sentAs.state != BudgetAppTransactionState.Present && ground.typedTransfers(record.budgetAccountId, side).isNotEmpty())
        if (ground.counterpartOf(record) == null && mayBeMatched) return@mapNotNull null
        if (ground.counterpartStanding(record, side).first?.state == BudgetAppTransactionState.Present) return@mapNotNull null
        GoneSide(side, leg)
    }

    /** Whether one of [decisions] is an Already Present decision that holds and names the Budget App Transaction [reference] (UC-004 BR-001). */
    private fun namedByADecision(ground: SentGround, decisions: Map<Long, StoredReviewDecision>, reference: String?): StoredReviewDecision? =
        reference?.let { named ->
            decisions.values.firstOrNull { it.choice == ReviewChoice.AlreadyPresent && it.chosen?.budgetAppReference == named && ComparisonRules.alreadyPresentHolds(it, ground.copy) }
        }

    // UC-005 BR-010: A side is settled when a Bank Transaction is a Transfer Leg for it of a Transfer whose other Transfer Leg holds, by its Import Identifier, the transaction the counterpart is linked to, or a Review Decision Already Present that holds names its Transfer Counterpart.
    /**
     * The sides in [accountIds], one Budget's Budget Accounts, that are not settled: the side across from a Transfer Leg
     * sent as a linked transfer and not rejected, whether or not its Transfer Counterpart is recorded, while its Transfer
     * has no Transfer Leg on that side; and each present Budget App Transaction entered as a Transfer Counterpart, with or
     * without a Sent Record, that no Transfer Leg settles. [kept] and [detected] are the Transfers of this conclusion;
     * the sides [gone] are none of these.
     */
    fun unsettledSides(
        ground: SentGround,
        kept: TransfersKept,
        detected: TransfersDetected,
        accountIds: Set<Long>,
        decisions: Map<Long, StoredReviewDecision>,
        gone: List<GoneSide>,
    ): List<UnsettledSide> {
        val sides = mutableListOf<UnsettledSide>()
        val ofSentTransfers = mutableSetOf<String>()
        kept.kept.forEach { keeps ->
            val (leg, record) = linkedSendOf(ground, keeps.legs) ?: return@forEach
            // UC-005 BR-010: A send the Operator set aside (UC-004 A13) counts for no side.
            if (record.outcome == SentRecordOutcome.OperatorSetAside) return@forEach
            val side = sideAcross(keeps.transfer, leg) ?: return@forEach
            // UC-005 BR-010: or, when the Budget App matched the send to a transfer typed by hand, the other side of that transfer (S-B-128).
            val counterpart = ground.counterpartStanding(record, side).first ?: ground.typedSideOf(record, side)
            counterpart?.let { ofSentTransfers += it.budgetAppReference }
            if (side !in accountIds || gone.any { it.sentLeg.id == leg.id }) return@forEach
            val settled = keeps.legs.any { it.id != leg.id && TransferRules.sideOf(keeps.transfer, it) == side } ||
                namedByADecision(ground, decisions, counterpart?.budgetAppReference) != null
            val unsettledSend = record.outcome == SentRecordOutcome.NotYetKnown || record.outcome == SentRecordOutcome.Unknown
            if (!settled) sides += UnsettledSide(side, -leg.amount.thousandths, counterpart?.takeIf { it.state == BudgetAppTransactionState.Present }, linkedSendUnsettled = unsettledSend)
        }
        // The Transfer Legs of this conclusion's Transfers, each with the other Transfer Legs of its Transfer.
        val pairs = kept.kept.map { it.legs } + detected.transfers.map { it.legs }
        ground.copy
            .filter { it.enteredBy == EnteredBy.TransferCounterpart && it.state == BudgetAppTransactionState.Present && it.budgetAccountId in accountIds }
            .filter { it.budgetAppReference !in ofSentTransfers }
            .forEach { counterpart ->
                val linkedTo = ground.byReference(counterpart.transferLinkReference)?.importIdentifier
                val settledByALeg = linkedTo != null && pairs.any { legs ->
                    legs.any { other -> linkedTo in ground.identifiersOf(other) } && legs.any { it.amount == counterpart.amount }
                }
                if (!settledByALeg && namedByADecision(ground, decisions, counterpart.budgetAppReference) == null) {
                    sides += UnsettledSide(counterpart.budgetAccountId, counterpart.amount.thousandths, counterpart)
                }
            }
        return sides
    }

    // UC-003 BR-017: When the send was a Transfer Leg sent as a linked Transfer, the other side stored with the found transaction names its Transfer Counterpart, which Slussen records.
    /**
     * ADR-002 §3 O-5: each Transfer Counterpart of a linked send that its Budget Account holds, reconciled from the stored
     * `transfer_link_reference` with its stored `cleared`, where it stands (Changed In Budget App, UC-005 BR-009) and the
     * Bank Transaction that settled it; only those that differ from what is stored. [keptOnce] are the Transfers this
     * conclusion kept: a send whose Transfer it did not judge keeps what is recorded of who settled it.
     */
    fun toStore(ground: SentGround, keptOnce: List<KeptTransfer>): List<TransferCounterpartToStore> {
        val transactions = ground.data.bankTransactions.associateBy { it.id }
        val decisions = ground.data.reviewDecisions.associateBy { it.storedBankTransaction }
        val used = ground.data.transferCounterparts.map { it.budgetAppReference }.toMutableSet()
        return ground.records
            .filter { it.id != 0L && it.sentAsTransfer && (it.outcome == SentRecordOutcome.Written || it.outcome == SentRecordOutcome.AlreadyPresent) }
            .mapNotNull { record ->
                val leg = transactions[record.storedBankTransaction] ?: return@mapNotNull null
                val keeps = keptOnce.firstOrNull { keeps -> keeps.legs.any { it.id == leg.id } }
                val transfer = keeps?.transfer ?: ground.data.transfers.firstOrNull { it.id == leg.transferId }
                val side = transfer?.let { sideAcross(it, leg) }
                val (counterpart, standing) = ground.counterpartStanding(record, side)
                val recorded = ground.counterpartOf(record)
                if (counterpart == null && recorded == null) return@mapNotNull null
                if (recorded == null && counterpart!!.budgetAppReference in used) return@mapNotNull null
                val state = when {
                    standing == CounterpartStanding.ChangedInBudgetApp -> TransferCounterpartState.ChangedInBudgetApp
                    recorded?.state == TransferCounterpartState.Cleared || counterpart?.cleared == true -> TransferCounterpartState.Cleared
                    else -> TransferCounterpartState.Uncleared
                }
                val clearedAt = if (state == TransferCounterpartState.Cleared) {
                    recorded?.clearedAt ?: ground.budgetOf(counterpart?.budgetAccountId)?.lastReadAt ?: record.sentAt
                } else {
                    null
                }
                val settledBy = when {
                    keeps == null || side == null -> recorded?.settledByBankTransaction
                    else -> keeps.legs.firstOrNull { it.id != leg.id && TransferRules.sideOf(keeps.transfer, it) == side }?.id
                        ?: namedByADecision(ground, decisions, counterpart?.budgetAppReference ?: recorded?.budgetAppReference)?.storedBankTransaction
                }
                val wanted = TransferCounterpartToStore(
                    existing = recorded?.id,
                    sentRecordId = record.id,
                    budgetAccountId = counterpart?.budgetAccountId ?: recorded!!.budgetAccountId,
                    budgetAppReference = recorded?.budgetAppReference ?: counterpart!!.budgetAppReference,
                    state = state,
                    clearedAt = clearedAt,
                    settledByBankTransaction = settledBy,
                )
                used += wanted.budgetAppReference
                val unchanged = recorded != null && recorded.budgetAccountId == wanted.budgetAccountId && recorded.state == wanted.state &&
                    recorded.clearedAt == wanted.clearedAt && recorded.settledByBankTransaction == wanted.settledByBankTransaction
                wanted.takeUnless { unchanged }
            }
    }
}
