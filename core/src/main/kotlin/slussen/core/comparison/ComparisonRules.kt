package slussen.core.comparison

import slussen.core.port.BudgetAppTransactionState
import slussen.core.port.ComparisonConclusions
import slussen.core.port.ComparisonData
import slussen.core.port.DroppedTransferDecision
import slussen.core.port.EnteredBy
import slussen.core.port.OperatorSettings
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredBudget
import slussen.core.port.StoredBudgetAppTransaction
import slussen.core.port.StoredReviewDecision
import slussen.core.port.StoredSentRecord
import slussen.core.port.StoredTransactionCounts
import slussen.core.port.StoredTransfer
import slussen.core.port.StoredUnreadableTransaction
import slussen.core.port.TransactionStatus
import slussen.core.port.TransferDecision
import slussen.core.port.TransferJoin
import slussen.core.port.UnreadableTransactionStatus
import slussen.core.transfer.DetectedTransfer
import slussen.core.transfer.KeptTransfer
import slussen.core.transfer.TransferCandidate
import slussen.core.transfer.TransferDetection
import slussen.core.transfer.TransferRules
import slussen.core.transfer.TransfersDetected
import slussen.core.transfer.TransfersKept
import slussen.pluginapi.value.Amount
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * What the Data Providers' parts say of the lines they know (UC-003 BR-022): whether a Bank Transaction read through the
 * Data Provider with the id `dataProviderId` is a Cash Position Move (`DataProvider.movesOnlyCashPosition`).
 */
fun interface CashPositionMoves {
    fun knows(dataProviderId: Long, bankName: String?, payee: String?, amount: Amount): Boolean

    companion object {
        /** No Data Provider's part knows such a line. */
        val NONE = CashPositionMoves { _, _, _, _ -> false }
    }
}

/**
 * What a Comparison judges by beside the stored data. The days: the Upload Window, the file upload window, the transfer pairing days and the Lonely
 * Transfer grace period and the Matching Date Window (Operator Settings, UC-010; the Matching Date Window follows the
 * Budget App's own rule, BR-012), and today in the device's time zone. And the Cash Position Moves the Data Providers'
 * parts know ([cashPositionMoves], BR-022).
 */
data class ComparisonWindows(
    val uploadWindowDays: Int,
    val fileUploadWindowDays: Int,
    val matchingDateWindowDays: Int,
    val transferPairingDays: Int,
    val lonelyTransferGraceDays: Int,
    val today: LocalDate,
    val cashPositionMoves: CashPositionMoves = CashPositionMoves.NONE,
) {
    companion object {
        // UC-010 BR-012: Slussen pairs by date within the Matching Date Window of the Operator Settings, by default and at least the value the Budget App's part declares.
        /** [declaredMatchingDateWindowDays] is the Budget App part's `matchingDateWindowDays`, the default and floor of the setting. */
        fun of(settings: OperatorSettings, declaredMatchingDateWindowDays: Int, today: LocalDate, cashPositionMoves: CashPositionMoves) = ComparisonWindows(
            uploadWindowDays = settings.uploadWindowDays,
            fileUploadWindowDays = settings.fileUploadWindowDays,
            matchingDateWindowDays = settings.matchingDateWindowOf(declaredMatchingDateWindowDays),
            transferPairingDays = settings.transferPairingDays,
            lonelyTransferGraceDays = settings.lonelyTransferGraceDays,
            today = today,
            cashPositionMoves = cashPositionMoves,
        )
    }
}

/**
 * The statuses of a doubtful Bank Transaction, which it keeps also as a Transfer Leg (UC-003 BR-001, UC-005 BR-013): one
 * that waits for its first Review Decision, and one whose Already Present decision does not hold any more.
 */
private val DOUBTFUL = setOf(TransactionStatus.NeedsReview, TransactionStatus.PossibleImportByOtherPath, TransactionStatus.DecisionNoLongerHolds)

/**
 * What the rules of UC-003 BR-001 conclude for one Bank Transaction by itself, before any Transfer is detected: its
 * [status]; whether a rule that stands before "a Transfer Leg follows its Transfer" gave it ([beforeTransferLeg]), so
 * that it keeps it also as a Transfer Leg (UC-005 BR-010); the status its Review Decision gives the other Transfer
 * Legs of its Transfer ([givesOtherLegs], UC-005 BR-013), null when it gives none; and, when a Re-upload decision makes
 * it a New transaction of its own after it was sent and then deleted or merged, the status it has without that decision
 * ([withoutReUpload]), which it keeps while its Transfer is held back (UC-005 BR-007). [laterThanASide] says that a rule
 * after "a side not settled of a Transfer" gave it (Possible Import By Other Path, Match For Typed Entry, New), so that
 * that rule, which the Transfers decide, still gives Needs Review; [decided] is the status its own Review Decision gives
 * it where that does not stand before the Transfer (Import Anyway), for a Transfer Leg whose counterpart changed.
 */
data class OwnStatus(
    val status: TransactionStatus,
    val beforeTransferLeg: Boolean,
    val givesOtherLegs: TransactionStatus? = null,
    val withoutReUpload: TransactionStatus? = null,
    val laterThanASide: Boolean = false,
    val decided: TransactionStatus? = null,
    /** UC-003 BR-001 (S-B-89): the reasons that say never New that apply to it by itself, before the Transfers; empty when none does. */
    val neverNew: List<NeverNewReason> = emptyList(),
    /**
     * UC-004 BR-006: its Review Decision holds against the reasons judged by itself but must also hold against the late
     * side of a Transfer: an Import Anyway, with the reference it keeps ([ruledOn]), or a Re-upload not yet sent.
     */
    val decisionToCheck: DecisionToCheck? = null,
    /** UC-004 A13: its status stands before the reasons that say never New, which are worked out only for its choices (Outcome Unknown). */
    val reasonsOnly: Boolean = false,
)

/** UC-004 BR-006: a Review Decision that a side not settled of a Transfer can still make no longer hold. */
sealed interface DecisionToCheck {
    /** An Import Anyway, holding while every reason rests on [ruledOn] alone. */
    data class ImportAnyway(val ruledOn: String?) : DecisionToCheck

