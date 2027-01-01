package slussen.core.review

import slussen.core.comparison.ComparisonRules
import slussen.core.comparison.ComparisonWindows
import slussen.core.comparison.NeverNewFor
import slussen.core.comparison.SentGround
import slussen.core.comparison.UnknownRetry
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.SentRecordOutcome
import slussen.core.port.SentRecordChange
import slussen.core.port.StoredSentRecord
import slussen.core.port.BudgetAppTransactionState
import slussen.core.port.ChosenBudgetAppTransaction
import slussen.core.port.ComparisonConclusions
import slussen.core.port.ComparisonData
import slussen.core.port.DroppedTransferDecision
import slussen.core.port.EnteredBy
import slussen.core.port.ReviewChoice
import slussen.core.port.ReviewDecisionWrite
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredBudget
import slussen.core.port.StoredBudgetAppTransaction
import slussen.core.port.StoredReviewDecision
import slussen.core.port.StoredTransfer
import slussen.core.port.TransactionStatus
import slussen.core.port.TransferDecision
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * Where one Bank Transaction stands for a Review Decision, worked out from stored data by the rules of the Comparison
 * (UC-004 BR-006): its Review Decision, the Transaction Status the rules give it by itself without that decision ([own],
 * which decides its choices and its lock), the status it has without the decision and with it as the Comparison concludes
 * them today ([withoutDecision], [withDecision]), and the Imports by an Other Import Path that resemble it ([resembling]).
 */
data class Standing(
    val transaction: StoredBankTransaction,
    val bankAccount: StoredBankAccount,
    val budget: StoredBudget,
    val decision: StoredReviewDecision?,
    val own: TransactionStatus,
    val withoutDecision: TransactionStatus,
    val withDecision: TransactionStatus,
    val resembling: List<StoredBudgetAppTransaction>,
    /** The stored Transfer it is a Transfer Leg of, or null. */
    val transfer: StoredTransfer?,
    val locked: Boolean,
    val choices: List<ReviewChoice>,
    /** UC-004 A13: its send whose outcome is not known cannot be retried; "It is in the Budget App" and "It is not" are offered. */
    val cannotBeRetried: Boolean = false,
    /** UC-004 A13: that send, the latest one whose outcome is not known; null when it has none. */
    val unknownSend: StoredSentRecord? = null,
    /** UC-003 BR-001, UC-004 BR-001 (S-B-89): the reasons that say never New that apply to it, without its Review Decision; null when none does. */
    val neverNew: NeverNewFor? = null,
    /** UC-004 A13: the send the Operator answered for, Operator Confirmed or Operator Set Aside; null when he answered for none. */
    val answered: StoredSentRecord? = null,
    /** UC-004 A13 step 3: that answer can be withdrawn now. */
    val canWithdraw: Boolean = false,
    /** UC-004 A13, BR-001: "It is in the Budget App" is offered, for its unknown send or for the send it set aside. */
    val itIsInOffered: Boolean = false,
    /** UC-004 A13, BR-001: "It is not" is offered: never while a reason that says never New applies. */
    val itIsNotOffered: Boolean = false,
) {
    /** UC-003 BR-009: its Already Present decision does not hold any more, and no rule before the decision gives its status. */
    val noLongerHolds: Boolean get() = decision != null && withDecision == TransactionStatus.DecisionNoLongerHolds

    /** UC-004 BR-001: clearing is offered for every Review Decision that is not locked; clearing the Re-upload of "It is not" is its withdrawal (A13). */
    val canClear: Boolean get() = decision != null && !locked && (!setAsideReUpload || canWithdraw)

    /** UC-004 A13: its Review Decision is the Re-upload that "It is not" stored, which is not changed to another choice. */
    val setAsideReUpload: Boolean get() = answered?.outcome == SentRecordOutcome.OperatorSetAside && decision?.choice == ReviewChoice.ReUpload
}

/** What the rules say of a Bank Transaction a decision is asked for: where it stands, or why it cannot be decided. */
sealed interface Ruled {
    data class Stands(val standing: Standing) : Ruled

    data class Cannot(val reason: Undecidable) : Ruled

    data object NoSuchTransaction : Ruled
}

/**
 * What the Decision Journal records of one Review Decision, its change or its clearing (UC-004 BR-005): the decision it
 * replaces, the one stored, the Budget App Transaction an Already Present decision names, the Transaction Status Slussen
 * had given and the status the Bank Transaction has now.
 */