    /** A Re-upload not yet sent, which stops applying when any such reason applies. */
    data object ReUploadNotSent : DecisionToCheck
}

/** UC-003 BR-001, UC-004 BR-001: the reasons that say never New for one Bank Transaction, and whether only Defer is offered (S-B-93). */
data class NeverNewFor(val reasons: List<NeverNewReason>, val deferOnly: Boolean)

/**
 * One side of a Transfer that the Budget App holds, or may hold, a Transfer Counterpart for, not settled by a Bank
 * Transaction (UC-005 BR-010): in [budgetAccountId], with [amount] as the Bank Transaction of that side would have it.
 * [counterpart] is the Budget App Transaction the side is, when the stored copy holds it.
 */
data class UnsettledSide(val budgetAccountId: Long, val amount: Long, val counterpart: StoredBudgetAppTransaction?, val linkedSendUnsettled: Boolean = false)

/**
 * The rules of UC-003 that give a Bank Transaction its Transaction Status, in the order of BR-001: with the Sent Records
 * (BR-003, BR-004, BR-005, BR-017, BR-021, [SentGround]), the Review Decisions (BR-009, BR-010, UC-004 BR-006), the
 * Transfers of step 4 and the Transfer Decisions (UC-005, `slussen.core.transfer`). Pure: O-5 and O-13 apply them to
 * stored data only, so a Comparison that read the Budget App and statuses given again from the same stored data give the
 * same statuses.
 */
object ComparisonRules {

    // UC-003 BR-016: The first read covers today back by the longest of the fetch period, the Upload Window and the file upload window, plus the Matching Date Window.
    /** The first day of the first read of a Budget (BR-016); every later read takes all changes since the previous one. */
    fun readFrom(settings: OperatorSettings, declaredMatchingDateWindowDays: Int, today: LocalDate): LocalDate =
        today.minusDays(readBackDays(settings, declaredMatchingDateWindowDays).toLong())

    // UC-010 BR-012: The read period counts the Matching Date Window of the Operator Settings, so that raising it makes the read period longer.
    /**
     * How many days back from today the first read of a Budget reaches (BR-016): [readPeriodDays] plus the Matching Date
     * Window that applies, of which [declaredMatchingDateWindowDays] (the Budget App part's) is the default and floor.
     */
    fun readBackDays(settings: OperatorSettings, declaredMatchingDateWindowDays: Int): Int =
        readPeriodDays(settings) + settings.matchingDateWindowOf(declaredMatchingDateWindowDays)

    /**
     * The longest of the fetch period, the Upload Window and the file upload window (BR-016): the Operator Settings part
     * of the read period, which a change of one of them makes longer or shorter (UC-010 step 5).
     */
    fun readPeriodDays(settings: OperatorSettings): Int = maxOf(settings.fetchPeriodDays, settings.uploadWindowDays, settings.fileUploadWindowDays)

    /**
     * Steps 2-4: the Transaction Status of each stored Bank Transaction of a Bank Account that is not a Retired Account
     * and is compared in one of the [data]'s Budgets ([SentGround.comparedIn]), by its id, and the Transfers among them,
     * with the Sent Records the stored copy settles and the Transfer Counterparts reconciled from the stored links. A
     * Bank Transaction stored after its Budget's last successful read, or before any, gets none: it is not compared yet
     * (A1, S-T-08). A Transfer the Operator decided on is kept with its Transfer Legs, each of which gets the status UC-005
     * BR-010 gives it; it is joined by its arriving other side (UC-005 BR-005) and dropped only when its own sides are no
     * longer valid (UC-005 BR-015).
     */
    fun conclude(data: ComparisonData, windows: ComparisonWindows): ComparisonConclusions {
        val ground = SentGround(data)
        val all = concludeAll(data, ground, windows)
        return ComparisonConclusions(
            statuses = all.statuses,
            transfers = TransferDetection.toStore(all.detected.values.flatMap { it.transfers }, data.transfers, all.kept.kept),
            joins = all.kept.joins,
            dropped = all.kept.dropped,
            settled = ground.settled,
            counterparts = TransferCounterparts.toStore(ground, all.kept.kept),
        )
    }

    /**
     * Step 4 for the one Budget [budgetId] of [data]: the Transfers that [conclude] detects among its Bank Transactions,
     * with why each Guessed Transfer is guessed, by the same rules on the same stored data, for the screens that show
     * them (UC-005 step 1); nothing is stored. Empty when the Budget has not been read yet.
     */
    fun transfersOf(budgetId: Long, data: ComparisonData, windows: ComparisonWindows): TransfersDetected =
        concludeAll(data, SentGround(data), windows).detected[budgetId] ?: TransfersDetected()

    /**
     * UC-003 BR-001, UC-004 BR-001 (S-B-89): for each Bank Transaction of [data] that reasons that say never New hold, those
     * reasons with the Budget App Transactions each rests on, and whether only Defer is offered (S-B-93), by its id. The
     * same rules as [conclude], on the same stored data, whatever its Review Decision.
     */
    fun neverNewOf(data: ComparisonData, windows: ComparisonWindows): Map<Long, NeverNewFor> =
        concludeAll(data, SentGround(data), windows).neverNew

    /** The Bank Transactions one Budget compares, as Transfer candidates, with what the late side of BR-010 needs of them. */
    private class Compared(
        val budget: StoredBudget,
        val accountIds: Set<Long>,
        val bankAccounts: List<StoredBankAccount>,
        val candidates: Map<Long, TransferCandidate>,
        val laterThanASide: Set<Long>,
        val decisions: Map<Long, DecisionToCheck>,
        val neverNew: Map<Long, List<NeverNewReason>>,
        /** UC-004 A13: the Bank Transactions whose reasons are worked out for their choices only, never for their status. */
        val reasonsOnly: Set<Long>,
    )

    /** What the rules conclude: the statuses, the Transfers detected in each Budget, the stored Transfers kept or dropped, and the late sides of BR-010. */
    private class Concluded(
        val statuses: Map<Long, TransactionStatus>,
        val detected: Map<Long, TransfersDetected>,
        val kept: TransfersKept,
        val neverNew: Map<Long, NeverNewFor>,
    )

    /**
     * The conclusions for every Budget of [data] that was read: each Bank Transaction's own status in its Budget, then each
     * stored Transfer judged once over all of them, so that the judgment depends neither on the order of the Budgets nor
     * on which Budget a Transfer Leg is compared in (review of phase C3, item 8), then the Transfers detected in each Budget.
     */
    private fun concludeAll(data: ComparisonData, ground: SentGround, windows: ComparisonWindows): Concluded {
        val decisions = data.reviewDecisions.associateBy { it.storedBankTransaction }
        val parts = data.budgets.mapNotNull { comparedIn(it, data, ground, windows, decisions) }
        val statuses = mutableMapOf<Long, TransactionStatus>()
        parts.forEach { part -> part.candidates.values.forEach { statuses[it.transaction.id] = it.own } }
        val candidates = parts.flatMap { it.candidates.entries }.associate { it.key to it.value }
        // UC-005 BR-015: A Transfer that has a Transfer Decision keeps its decision, its Transfer Legs and its two Budget Accounts whenever Slussen detects Transfers again.
        val decided = keptAsStored(data, ground, candidates.keys, parts.flatMap { it.accountIds }.toSet())
        val decidedIds = decided.map { it.id }.toSet()
        val kept = TransferRules.keep(
            transfers = decided,
            allTransactions = data.bankTransactions,
            bankAccounts = data.bankAccounts,
            sentRecords = ground.records,
            // UC-005 BR-002: A Cash Position Move is never taken for the other side of a Transfer, so it joins none; one that is a Transfer Leg of a decided Transfer already stays one.
            compared = candidates.filterValues { it.own != TransactionStatus.CashPositionMove || it.transaction.transferId in decidedIds },
            sides = parts.map { TransferDetection.sidesOf(it.budget, it.bankAccounts) }.fold(emptyMap()) { all, one -> all + one },
            pairingDays = windows.transferPairingDays,
            counterpartOf = { transfer, legs -> TransferCounterparts.standingOf(ground, transfer, legs) },
        )
        val legsOfKept = kept.legIds
        val gone = TransferCounterparts.goneSides(ground, kept)
        val detected = mutableMapOf<Long, TransfersDetected>()
        val neverNew = mutableMapOf<Long, NeverNewFor>()
        parts.forEach { part ->
            // UC-005 BR-002: A Cash Position Move moves no money to or from another Bank Account, so it is never made a Transfer Leg.
            val free = part.candidates.values.filterNot { it.transaction.id in legsOfKept || it.own == TransactionStatus.CashPositionMove }
            // UC-005 BR-005: A Bank Transaction that was uploaded as an ordinary transaction is no Transfer Leg and never the other side of a Transfer.
            val (uploadedAsOrdinary, fresh) = free.partition { TransferRules.uploadedAsOrdinary(it.transaction.id, ground.records) }
            // UC-005 BR-001: Slussen always detects Transfers; no setting switches detection off.
            val found = TransferDetection.detect(
                part.budget, part.bankAccounts, fresh, data.transferDescriptions,
                windows.transferPairingDays, windows.lonelyTransferGraceDays, windows.today, uploadedAsOrdinary,
                gone, windows.matchingDateWindowDays,
            )
            detected[part.budget.id] = found
            // UC-003 BR-001: The first rule that applies gives the Transaction Status: a Transfer Leg follows its Transfer before a match for a Typed Entry, and keeps the status an earlier rule gave it.
            statuses += found.statuses
            val sides = TransferCounterparts.unsettledSides(ground, kept, found, part.accountIds, decisions, gone)
            part.candidates.values.forEach { candidate ->
                val id = candidate.transaction.id
                val own = part.neverNew[id].orEmpty()
                val matching = sides.filter { it.budgetAccountId == candidate.bankAccount.mapping?.budgetAccountId && it.amount == candidate.transaction.amount.thousandths }
                    .takeIf { id !in legsOfKept && (id in part.laterThanASide || id in part.decisions || id in part.reasonsOnly) }
                    .orEmpty()
                val late = matching.takeIf { it.isNotEmpty() }?.let { NeverNewReason(NeverNewKind.SideNotSettled, it.mapNotNull { side -> side.counterpart }.distinctBy { c -> c.id }) }
                val reasons = own + listOfNotNull(late)
                if (reasons.isNotEmpty()) neverNew[id] = NeverNewFor(reasons, deferOnly = matching.any { it.linkedSendUnsettled })
                if (late == null || id in part.reasonsOnly) return@forEach
                when (val decision = part.decisions[id]) {
                    // UC-004 BR-006: An Import Anyway holds against a side not settled only while every reason rests on the Budget App Transaction it keeps alone; a Re-upload not yet sent stops applying (UC-003 A4).
                    is DecisionToCheck.ImportAnyway -> if (!holds(decision.ruledOn, reasons)) statuses[id] = TransactionStatus.DecisionNoLongerHolds
                    DecisionToCheck.ReUploadNotSent -> statuses[id] = TransactionStatus.DecisionNoLongerHolds
                    // UC-003 BR-001: One that could be a side not settled of a Transfer Slussen sent as a linked transfer, or of a Budget App Transaction entered as a Transfer Counterpart, and is no Transfer Leg of that Transfer, is Needs Review, whether or not a Transfer Counterpart or a Sent Record is recorded (UC-005 BR-010).
                    null -> statuses[id] = TransactionStatus.NeedsReview
                }
            }
        }
        // UC-005 BR-010: A Transfer Leg of a Transfer that has a Transfer Decision gets its status from that decision; after Split it keeps its status as an ordinary Bank Transaction, and Slussen forms no other Transfer from it.
        statuses += kept.statuses.filterKeys { it in candidates }
        return Concluded(statuses, detected, kept, neverNew)
    }