data class DecisionFacts(
    val importIdentifier: String,
    val bankAccountId: Long,
    val before: ReviewChoice?,
    val after: ReviewChoice?,
    val named: StoredBudgetAppTransaction?,
    val hadGiven: TransactionStatus,
    val now: TransactionStatus,
    /** UC-004 A13: the Operator answered "It is in the Budget App", which recorded the send Already Present. */
    val inTheBudgetApp: Boolean = false,
    /** UC-004 A13: the Operator answered "It is not", which recorded the send Operator Set Aside. */
    val setAside: Boolean = false,
    /** UC-004 A13 step 3: the Operator withdrew his answer; the send is Unknown again. */
    val withdrawn: Boolean = false,
)

/** What a ruling answers: the outcome for the Operator, and what the Decision Journal records when something is stored. */
data class RuledOutcome(
    val outcome: ReviewOutcome,
    val facts: DecisionFacts? = null,
    /** UC-005 BR-015: the Transfer Decisions the conclusions stored with the decision drop, for the Decision Journal. */
    val dropped: List<DroppedTransferDecision> = emptyList(),
)

/**
 * The rules of Review Doubtful Transactions (UC-004), `:core` `review` (ADR-001 §7): the choices a Transaction Status
 * offers, the lock, the status without a decision, and what a decision stores. Pure: the read model applies them to the
 * stored data it shows, and O-13 applies them inside its transaction to what is stored (ADR-002 §3).
 */
object ReviewRules {
    // UC-004 BR-001: Each Transaction Status offers its own choices, and one that is not doubtful offers none.
    /**
     * The choices of a Bank Transaction whose status by itself, without its Review Decision, is [own]. [noLongerHolds]:
     * its Already Present decision does not hold any more, which keeps the four choices of Decision No Longer Holds
     * whatever [own] is; [resembles]: at least one Import by an Other Import Path resembles it;
     * [budgetAppRefusesReusedImportIdentifier]: what the Budget App's part declares (UC-006 BR-007).
     */
    fun choicesOf(
        own: TransactionStatus,
        noLongerHolds: Boolean,
        resembles: Boolean,
        budgetAppRefusesReusedImportIdentifier: Boolean,
        /** UC-005 BR-010: it is Needs Review because it could be a side not settled of a Transfer, with a Transfer Counterpart the copy holds that it could be. */
        namesACounterpart: Boolean = false,
        /** UC-006 BR-007: how its send whose outcome is not known can be sent again, from stored data; null when that is not known here. */
        retry: UnknownRetry? = null,
        /** UC-004 BR-001: the reasons that say never New that apply to it; null when none does. */
        neverNew: NeverNewFor? = null,
    ): List<ReviewChoice> {
        val regular = regularChoicesOf(own, noLongerHolds, resembles, budgetAppRefusesReusedImportIdentifier, namesACounterpart, retry)
        if (neverNew == null || !(own == TransactionStatus.NeedsReview || noLongerHolds)) return regular
        // UC-004 BR-001: While a linked send of the Transfer is not settled, a side that could be its counterpart offers Defer only.
        if (neverNew.deferOnly) return listOf(ReviewChoice.Defer)
        // UC-004 BR-001: While a reason that says never New applies, Import Anyway is offered only when exactly one reason applies and rests on exactly one Budget App Transaction; otherwise Already Present, choosing one the reasons rest on, and Defer.
        val single = neverNew.reasons.singleOrNull()?.takeIf { it.restsOn.size == 1 }
            ?: return listOfNotNull(ReviewChoice.Defer, ReviewChoice.AlreadyPresent.takeIf { neverNew.reasons.any { it.restsOn.isNotEmpty() } })
        // UC-004 BR-001: and Re-upload is not offered; a side not settled of a Transfer offers Already Present too, and so does one whose Import Identifier is held only in another Budget Account (UC-003 BR-003), which may really be there.
        val namesOne = single.kind == slussen.core.comparison.NeverNewKind.SideNotSettled || single.kind == slussen.core.comparison.NeverNewKind.HeldElsewhere
        return regularChoicesOf(own, noLongerHolds, resembles, budgetAppRefusesReusedImportIdentifier, namesOne, retry).filterNot { it == ReviewChoice.ReUpload }
    }