    /** The Bank Transactions [budget] compares, with their own statuses; null before its first read. */
    private fun comparedIn(
        budget: StoredBudget,
        data: ComparisonData,
        ground: SentGround,
        windows: ComparisonWindows,
        decisions: Map<Long, StoredReviewDecision>,
    ): Compared? {
        val lastReadAt = budget.lastReadAt ?: return null
        val accountIds = budget.budgetAccounts.map { it.id }.toSet()
        // UC-003 BR-014: The Bank Transactions of a Retired Account are not compared.
        val bankAccounts = data.bankAccounts.filter { !it.retired && it.mapping?.budgetAccountId in accountIds }
        val compared = linkedMapOf<Long, TransferCandidate>()
        val laterThanASide = mutableSetOf<Long>()
        val toCheck = mutableMapOf<Long, DecisionToCheck>()
        val neverNew = mutableMapOf<Long, List<NeverNewReason>>()
        val reasonsOnly = mutableSetOf<Long>()
        val byBankAccount = data.bankAccounts.associateBy { it.id }
        data.bankTransactions
            // UC-003 BR-021: A Bank Transaction with a Sent Record is compared in the Budget of its Sent Record's Budget Account when the Budget it is mapped into has not been read, or it is mapped into none.
            .filter { transaction -> byBankAccount[transaction.bankAccountId]?.let { !it.retired && ground.comparedIn(transaction, it)?.id == budget.id } == true }
            // UC-003 BR-001: a Bank Transaction stored since its Budget's last successful read has no Transaction Status yet (A1).
            .filterNot { it.firstSeenAt.isAfter(lastReadAt) }
            .forEach { transaction ->
                val bankAccount = byBankAccount.getValue(transaction.bankAccountId)
                val mappedInto = ground.budgetOf(bankAccount.mapping?.budgetAccountId) ?: budget
                val own = ownStatusOf(transaction, bankAccount, mappedInto, windows, decisions[transaction.id], ground)
                if (own.laterThanASide) laterThanASide += transaction.id
                own.decisionToCheck?.let { toCheck[transaction.id] = it }
                if (own.neverNew.isNotEmpty()) neverNew[transaction.id] = own.neverNew
                if (own.reasonsOnly) reasonsOnly += transaction.id
                // UC-005 BR-002: Whether two Bank Transactions form a Transfer does not depend on the Upload Window or on any other rule that gives a Bank Transaction its Transaction Status.
                compared[transaction.id] = TransferCandidate(
                    transaction, bankAccount, earlier = own.status.takeIf { own.beforeTransferLeg }, givesOtherLegs = own.givesOtherLegs,
                    withoutReUpload = own.withoutReUpload, decided = own.decided, own = own.status,
                )
            }
        return Compared(budget, accountIds, bankAccounts, compared, laterThanASide, toCheck, neverNew, reasonsOnly)
    }

    /**
     * The stored Transfers of [data] that the Comparison of one Budget does not detect again but judges as stored
     * ([TransferRules.keep]): each with a Transfer Decision or an uploaded Transfer Leg, of which a Bank Transaction among
     * [compared] is a Transfer Leg or whose inflow side is one of the Budget's [accountIds].
     */
    private fun keptAsStored(data: ComparisonData, ground: SentGround, compared: Set<Long>, accountIds: Set<Long>): List<StoredTransfer> {
        val legsOf = data.bankTransactions.filter { it.transferId != null }.groupBy { it.transferId }
        return data.transfers.filter { transfer -> keptAsStored(transfer, legsOf[transfer.id].orEmpty(), ground, compared, accountIds) }
    }

    private fun keptAsStored(transfer: StoredTransfer, legs: List<StoredBankTransaction>, ground: SentGround, compared: Set<Long>, accountIds: Set<Long>): Boolean {
        // UC-005 BR-009: A Transfer whose linked send the Operator set aside (UC-004 A13) locks nothing, but is still judged as stored, so that its other side is Transfer Counterpart Changed.
        val setAside = TransferCounterparts.linkedSendOf(ground, legs)?.second?.outcome == SentRecordOutcome.OperatorSetAside
        return (transfer.decision != TransferDecision.Proposed || TransferRules.locked(transfer, legs, ground.records) || setAside) &&
            (transfer.inflowBudgetAccountId in accountIds || legs.any { it.id in compared })
    }

    // UC-003 BR-001: The first rule that applies gives the Transaction Status.
    /**
     * The Transaction Status of [transaction] of [bankAccount], mapped into [budget], with its Review Decision
     * [decision], against the stored data of [ground]; as an ordinary Bank Transaction, before any Transfer is detected.
     */
    fun statusOf(
        transaction: StoredBankTransaction,
        bankAccount: StoredBankAccount,
        budget: StoredBudget,
        windows: ComparisonWindows,
        ground: SentGround,
        decision: StoredReviewDecision? = null,
    ): OwnStatus = ownStatusOf(transaction, bankAccount, budget, windows, decision, ground)

    private val SENT = setOf(SentRecordOutcome.Written, SentRecordOutcome.AlreadyPresent)
    private val UNSETTLED = setOf(SentRecordOutcome.NotYetKnown, SentRecordOutcome.Unknown)

    // UC-003 BR-001: The first rule that applies gives the Transaction Status, and one with a Review Decision follows that decision only where no rule before it applies.
    /** [statusOf]: the status, whether it stands before "a Transfer Leg follows its Transfer", and what it gives the other Transfer Legs. */
    private fun ownStatusOf(
        transaction: StoredBankTransaction,
        bankAccount: StoredBankAccount,
        budget: StoredBudget,
        windows: ComparisonWindows,
        storedDecision: StoredReviewDecision?,
        ground: SentGround,
    ): OwnStatus {
        fun before(status: TransactionStatus) = OwnStatus(status, beforeTransferLeg = true)
        val allRecords = ground.recordsOf(transaction.id)
        // UC-003 BR-001: A send the Operator set aside (Operator Set Aside) counts as no send from here on.
        val records = allRecords.filter { it.outcome != SentRecordOutcome.OperatorSetAside }
        val setAside = records.size < allRecords.size
        val identifiers = ground.identifiersOf(transaction)
        // UC-003 BR-021: A Bank Transaction with a Sent Record is compared with the Budget Account recorded in its Sent Record as well as with its current one.
        val ownAccounts = (listOfNotNull(bankAccount.mapping?.budgetAccountId) + records.map { it.budgetAccountId }).toSet()
        val underIt = identifiers.flatMap { ground.holding(it) }.distinctBy { it.id }
        val inOwn = underIt.filter { it.budgetAccountId in ownAccounts }
        // UC-003 BR-003: A Bank Transaction whose Import Identifier, or that of a Re-upload of it, its Budget Account or its Sent Record's holds is Already In Budget App.
        if (inOwn.any { it.state == BudgetAppTransactionState.Present }) return before(TransactionStatus.AlreadyInBudgetApp)
        // UC-003 BR-004: Until a read of its Budget made after the send, a Written or Already Present send counts by its Sent Record: Already In Budget App.
        if (records.any { it.outcome in SENT && !ground.readAfter(it) }) return before(TransactionStatus.AlreadyInBudgetApp)
        // UC-004 BR-001: A send the Operator said is in the Budget App (A13) counts by its Sent Record whatever a read shows: Already In Budget App, never sent again.
        if (records.any { it.outcome == SentRecordOutcome.OperatorConfirmed }) return before(TransactionStatus.AlreadyInBudgetApp)
        val reUploads = ground.reUploadApplies(transaction, storedDecision)
        // UC-004 BR-003: A Re-upload decision covers only the send it caused; once used up it counts as no Review Decision any more.
        val decision = storedDecision?.takeUnless { it.choice == ReviewChoice.ReUpload && !reUploads }
        // UC-003 BR-004: A Written or Already Present send that a read of its Budget made after the send does not hold in that Budget Account is Deleted In Budget App, never New.
        val notHeld = records.filter { record ->
            record.outcome in SENT && ground.readAfter(record) && ground.identifierOf(record)?.let { id -> ground.holding(id).none { it.budgetAccountId == record.budgetAccountId } } == true
        }
        // UC-003 BR-004: Nor is such a send deleted while a present transaction names, as the one it is matched to, the transaction the Budget App created for it: Already In Budget App (S-B-128).
        if (notHeld.any { ground.matchOf(it) != null }) return before(TransactionStatus.AlreadyInBudgetApp)
        val vanished = notHeld.isNotEmpty()
        val deleted = vanished || inOwn.any { it.state == BudgetAppTransactionState.Deleted }
        val merged = inOwn.any { it.state == BudgetAppTransactionState.Merged }
        val sentAndGone = deleted || merged
        // UC-003 BR-001: One Slussen sent that was deleted or merged in the Budget App is Deleted In Budget App or Merged In Budget App, unless the Operator chose Re-upload and that decision is not used up by the send it caused.
        if (!reUploads) {
            if (deleted) return before(TransactionStatus.DeletedInBudgetApp)
            // UC-003 BR-005: A Bank Transaction the Budget App merged into a Typed Entry after it was sent is Merged In Budget App.
            if (merged) return before(TransactionStatus.MergedInBudgetApp)
        }
        // UC-003 BR-017: One whose earlier send has an unknown outcome is Outcome Unknown; the reasons that say never New that apply to it decide whether "It is not" is offered (UC-004 A13).
        if (records.any { it.outcome in UNSETTLED }) {
            val reasons = neverNewReasons(
                transaction, bankAccount, budget, windows, ground, allRecords, ownAccounts, underIt,
                resembling(transaction, ground.copyOf(bankAccount.mapping?.budgetAccountId), windows),
            )
            return OwnStatus(TransactionStatus.OutcomeUnknown, beforeTransferLeg = true, neverNew = reasons, reasonsOnly = true)
        }
        // UC-003 BR-022: A Bank Transaction its Data Provider's part knows as a line by which the Bank only moves money within the Bank Account's own cash position is Cash Position Move.
        if (movesOnlyCashPosition(transaction, bankAccount, windows, ground)) return before(TransactionStatus.CashPositionMove)
        // UC-003 BR-018: A Bank Transaction dated before the Start Date of its Bank Account is Before Start Date.
        bankAccount.startDate?.let { startDate -> if (transaction.bookedDate.isBefore(startDate)) return before(TransactionStatus.BeforeStartDate) }
        // UC-003 BR-011: Outside the Upload Window, or the file upload window for a file-imported Bank Account, a Bank Transaction is Too Old or In The Future.
        if (transaction.bookedDate.isAfter(windows.today)) return before(TransactionStatus.InTheFuture)
        if (transaction.bookedDate.isBefore(uploadWindowStart(bankAccount, windows))) return before(TransactionStatus.TooOld)
        val held = ground.copyOf(bankAccount.mapping?.budgetAccountId)
        val resembling = resembling(transaction, held, windows)
        val reasons = neverNewReasons(transaction, bankAccount, budget, windows, ground, allRecords, ownAccounts, underIt, resembling)
        when (decision?.choice) {
            // UC-003 BR-009: A Review Decision Already Present holds only while the chosen Budget App Transaction exists, is in the Budget Account recorded with the decision and has the amount recorded with it; otherwise the Bank Transaction is Decision No Longer Holds.
            ReviewChoice.AlreadyPresent -> return if (alreadyPresentHolds(decision, ground.copy)) {
                OwnStatus(TransactionStatus.AlreadyInBudgetApp, beforeTransferLeg = true, givesOtherLegs = TransactionStatus.AlreadyInBudgetApp, neverNew = reasons)
            } else {
                OwnStatus(TransactionStatus.DecisionNoLongerHolds, beforeTransferLeg = true, neverNew = reasons)
            }
            // UC-003 BR-010: A Bank Transaction with the Review Decision Defer stays Deferred, also when the resembling Import disappears.
            ReviewChoice.Defer -> return OwnStatus(TransactionStatus.Deferred, beforeTransferLeg = true, givesOtherLegs = TransactionStatus.Deferred, neverNew = reasons)
            ReviewChoice.ImportAnyway -> {
                // UC-004 BR-006: An Import Anyway holds against a reason that says never New only while each such reason rests on the Budget App Transaction it keeps alone; otherwise Decision No Longer Holds (UC-003 A4).
                if (!holds(decision.ruledOn, reasons)) return OwnStatus(TransactionStatus.DecisionNoLongerHolds, beforeTransferLeg = true, neverNew = reasons)
                // UC-004 BR-006: Import Anyway gives the status New, except that on a Transfer Leg it lets the Transfer Leg rejoin its Transfer.
                return OwnStatus(
                    TransactionStatus.New, beforeTransferLeg = false, decided = TransactionStatus.New, neverNew = reasons,
                    decisionToCheck = DecisionToCheck.ImportAnyway(decision.ruledOn),
                )
            }
            ReviewChoice.ReUpload -> {
                val notYetSent = allRecords.none { record -> record.occurrence >= 1 && (record.sentAt == null || !record.sentAt.isBefore(decision.decidedAt)) }
                // UC-004 BR-006: A Re-upload not yet sent stops applying when a reason that says never New applies: it was chosen where no copy held the transaction (UC-003 A4).
                if (notYetSent && reasons.isNotEmpty()) return OwnStatus(TransactionStatus.DecisionNoLongerHolds, beforeTransferLeg = true, neverNew = reasons)
                // UC-004 BR-009: A Transfer Leg that Slussen sent and that was deleted or merged in the Budget App is re-uploaded as a new transaction of its own, not as a linked transfer, and so is one whose send the Operator set aside (A13); a Re-upload of one never sent lets it rejoin its Transfer as Import Anyway does.
                return OwnStatus(
                    TransactionStatus.New, beforeTransferLeg = sentAndGone || setAside,
                    withoutReUpload = when {
                        deleted -> TransactionStatus.DeletedInBudgetApp
                        merged -> TransactionStatus.MergedInBudgetApp
                        else -> null
                    },
                    decided = TransactionStatus.New,
                    decisionToCheck = DecisionToCheck.ReUploadNotSent.takeIf { notYetSent },
                )
            }
            null -> Unit
        }
        // UC-003 BR-001: The reasons that say never New come next, each shown as the reason, ahead of every other reason for review (UC-003 BR-003, BR-006, BR-008; the side not settled of UC-005 BR-010 is judged with the Transfers).
        if (reasons.isNotEmpty()) return OwnStatus(TransactionStatus.NeedsReview, beforeTransferLeg = true, laterThanASide = true, neverNew = reasons)
        // UC-003 BR-012: A Bank Transaction without a Stable Reference is Needs Review.
        if (transaction.stableReference == null) return OwnStatus(TransactionStatus.NeedsReview, beforeTransferLeg = true, laterThanASide = true)
        // UC-003 BR-013: No amount is ever converted: a Bank Account in another currency than its Budget's is compared by nothing that compares amounts.
        if (bankAccount.currency != budget.currency) return OwnStatus(TransactionStatus.New, beforeTransferLeg = false)
        // UC-003 BR-007: A Bank Transaction resembling an Import by an Other Import Path is Possible Import By Other Path.
        if (resembling.any { it.enteredBy == EnteredBy.OtherImportPath }) return OwnStatus(TransactionStatus.PossibleImportByOtherPath, beforeTransferLeg = true, laterThanASide = true)
        // UC-003 BR-006: A Bank Transaction for which its Budget Account holds a Typed Entry of the same amount within the Matching Date Window is Match For Typed Entry.
        if (resembling.any { it.enteredBy == EnteredBy.TypedEntry }) return OwnStatus(TransactionStatus.MatchForTypedEntry, beforeTransferLeg = false, laterThanASide = true)
        return OwnStatus(TransactionStatus.New, beforeTransferLeg = false, laterThanASide = true)
    }