    /** [choicesOf] where no reason that says never New applies. */
    private fun regularChoicesOf(
        own: TransactionStatus,
        noLongerHolds: Boolean,
        resembles: Boolean,
        budgetAppRefusesReusedImportIdentifier: Boolean,
        namesACounterpart: Boolean,
        retry: UnknownRetry?,
    ): List<ReviewChoice> = when {
        // UC-004 BR-002: Already Present is offered only while at least one Import by an Other Import Path resembles the Bank Transaction.
        noLongerHolds -> listOfNotNull(ReviewChoice.AlreadyPresent.takeIf { resembles }, ReviewChoice.ImportAnyway, ReviewChoice.Defer, ReviewChoice.ReUpload)
        own == TransactionStatus.PossibleImportByOtherPath -> listOf(ReviewChoice.AlreadyPresent, ReviewChoice.ImportAnyway, ReviewChoice.Defer)
        // UC-004 BR-001: Needs Review because the Bank Transaction could be a side not settled of a Transfer offers Already Present too, choosing among the Transfer Counterparts it could be.
        own == TransactionStatus.NeedsReview && namesACounterpart -> listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer, ReviewChoice.AlreadyPresent)
        own == TransactionStatus.NeedsReview || own == TransactionStatus.TransferCounterpartChanged -> listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer)
        own == TransactionStatus.DeletedInBudgetApp || own == TransactionStatus.MergedInBudgetApp -> listOf(ReviewChoice.ReUpload)
        // UC-004 BR-001: Outcome Unknown that cannot be retried offers "It is in the Budget App" and "It is not" (A13), which are no Review Decision of its own.
        own == TransactionStatus.OutcomeUnknown && retry == UnknownRetry.CannotBeRetried -> emptyList()
        // UC-004 BR-008: Outcome Unknown waits for the Operator's decision only when the Budget App does not refuse a reused Import Identifier.
        own == TransactionStatus.OutcomeUnknown && (retry ?: if (budgetAppRefusesReusedImportIdentifier) UnknownRetry.Retried else UnknownRetry.WaitsForDecision) == UnknownRetry.WaitsForDecision ->
            listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer)
        else -> emptyList()
    }

    // UC-004 BR-004: A Review Decision is locked while its Bank Transaction is itself Already In Budget App because Slussen sent it.
    /**
     * Whether the Review Decision of a Bank Transaction is locked, from the status [own] the rules give it by itself
     * without its decision: without a decision, only its own Import Identifier held in its Budget Account makes it
     * Already In Budget App (UC-003 BR-003), as do its Sent Records until a read after the send (UC-003 BR-004). Neither
     * the Transfer Decision of its Transfer nor the status of another Transfer Leg locks it; Deleted In Budget App,
     * Merged In Budget App and Outcome Unknown never do. BR-004 also locks a Transfer Leg that is Arrived As Transfer
     * Counterpart, the status its Transfer gives it ([standingOf] passes that status).
     */
    fun locked(own: TransactionStatus): Boolean =
        own == TransactionStatus.AlreadyInBudgetApp || own == TransactionStatus.ArrivedAsTransferCounterpart

    /** [data] with the Review Decision of [storedBankTransaction] replaced by [decision], or removed when it is null. */
    fun withDecision(data: ComparisonData, storedBankTransaction: Long, decision: StoredReviewDecision?): ComparisonData =
        data.copy(reviewDecisions = data.reviewDecisions.filterNot { it.storedBankTransaction == storedBankTransaction } + listOfNotNull(decision))

    // UC-004 BR-006: Slussen works out the status without a decision, and the choices, by the rules of the Comparison from its stored copy, without reading the Budget App.
    /**
     * Where the Bank Transaction [storedBankTransaction] stands in [data], the stored data of the Budget it is compared in
     * (UC-003 BR-021), on the day of [windows]; [notListed] are the Budget Accounts the Budget App's latest list lacked.
     */
    fun standingOf(
        storedBankTransaction: Long,
        data: ComparisonData,
        windows: ComparisonWindows,
        budgetAppRefusesReusedImportIdentifier: Boolean,
        notListed: Set<Long> = emptySet(),
        budgetAppLinksTransfers: Boolean = true,
        /** UC-004 A13: the other Budget Account each linked send named, by Sent Record `id`, from the plan that sent it; null reads it from the Transfer. */
        linkedTo: Map<Long, Long>? = null,
    ): Ruled {
        val transaction = data.bankTransactions.firstOrNull { it.id == storedBankTransaction } ?: return Ruled.NoSuchTransaction
        val bankAccount = data.bankAccounts.firstOrNull { it.id == transaction.bankAccountId } ?: return Ruled.Cannot(Undecidable.BankAccountNotCompared)
        val ground = SentGround(data)
        val mappedInto = data.budgets.firstOrNull { budget -> budget.budgetAccounts.any { it.id == bankAccount.mapping?.budgetAccountId } }
        val budget = mappedInto ?: ground.comparedIn(transaction, bankAccount)?.let { comparedIn -> data.budgets.firstOrNull { it.id == comparedIn.id } }
        if (bankAccount.retired || budget == null) return Ruled.Cannot(Undecidable.BankAccountNotCompared)
        val transfer = data.transfers.firstOrNull { it.id == transaction.transferId }
        val withDecision = ComparisonRules.conclude(data, windows).statuses[storedBankTransaction] ?: return Ruled.Cannot(Undecidable.NotComparedYet)
        val decision = data.reviewDecisions.firstOrNull { it.storedBankTransaction == storedBankTransaction }
        val undecided = withDecision(data, storedBankTransaction, null)
        val withoutDecision = if (decision == null) withDecision else ComparisonRules.conclude(undecided, windows).statuses.getValue(storedBankTransaction)
        val held = ground.copyOf(bankAccount.mapping?.budgetAccountId)
        val ordinary = ComparisonRules.statusOf(transaction, bankAccount, ground.budgetOf(bankAccount.mapping?.budgetAccountId) ?: budget, windows, ground).status
        // UC-003 BR-001: the reasons that say never New that apply to it without its decision, its own and a side not settled of a Transfer (UC-005 BR-010).
        val undecidedNeverNew = ComparisonRules.neverNewOf(undecided, windows)[storedBankTransaction]?.takeIf { ordinary !in EARLIER }
        val noLongerHolds = decision != null && withDecision == TransactionStatus.DecisionNoLongerHolds
        // UC-004 BR-006: a decision that no longer holds because such a reason applies (a Re-upload not yet sent, UC-003 A4) is decided against that reason too.
        val decidedNeverNew by lazy { ComparisonRules.neverNewOf(data, windows)[storedBankTransaction] }
        val neverNew = undecidedNeverNew ?: decidedNeverNew?.takeIf { noLongerHolds }
        val own = when {
            // UC-005 BR-010: Arrived As Transfer Counterpart and Transfer Counterpart Changed come from its Transfer, and decide its choices and its lock.
            withoutDecision == TransactionStatus.ArrivedAsTransferCounterpart || withoutDecision == TransactionStatus.TransferCounterpartChanged -> withoutDecision
            undecidedNeverNew != null -> TransactionStatus.NeedsReview
            else -> ordinary
        }
        // UC-003 BR-007: The Imports by an Other Import Path with the same amount within the Matching Date Window are the ones that resemble it; while reasons that say never New apply, the Budget App Transactions they rest on (UC-004 BR-001).
        val resembling = neverNew?.reasons?.flatMap { it.restsOn }?.distinctBy { it.id }
            ?: ComparisonRules.resembling(transaction, held, windows).filter { it.enteredBy == EnteredBy.OtherImportPath }
        val locked = locked(own)
        val unknownSend = ground.unknownSendOf(storedBankTransaction).takeIf { own == TransactionStatus.OutcomeUnknown }
        val retry = unknownSend?.let { ground.retry(it, budgetAppRefusesReusedImportIdentifier, notListed, budgetAppLinksTransfers, linkedTo) }
        val answered = ground.recordsOf(storedBankTransaction)
            .filter { it.outcome == SentRecordOutcome.OperatorConfirmed || it.outcome == SentRecordOutcome.OperatorSetAside }
            .maxWithOrNull(compareBy<StoredSentRecord>({ it.occurrence }, { it.sentAt ?: Instant.MAX }, { it.id }))
        val setAsideReUpload = answered?.outcome == SentRecordOutcome.OperatorSetAside && decision?.choice == ReviewChoice.ReUpload
        val offered = if (locked || setAsideReUpload) {
            // UC-004 BR-001: the Re-upload of "It is not" is not changed to another choice; it is withdrawn (A13).
            emptyList()
        } else {
            choicesOf(own, noLongerHolds, resembling.isNotEmpty(), budgetAppRefusesReusedImportIdentifier, retry = retry, neverNew = neverNew)
        }
        return Ruled.Stands(
            Standing(
                transaction, bankAccount, budget, decision, own, withoutDecision, withDecision, resembling, transfer, locked,
                choices = offered.filterNot { withheldWhileHeld(it, transfer) },
                cannotBeRetried = !locked && retry == UnknownRetry.CannotBeRetried,
                unknownSend = unknownSend,
                neverNew = neverNew,
                answered = answered,
                canWithdraw = answered != null && canWithdraw(answered, transaction, decision, data),
                // UC-004 BR-001: "It is in the Budget App" for an unknown send that cannot be retried, and for a send set aside whose Re-upload a reason that says never New voided (A13), so that it is never left without a choice.
                itIsInOffered = !locked && (retry == UnknownRetry.CannotBeRetried || (setAsideReUpload && noLongerHolds)),
                // UC-004 BR-001: "It is not" is not offered while a reason that says never New applies: the transaction may be in the Budget App (A13).
                itIsNotOffered = !locked && retry == UnknownRetry.CannotBeRetried && decidedNeverNew == null,
            ),
        )
    }

    /** The statuses of UC-003 BR-001 that stand before the reasons that say never New. */
    private val EARLIER = setOf(
        TransactionStatus.AlreadyInBudgetApp, TransactionStatus.DeletedInBudgetApp, TransactionStatus.MergedInBudgetApp, TransactionStatus.OutcomeUnknown,
        TransactionStatus.CashPositionMove, TransactionStatus.BeforeStartDate, TransactionStatus.TooOld, TransactionStatus.InTheFuture,
    )

    // UC-004 BR-001: "It is in the Budget App" can be withdrawn at any time (A13); "It is not" only while its Re-upload has no Sent Record and nothing of the other side of its Transfer was decided or sent since.
    /** Whether the Operator's answer recorded in [answered] for [transaction] can be withdrawn, with its Review Decision [decision]. */
    private fun canWithdraw(answered: StoredSentRecord, transaction: StoredBankTransaction, decision: StoredReviewDecision?, data: ComparisonData): Boolean {
        if (answered.outcome == SentRecordOutcome.OperatorConfirmed) return true
        val reUploadSent = data.sentRecords.any { it.storedBankTransaction == transaction.id && it != answered && it.occurrence > answered.occurrence }
        if (reUploadSent) return false
        val since = decision?.takeIf { it.choice == ReviewChoice.ReUpload }?.decidedAt ?: return true
        val transfer = data.transfers.firstOrNull { it.id == transaction.transferId }
        val otherLegs = data.bankTransactions.filter { it.id != transaction.id && it.transferId != null && it.transferId == transaction.transferId }.map { it.id }.toSet()
        // UC-004 BR-001: nor a Bank Transaction that could be the other side of its linked send and is no Transfer Leg of its Transfer (A13 step 3, UC-005 BR-010).
        val lateSides = transfer?.takeIf { answered.sentAsTransfer }?.let { linked ->
            val across = if (transaction.amount.thousandths < 0) linked.inflowBudgetAccountId else linked.outflowBudgetAccountId
            val mappedThere = data.bankAccounts.filter { it.mapping?.budgetAccountId == across }.map { it.id }.toSet()
            data.bankTransactions
                .filter { it.bankAccountId in mappedThere && it.transferId != linked.id && it.amount.thousandths == -transaction.amount.thousandths }
                .map { it.id }
                .toSet()
        }.orEmpty()
        val otherSides = otherLegs + lateSides
        if (otherSides.isEmpty()) return true
        val transferDecided = transfer?.decidedAt?.isAfter(since) == true
        val otherDecided = data.reviewDecisions.any { it.storedBankTransaction in otherSides && it.decidedAt.isAfter(since) }
        val otherSent = data.sentRecords.any {
            it.storedBankTransaction in otherSides && it.outcome != SentRecordOutcome.Rejected && (it.sentAt == null || it.sentAt.isAfter(since))
        }
        return !transferDecided && !otherDecided && !otherSent
    }

    // UC-004 BR-009: While its Transfer is held back, a Transfer Leg offers no Re-upload: the Operator changes the Transfer Decision first (UC-005 BR-007).
    /** Whether [choice] is not offered for a Transfer Leg of [transfer] because the Operator holds that Transfer back. */
    private fun withheldWhileHeld(choice: ReviewChoice, transfer: StoredTransfer?): Boolean =
        choice == ReviewChoice.ReUpload && transfer?.decision == TransferDecision.Held

    /** UC-003 BR-009, A4: why the Already Present [decision] does not hold against [copy], or null while it holds. */
    fun whyNoLongerHolds(decision: StoredReviewDecision, copy: List<StoredBudgetAppTransaction>, noLongerHolds: Boolean = false): NoLongerHolds? {
        // UC-003 BR-009: An Import Anyway that came with older data no longer holds once a reason that says "never New" applies (A4, S-B-88).
        if (decision.choice == ReviewChoice.ImportAnyway) return NoLongerHolds.ReasonSinceTheDecision.takeIf { noLongerHolds }
        if (decision.choice != ReviewChoice.AlreadyPresent || ComparisonRules.alreadyPresentHolds(decision, copy)) return null
        val stored = ComparisonRules.chosenOf(decision, copy)
        return when {
            stored == null || stored.state != BudgetAppTransactionState.Present -> NoLongerHolds.NoLongerThere
            stored.budgetAccountId != decision.chosen?.budgetAccountId -> NoLongerHolds.InAnotherBudgetAccount
            else -> NoLongerHolds.AnotherAmount
        }
    }

    /**
     * Steps 3-7, A1-A3, A5-A7 inside O-13: what deciding [choice] for [storedBankTransaction] at [now] stores, with the Budget
     * App Transaction [chosenBudgetAppReference] the Operator named for Already Present, or null when none was named.
     */
    fun decide(
        storedBankTransaction: Long,
        choice: ReviewChoice,
        chosenBudgetAppReference: String?,
        data: ComparisonData,
        windows: ComparisonWindows,
        budgetAppRefusesReusedImportIdentifier: Boolean,
        now: Instant,
        /** The Budget Accounts the Budget App's latest list lacked, as the sheet that showed the choices knows them (UC-004 A13). */
        notListed: Set<Long> = emptySet(),
        /** Whether the Budget App's part declares linked transfers (ADR-001 §4.2.2): a linked send cannot be retried without them. */
        budgetAppLinksTransfers: Boolean = true,
        /** UC-004 A13: the other Budget Account each linked send named, by Sent Record `id`, from the plan that sent it; null reads it from the Transfer. */
        linkedTo: Map<Long, Long>? = null,
    ): Pair<ReviewDecisionWrite?, RuledOutcome> {
        val standing = when (val ruled = standingOf(storedBankTransaction, data, windows, budgetAppRefusesReusedImportIdentifier, notListed, budgetAppLinksTransfers, linkedTo)) {
            is Ruled.Stands -> ruled.standing
            is Ruled.Cannot -> return null to RuledOutcome(ReviewOutcome.NotDecidable(ruled.reason))
            Ruled.NoSuchTransaction -> return null to RuledOutcome(ReviewOutcome.NotFound)
        }
        // UC-004 BR-004: From its Upload on the Review Decision is locked: it cannot be changed or cleared.
        if (standing.locked) return null to RuledOutcome(ReviewOutcome.Locked)
        // UC-004 BR-001: Only a choice its Transaction Status offers is stored.
        if (choice !in standing.choices) return null to RuledOutcome(ReviewOutcome.NotOffered(standing.choices))
        val named = if (choice == ReviewChoice.AlreadyPresent) {
            // UC-004 BR-002: An Already Present decision always names one specific Budget App Transaction among those that resemble the Bank Transaction; the only one is taken without asking (A3).
            val among = if (chosenBudgetAppReference == null) {
                standing.resembling.singleOrNull()
            } else {
                standing.resembling.firstOrNull { it.budgetAppReference == chosenBudgetAppReference }
            }
            among ?: return null to RuledOutcome(ReviewOutcome.ChooseTransaction(standing.resembling.map { resemblingOf(it, standing.budget) }))
        } else {
            null
        }
        // UC-004 BR-002: The Budget Account and the amount of the chosen Budget App Transaction are recorded so that UC-003 BR-009 can recheck the decision.
        val chosen = named?.let { ChosenBudgetAppTransaction(it.budgetAppReference, it.budgetAccountId, it.amount) }
        // UC-004 BR-006: An Import Anyway against a reason that says never New keeps the Budget App Transaction that reason rests on.
        val ruledOn = standing.neverNew?.reasons?.singleOrNull()?.restsOn?.singleOrNull()?.budgetAppReference?.takeIf { choice == ReviewChoice.ImportAnyway }
        return written(standing, StoredReviewDecision(storedBankTransaction, choice, chosen, decidedAt = now, ruledOn = ruledOn), named, data, windows)
    }

    /**
     * UC-004 A13 inside O-13: the Operator's answer for the Bank Transaction [storedBankTransaction] whose send cannot be
     * retried: [inTheBudgetApp] records that send Already Present and drops a Re-upload decision an earlier "It is not"
     * stored; otherwise Re-upload is stored, which sends it once under the next occurrence to its current Account Mapping.
     */
    fun decideUnknownOutcome(
        storedBankTransaction: Long,
        inTheBudgetApp: Boolean,
        data: ComparisonData,
        windows: ComparisonWindows,
        budgetAppRefusesReusedImportIdentifier: Boolean,
        notListed: Set<Long>,
        /** Whether the Budget App's part declares linked transfers (ADR-001 §4.2.2): a linked send cannot be retried without them. */
        budgetAppLinksTransfers: Boolean = true,
        now: Instant,
        /** UC-004 A13: the other Budget Account each linked send named, by Sent Record `id`, from the plan that sent it; null reads it from the Transfer. */
        linkedTo: Map<Long, Long>? = null,
    ): Pair<ReviewDecisionWrite?, RuledOutcome> {
        val standing = when (val ruled = standingOf(storedBankTransaction, data, windows, budgetAppRefusesReusedImportIdentifier, notListed, budgetAppLinksTransfers, linkedTo)) {
            is Ruled.Stands -> ruled.standing
            is Ruled.Cannot -> return null to RuledOutcome(ReviewOutcome.NotDecidable(ruled.reason))
            Ruled.NoSuchTransaction -> return null to RuledOutcome(ReviewOutcome.NotFound)
        }
        if (standing.locked) return null to RuledOutcome(ReviewOutcome.Locked)
        // UC-004 BR-001: The two answers are offered only for an Outcome Unknown that cannot be retried, "It is not" only while no reason that says never New applies, and "It is in the Budget App" also for a set-aside send whose Re-upload such a reason voided (A13).
        val offered = if (inTheBudgetApp) standing.itIsInOffered else standing.itIsNotOffered
        val send = (if (standing.cannotBeRetried) standing.unknownSend else standing.answered)?.takeIf { offered }
            ?: return null to RuledOutcome(ReviewOutcome.NotOffered(standing.choices))
        if (!inTheBudgetApp) {
            // UC-004 BR-001: "It is not" records the send Operator Set Aside and stores the Re-upload decision (A13).
            val reUpload = StoredReviewDecision(storedBankTransaction, ReviewChoice.ReUpload, null, decidedAt = now)
            return written(standing, reUpload, named = null, data, windows, SentRecordChange(send, SentRecordOutcome.OperatorSetAside))
        }
        // UC-004 BR-001: "It is in the Budget App" records the Sent Record Already Present, so that the Bank Transaction is never sent again.
        val decision = standing.decision?.takeUnless { it.choice == ReviewChoice.ReUpload }
        val after = withDecision(data, storedBankTransaction, decision).let { withChoice ->
            withChoice.copy(sentRecords = withChoice.sentRecords.map { if (it == send) it.copy(outcome = SentRecordOutcome.OperatorConfirmed) else it })
        }
        val conclusions = ComparisonRules.conclude(after, windows)
        val status = conclusions.statuses.getValue(storedBankTransaction)
        val facts = DecisionFacts(
            importIdentifier = standing.transaction.importIdentifier,
            bankAccountId = standing.bankAccount.id,
            before = standing.decision?.choice,
            after = decision?.choice,
            named = null,
            hadGiven = standing.withoutDecision,
            now = status,
            inTheBudgetApp = true,
        )
        val write = ReviewDecisionWrite(storedBankTransaction, decision, conclusions, sentRecordChange = SentRecordChange(send, SentRecordOutcome.OperatorConfirmed))
        return write to RuledOutcome(ReviewOutcome.Stored(decision?.choice, status), facts, conclusions.dropped)
    }

    /**
     * UC-004 A13 step 3 inside O-13: withdrawing the Operator's answer for [storedBankTransaction]: its Sent Record is
     * Unknown again, and the Re-upload decision of "It is not" is cleared; a decision that Re-upload replaced is not restored.
     */
    fun withdrawUnknownOutcome(
        storedBankTransaction: Long,
        data: ComparisonData,
        windows: ComparisonWindows,
        budgetAppRefusesReusedImportIdentifier: Boolean,
        notListed: Set<Long>,
        /** Whether the Budget App's part declares linked transfers (ADR-001 §4.2.2): a linked send cannot be retried without them. */
        budgetAppLinksTransfers: Boolean = true,
        /** UC-004 A13: the other Budget Account each linked send named, by Sent Record `id`, from the plan that sent it; null reads it from the Transfer. */
        linkedTo: Map<Long, Long>? = null,
    ): Pair<ReviewDecisionWrite?, RuledOutcome> {
        val standing = when (val ruled = standingOf(storedBankTransaction, data, windows, budgetAppRefusesReusedImportIdentifier, notListed, budgetAppLinksTransfers, linkedTo)) {
            is Ruled.Stands -> ruled.standing
            is Ruled.Cannot -> return null to RuledOutcome(ReviewOutcome.NotDecidable(ruled.reason))
            Ruled.NoSuchTransaction -> return null to RuledOutcome(ReviewOutcome.NotFound)
        }
        val answered = standing.answered?.takeIf { standing.canWithdraw } ?: return null to RuledOutcome(ReviewOutcome.NotOffered(standing.choices))
        val decision = standing.decision?.takeUnless { answered.outcome == SentRecordOutcome.OperatorSetAside && it.choice == ReviewChoice.ReUpload }
        return written(standing, decision, named = null, data, windows, SentRecordChange(answered, SentRecordOutcome.Unknown))
    }

    // UC-004 BR-001: When it differs from a Bank Transaction of the same Bank Account that Slussen already sent only in its payee or memo, or only in its date by no more than the Matching Date Window, Slussen says so and shows that one.
    /** The Bank Transaction of [data] already sent that [storedBankTransaction] could repeat (W4-12, S-B-73), or null. */
    fun sentLookalikeOf(storedBankTransaction: Long, data: ComparisonData, windows: ComparisonWindows): StoredBankTransaction? {
        val transaction = data.bankTransactions.firstOrNull { it.id == storedBankTransaction } ?: return null
        val ground = SentGround(data)
        fun text(value: String?) = ImportIdentifierProtocol.normalisedText(value)
        return data.bankTransactions
            .filter { it.id != transaction.id && it.bankAccountId == transaction.bankAccountId && it.amount == transaction.amount }
            .filter { other -> ground.recordsOf(other.id).any { it.outcome != SentRecordOutcome.Rejected } }
            .firstOrNull { other ->
                val sameText = text(other.payee) == text(transaction.payee) && text(other.memo) == text(transaction.memo)
                val days = abs(ChronoUnit.DAYS.between(other.bookedDate, transaction.bookedDate))
                (other.bookedDate == transaction.bookedDate && !sameText) || (sameText && days in 1..windows.matchingDateWindowDays)
            }
    }

    /** A6 inside O-13: what clearing the Review Decision of [storedBankTransaction] stores. */
    fun clear(
        storedBankTransaction: Long,
        data: ComparisonData,
        windows: ComparisonWindows,
        budgetAppRefusesReusedImportIdentifier: Boolean,
        notListed: Set<Long> = emptySet(),
        /** Whether the Budget App's part declares linked transfers (ADR-001 §4.2.2): a linked send cannot be retried without them. */
        budgetAppLinksTransfers: Boolean = true,
        /** UC-004 A13: the other Budget Account each linked send named, by Sent Record `id`, from the plan that sent it; null reads it from the Transfer. */
        linkedTo: Map<Long, Long>? = null,
    ): Pair<ReviewDecisionWrite?, RuledOutcome> {
        val standing = when (val ruled = standingOf(storedBankTransaction, data, windows, budgetAppRefusesReusedImportIdentifier, notListed, budgetAppLinksTransfers, linkedTo)) {
            is Ruled.Stands -> ruled.standing
            is Ruled.Cannot -> return null to RuledOutcome(ReviewOutcome.NotDecidable(ruled.reason))
            Ruled.NoSuchTransaction -> return null to RuledOutcome(ReviewOutcome.NotFound)
        }
        // UC-004 BR-004: From its Upload on the Review Decision is locked: it cannot be changed or cleared.
        if (standing.locked) return null to RuledOutcome(ReviewOutcome.Locked)
        if (standing.decision == null) return null to RuledOutcome(ReviewOutcome.NothingToClear)
        // UC-004 BR-001: Clearing the Re-upload of "It is not" is the withdrawal of that answer, under the conditions of A13.
        if (standing.setAsideReUpload) {
            return withdrawUnknownOutcome(storedBankTransaction, data, windows, budgetAppRefusesReusedImportIdentifier, notListed, budgetAppLinksTransfers, linkedTo)
        }
        return written(standing, decision = null, named = null, data, windows)
    }

    // UC-004 BR-006: The Bank Transaction has the status that follows from the decision, and clearing gives the status the Comparison gives without a decision.
    /** The write of [decision] in place of the stored one, with the conclusions of the Comparison that follow from it. */
    private fun written(
        standing: Standing,
        decision: StoredReviewDecision?,
        named: StoredBudgetAppTransaction?,
        data: ComparisonData,
        windows: ComparisonWindows,
        /** UC-004 A13: the change of a Sent Record's outcome the Operator's answer, or its withdrawal, makes; null for none. */
        change: SentRecordChange? = null,
    ): Pair<ReviewDecisionWrite, RuledOutcome> {
        val id = standing.transaction.id
        val changed = withDecision(data, id, decision).let { after ->
            if (change == null) after else after.copy(sentRecords = after.sentRecords.map { if (it == change.record) it.copy(outcome = change.outcome) else it })
        }
        val conclusions: ComparisonConclusions = ComparisonRules.conclude(changed, windows)
        val status = conclusions.statuses.getValue(id)
        // UC-004 BR-005: The Transaction Status Slussen had given is the status without a Review Decision, or Decision No Longer Holds when the decision that is replaced or cleared did not hold any more.
        val hadGiven = if (standing.noLongerHolds) TransactionStatus.DecisionNoLongerHolds else standing.withoutDecision
        val facts = DecisionFacts(
            importIdentifier = standing.transaction.importIdentifier,
            bankAccountId = standing.bankAccount.id,
            before = standing.decision?.choice,
            after = decision?.choice,
            named = named,
            hadGiven = hadGiven,
            now = status,
            setAside = change?.outcome == SentRecordOutcome.OperatorSetAside,
            withdrawn = change?.outcome == SentRecordOutcome.Unknown,
        )
        return ReviewDecisionWrite(id, decision, conclusions, sentRecordChange = change) to RuledOutcome(ReviewOutcome.Stored(decision?.choice, status), facts, conclusions.dropped)
    }

    /** One of the Imports by an Other Import Path that resemble a Bank Transaction, as the list of step 4 shows it. */
    fun resemblingOf(stored: StoredBudgetAppTransaction, budget: StoredBudget): ResemblingImport = ResemblingImport(
        stored.budgetAppReference, stored.transactionDate, stored.payee, stored.amount,
        budget.budgetAccounts.firstOrNull { it.id == stored.budgetAccountId }?.name.orEmpty(),
    )
}