    /**
     * BR-022: what the part of the Data Provider that reads the transactions of [bankAccount] says of [transaction], by the
     * Bank it names for the Bank Account (`provider_bank_id`), the payee and the amount. False for a Bank Account fed by
     * Transaction Files, whose File Pre-processor judges its lines (ADR-001 §4.3.1).
     */
    private fun movesOnlyCashPosition(transaction: StoredBankTransaction, bankAccount: StoredBankAccount, windows: ComparisonWindows, ground: SentGround): Boolean {
        val dataProviderId = bankAccount.dataProviderId ?: return false
        return windows.cashPositionMoves.knows(dataProviderId, bankAccount.providerBankId?.let(ground.data.bankNames::get), transaction.payee, transaction.amount)
    }

    // UC-003 BR-001: The reasons that say never New: held only in another Budget Account (BR-003), resembling Slussen's own Import no one holds or one in a form not supported (BR-008), a Typed Entry while a First Upload Matching is open (BR-006).
    /** The reasons that say never New that apply to [transaction] by itself, each with the Budget App Transactions it rests on. */
    private fun neverNewReasons(
        transaction: StoredBankTransaction,
        bankAccount: StoredBankAccount,
        budget: StoredBudget,
        windows: ComparisonWindows,
        ground: SentGround,
        records: List<StoredSentRecord>,
        ownAccounts: Set<Long>,
        underIt: List<StoredBudgetAppTransaction>,
        resembling: List<StoredBudgetAppTransaction>,
    ): List<NeverNewReason> {
        val sentWith = records.mapNotNull { ground.identifierOf(it) }.toSet()
        // UC-003 BR-003: held only in another Budget Account, neither its own nor its Sent Record's, under an Import Identifier no send of it carried (a send held elsewhere settles by BR-017).
        val elsewhere = underIt.filter { it.budgetAccountId !in ownAccounts && it.importIdentifier !in sentWith }
        // UC-003 BR-013: No amount is ever converted: the reasons that compare amounts do not apply to a Bank Account in another currency than its Budget's.
        val sameCurrency = bankAccount.currency == budget.currency
        val ofBankAccount = ground.transactionsOf(bankAccount.id)
        // UC-003 BR-008: While a First Upload Matching is open, the resemblance to Slussen's own Imports is looked for in every Budget Account of every listed Budget.
        val ownImportsLookedAt = if (ground.data.firstUploadMatchingOpen) resembling(transaction, ground.copy, windows) else resembling
        val unknownOwn = ownImportsLookedAt.filter {
            it.enteredBy == EnteredBy.SlussenUnsupportedFormat || (it.enteredBy == EnteredBy.Slussen && it.importIdentifier?.let { id -> ground.known(id, ofBankAccount) } != true)
        }.takeIf { sameCurrency }.orEmpty()
        // UC-003 BR-006: While a First Upload Matching is open, a Bank Transaction that matches a Typed Entry is Needs Review.
        val typed = resembling.filter { it.enteredBy == EnteredBy.TypedEntry }.takeIf { sameCurrency && ground.data.firstUploadMatchingOpen }.orEmpty()
        return listOfNotNull(
            NeverNewReason(NeverNewKind.HeldElsewhere, elsewhere).takeIf { elsewhere.isNotEmpty() },
            NeverNewReason(NeverNewKind.UnknownOwnImport, unknownOwn).takeIf { unknownOwn.isNotEmpty() },
            NeverNewReason(NeverNewKind.TypedEntryWhileMatching, typed).takeIf { typed.isNotEmpty() },
        )
    }

    // UC-004 BR-006: An Import Anyway holds against the reasons that say never New only while each of them rests on the one Budget App Transaction the decision keeps.
    /** Whether an Import Anyway that keeps [ruledOn] holds against [reasons]. */
    fun holds(ruledOn: String?, reasons: List<NeverNewReason>): Boolean =
        reasons.all { reason -> ruledOn != null && reason.restsOn.map { it.budgetAppReference } == listOf(ruledOn) }

    // UC-003 BR-009: A Review Decision Already Present holds only while the chosen Budget App Transaction exists, is in the Budget Account recorded with the decision and has the amount recorded with it.
    /** Whether the Already Present [decision] holds against [copy], the stored copy of the Budget's Budget App Transactions. */
    fun alreadyPresentHolds(decision: StoredReviewDecision, copy: List<StoredBudgetAppTransaction>): Boolean {
        val chosen = decision.chosen ?: return false
        val stored = chosenOf(decision, copy) ?: return false
        return stored.state == BudgetAppTransactionState.Present && stored.budgetAccountId == chosen.budgetAccountId && stored.amount == chosen.amount
    }

    /** The Budget App Transaction the Already Present [decision] names, as [copy] holds it now, or null when it holds none. */
    fun chosenOf(decision: StoredReviewDecision, copy: List<StoredBudgetAppTransaction>): StoredBudgetAppTransaction? =
        decision.chosen?.let { chosen -> copy.firstOrNull { it.budgetAppReference == chosen.budgetAppReference } }

    // UC-003 BR-003: A Bank Transaction is found in the Budget App by its Import Identifier, in its Budget Account.
    /** The transactions of [held], the stored copy of a Budget Account, that carry the Import Identifier of [transaction]. */
    fun underItsImportIdentifier(transaction: StoredBankTransaction, held: List<StoredBudgetAppTransaction>): List<StoredBudgetAppTransaction> =
        held.filter { it.importIdentifier == transaction.importIdentifier }

    // UC-003 BR-006: A resembling transaction is present in its Budget Account, with the same amount, dated within the Matching Date Window before or after it.
    /** The present transactions of [held] that resemble [transaction] (BR-006, BR-007, BR-008). */
    fun resembling(
        transaction: StoredBankTransaction,
        held: List<StoredBudgetAppTransaction>,
        windows: ComparisonWindows,
    ): List<StoredBudgetAppTransaction> = held.filter { candidate ->
        candidate.state == BudgetAppTransactionState.Present &&
            candidate.amount == transaction.amount &&
            abs(ChronoUnit.DAYS.between(candidate.transactionDate, transaction.bookedDate)) <= windows.matchingDateWindowDays
    }

    // UC-003 BR-011: The Upload Window is the last 7 days by default, or the file upload window for a Bank Account fed by Transaction Files, Operator Settings both, today included.
    /** The days of the Upload Window that applies to [bankAccount]. */
    fun uploadWindowDays(bankAccount: StoredBankAccount, windows: ComparisonWindows): Int =
        if (bankAccount.fileFormatId != null) windows.fileUploadWindowDays else windows.uploadWindowDays

    /** The first day of the Upload Window that applies to [bankAccount]; a Bank Transaction dated before it is Too Old. */
    fun uploadWindowStart(bankAccount: StoredBankAccount, windows: ComparisonWindows): LocalDate =
        windows.today.minusDays(uploadWindowDays(bankAccount, windows).toLong())
}

/** UC-003 BR-014 and the counts of UC-008 BR-003: Eligible Transactions and those waiting for a decision. Pure. */
object EligibleTransactions {
    /** The statuses of a Bank Transaction that waits for the Operator's decision (UC-001 BR-014, as far as this build gives them). */
    private val WAITING = setOf(
        TransactionStatus.PossibleImportByOtherPath,
        TransactionStatus.NeedsReview,
        TransactionStatus.DecisionNoLongerHolds,
        TransactionStatus.GuessedTransfer,
        TransactionStatus.TransferCounterpartChanged,
    )

    /**
     * Whether a transaction with [status] waits for the Operator's decision, as the counts take it, so that a list of those
     * waiting holds the ones counted. Outcome Unknown is counted apart ([SentRecords.unknownSendCounts]).
     */
    fun waitsForDecision(status: TransactionStatus?): Boolean = status in WAITING

    // UC-003 BR-014: An Eligible Transaction is New or Match For Typed Entry, in its Upload Window, not before its Start Date, of a Bank Account that is neither blocked nor a Retired Account.
    /**
     * Whether [transaction] of [bankAccount], mapped into [budget], is an Eligible Transaction. The Upload Window and the
     * Start Date are already in its status (BR-011, BR-018); [transferLegs] are the stored Bank Transactions that are a
     * Transfer Leg, of every Bank Account, and [withRetiredSide] the Transfers that [withARetiredSide] gives. Outcome
     * Unknown is never eligible here: whether it is retried is [SentRecords.unknownRetry], which the Upload Plan applies
     * (UC-006 BR-007); the counts take it in its Sent Record's Budget by [SentRecords.unknownSendCounts] (UC-008 BR-003).
     */
    fun isEligible(
        transaction: StoredBankTransaction,
        bankAccount: StoredBankAccount,
        budget: StoredBudget?,
        transferLegs: List<StoredBankTransaction>,
        withRetiredSide: Set<Long>,
    ): Boolean =
        !bankAccount.retired &&
            budget != null &&
            // UC-003 BR-013: A Bank Account whose currency differs from its Budget's is blocked from Upload.
            bankAccount.currency == budget.currency &&
            when (transaction.status) {
                TransactionStatus.New, TransactionStatus.MatchForTypedEntry -> true
                // UC-005 BR-015: While the Bank Account of one of its sides is a Retired Account, a Transfer that has a Transfer Decision is in no Upload Plan, from either side.
                TransactionStatus.TransferLeg -> transaction.transferId !in withRetiredSide && writesItsTransfer(transaction, transferLegs)
                // UC-005 BR-010: The Transfer Legs of a Guessed Transfer are not eligible until the Operator confirms the Transfer or chooses another Budget Account.
                else -> false
            }

    // UC-005 BR-015: While the Bank Account of one of its sides is a Retired Account, a Transfer that has a Transfer Decision keeps its decision and is in no Upload Plan; restoring the Bank Account brings it back as the Operator decided it.
    /**
     * The ids of the stored [transfers] with a Transfer Decision that have a side whose Bank Account, among [bankAccounts],
     * is a Retired Account: the Bank Account of one of its [transferLegs], or the one mapped to the Budget Account of a
     * side that has not arrived. A Transfer without a Transfer Decision is released by the Comparison that follows the
     * retiring (UC-005 BR-014), so it is not among them.
     */
    fun withARetiredSide(transfers: List<StoredTransfer>, transferLegs: List<StoredBankTransaction>, bankAccounts: List<StoredBankAccount>): Set<Long> =
        transfers
            .filter { it.decision != TransferDecision.Proposed }
            .filter { transfer -> TransferRules.hasRetiredSide(transfer, transferLegs.filter { it.transferId == transfer.id }, bankAccounts) }
            .map { it.id }
            .toSet()

    // UC-003 BR-014: A Transfer Leg is an Eligible Transaction only when it writes its Transfer and no Transfer Leg of that Transfer waits for a Review Decision or has a status that an earlier rule gave it.
    /** Whether [transaction], with the status Transfer Leg, is the Transfer Leg its Transfer is written through. */
    private fun writesItsTransfer(transaction: StoredBankTransaction, transferLegs: List<StoredBankTransaction>): Boolean {
        val transferId = transaction.transferId ?: return false
        val otherLegs = transferLegs.filter { it.transferId == transferId && it.id != transaction.id }
        return keptOutBy(transaction, transferLegs) == null && writesItsSide(transaction, otherLegs)
    }

    /**
     * The Transfer Leg of the Transfer of [transaction], itself included, whose Transaction Status keeps the whole
     * Transfer out of every Upload Plan, or null when none does: a doubtful one first (UC-005 BR-013), then one an earlier
     * rule of the Comparison or a Review Decision gave its status (UC-005 BR-010, BR-013), then a Guessed Transfer's.
     * [transferLegs] are the stored Bank Transactions that are a Transfer Leg, of every Bank Account.
     */
    fun keptOutBy(transaction: StoredBankTransaction, transferLegs: List<StoredBankTransaction>): StoredBankTransaction? {
        val transferId = transaction.transferId ?: return null
        val legs = listOf(transaction) + transferLegs.filter { it.transferId == transferId && it.id != transaction.id }
        // UC-005 BR-013: A Transfer with a Transfer Leg that is Needs Review or Possible Import By Other Path, or whose Already Present decision does not hold any more, is in no Upload Plan, from either side.
        legs.firstOrNull { it.status in DOUBTFUL }?.let { return it }
        // UC-005 BR-010: While a Transfer has a Transfer Leg to which an earlier rule of the Comparison gave its Transaction Status, the whole Transfer is in no Upload Plan, from either side.
        legs.firstOrNull { it.status != TransactionStatus.TransferLeg && it.status != TransactionStatus.GuessedTransfer }?.let { return it }
        // UC-005 BR-010: The Transfer Legs of a Guessed Transfer are not eligible until the Operator confirms the Transfer or chooses another Budget Account.
        return legs.firstOrNull { it.status == TransactionStatus.GuessedTransfer }
    }

    // UC-006 BR-009: A Transfer is written through exactly one Transfer Leg, the outflow side when both Transfer Legs are present.
    /** Whether [transaction] is the Transfer Leg its Transfer is written through, beside its [otherLegs]. */
    fun writesItsSide(transaction: StoredBankTransaction, otherLegs: List<StoredBankTransaction>): Boolean =
        otherLegs.isEmpty() || transaction.amount.thousandths < 0

    /**
     * The counts of [bankAccount]: its Eligible Transactions and its Bank Transactions and Unreadable Transactions that wait
     * for a decision. A Bank Transaction not compared yet counts as neither, and is counted on its own (UC-003 A1, S-T-08). [transferLegs] are the
     * stored Bank Transactions that are a Transfer Leg, of every Bank Account, and [withRetiredSide] the Transfers that
     * [withARetiredSide] gives.
     */
    fun countsOf(
        bankAccount: StoredBankAccount,
        budget: StoredBudget?,
        transactions: List<StoredBankTransaction>,
        unreadable: List<StoredUnreadableTransaction>,
        transferLegs: List<StoredBankTransaction>,
        withRetiredSide: Set<Long>,
    ): StoredTransactionCounts = StoredTransactionCounts(
        bankAccountId = bankAccount.id,
        eligible = transactions.count { isEligible(it, bankAccount, budget, transferLegs, withRetiredSide) },
        waitingForDecision = if (bankAccount.retired) {
            0
        } else {
            transactions.count { it.status in WAITING } + unreadable.count { it.status == UnreadableTransactionStatus.NeedsReview }
        },
        // A1 step 2 of UC-003 (S-T-08): a Bank Transaction stored since its Budget's last successful read is counted as not compared yet.
        notComparedYet = if (bankAccount.retired) 0 else transactions.count { it.status == null },
        alreadyInBudgetApp = transactions.count { it.status == TransactionStatus.AlreadyInBudgetApp },
    )
}
