package slussen.core.upload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import slussen.core.operation.WritePermit
import slussen.core.port.ClearingToStore
import slussen.core.port.OutcomeToStore
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredBudget
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadStore
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.budgetapp.BudgetAppReader
import slussen.pluginapi.budgetapp.ClearResult
import slussen.pluginapi.budgetapp.CreateResult
import slussen.pluginapi.budgetapp.ItemOutcome
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.TransactionLookup
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.request.RequestContext
import java.time.Clock

/** What one transaction-send item came to in this Upload (UC-006 steps 8, 9, 13, A8, A9). */
sealed interface ItemResult {
    /** The Budget App created it (Written). */
    data object Written : ItemResult

    /** The Budget App already held its Import Identifier (Already Present). */
    data object AlreadyPresent : ItemResult

    /**
     * A9: the Budget App refused it by itself; it stays available for Upload. [reason] is the Budget App's text, shown in
     * this process only and never stored or journaled; [refusal] the kind of a refusal not about the item.
     */
    data class Rejected(val reason: String, val refusal: FailureKind?) : ItemResult {
        /** Shows no reason (ADR-006 §4). */
        override fun toString(): String = "Rejected"
    }

    /**
     * A8: not confirmed: whether it reached the Budget App is not known; an item that was certainly in no request is
     * [NotSent], never this. [reason] is the Budget App's refusal of a retry of a send whose outcome was
     * not known, which leaves it unknown (UC-006 BR-020), shown in this process only.
     */
    data class Unknown(val reason: String? = null) : ItemResult {
        /** Shows no reason (ADR-006 §4). */
        override fun toString(): String = "Unknown"
    }

    /**
     * S-B-85, S-B-125: it was in no request. [reason] is the part's, which refused it before sending, or null when the
     * Upload stopped before it was sent. Its Sent Record has again the outcome it had before this plan, or is removed.
     */
    data class NotSent(val reason: String?) : ItemResult {
        override fun toString(): String = "NotSent"
    }
}

/** One transaction-send item of the plan with what it came to; [stored] is false when O-8 could not store it. */
data class ItemWritten(val item: UploadPlanItem, val result: ItemResult, val stored: Boolean = true)

/** What a clearing of the plan came to (UC-006 step 10, A11). */
enum class ClearingResult {
    /** The Transfer Counterpart is marked Cleared. */
    Cleared,

    /** A11: it stays uncleared now; the next Upload Plan of the Budget includes it again while Upload as Cleared is on. */
    LeftUncleared,

    /**
     * A11 (S-B-131): the Budget App matched the linked transfer to one it already held, as the Comparison after the Upload
     * read: there is no Transfer Counterpart to clear, now or in a later Upload Plan.
     */
    MatchedByTheBudgetApp,
}

/** One clearing the plan states, a clearing item or a linked transfer's clearing intent, with what it came to. */
data class ClearingDone(val item: UploadPlanItem, val result: ClearingResult)

/** Why the Upload sent nothing more after some point (ADR-007 §6 step 7). */
enum class UploadStop {
    /** The Budget App refused Slussen's credentials (UC-014 BR-005). */
    CredentialsRefused,

    /** The gate refused a request: the operation ended. */
    StoppedByGate,

    /** The Upload's own work was cancelled. */
    Cancelled,

    /** The admitted writer refused a call (ADR-007 §7). */
    NotAdmitted,

    /** A call or a read failed in a way the part's contract does not name; what it reached is not known. */
    Failed,
}

/** Steps 7 and 8 of one confirmed plan: what each item came to, each clearing, and why the sending stopped early, if it did. */
data class Sending(val items: List<ItemWritten>, val clearings: List<ClearingDone>, val stopped: UploadStop?)

/**
 * `slussen.core.upload.UploadExecutor` (ADR-007 §6 steps 7 and 8): sends the transaction-send items of the confirmed
 * plan, and only those, per Budget Account (UC-006 BR-012), through the [AdmittedBudgetAppWriter] with the plan's
 * [WritePermit], and stores each answer at once and uncancellably (O-8, W4-13): no scope around a call of the part
 * throws on its return, and a cancellation while a call runs is answered `Unknown` by the part for what it did not
 * answer. Then the clearings the plan states (O-14). A refusal of the credentials or by the gate sends nothing more.
 */
internal class UploadExecutor(
    private val admitted: AdmittedBudgetAppWriter,
    private val reader: BudgetAppReader,
    private val uploads: UploadStore,
    private val clock: Clock,
) {
    suspend fun send(permit: WritePermit, budget: StoredBudget, items: List<UploadPlanItem>, context: RequestContext): Sending {
        val written = mutableListOf<ItemWritten>()
        var stopped: UploadStop? = null
        // UC-006 BR-012: Each Budget Account is written in its own call, so that a failure stays within it.
        val byBudgetAccount = items.filter { it.kind != UploadWriteKind.ClearCounterpart }.groupBy { it.budgetAccountId }
        for ((budgetAccountId, sends) in byBudgetAccount) {
            if (stopped == null && !currentCoroutineContext().isActive) stopped = UploadStop.Cancelled
            if (stopped != null) {
                // ADR-007 §6 step 7: after the Upload stopped, the items of the Budget Accounts not sent yet were certainly in no request: NotSent (S-B-125).
                written += stored(permit, budgetAccountId, sends.map { it to ItemResult.NotSent(null) })
                continue
            }
            var failed: UploadStop? = null
            var left = true
            val answer = try {
                admitted.create(permit, sends, context)
            } catch (refused: WriteNotAdmitted) {
                // Refused or failed before the part was called: nothing of the call left, and it is never told as one that may have arrived.
                failed = if (currentCoroutineContext().isActive) UploadStop.NotAdmitted else UploadStop.Cancelled
                left = false
                null
            } catch (failure: Exception) {
                // The part's call failed in a way its contract does not name: it may have reached the Budget App; its items are Unknown, and nothing more is sent.
                failed = if (failure is CancellationException) UploadStop.Cancelled else UploadStop.Failed
                null
            }
            val results: List<Pair<UploadPlanItem, ItemResult>> = when (answer) {
                null -> {
                    stopped = failed
                    sends.map { it to if (left) ItemResult.Unknown() else ItemResult.NotSent(null) }
                }
                is CreateResult.Answered -> sends.mapIndexed { index, item -> item to resultOf(item, answer.outcomes.getOrNull(index)) }
                // UC-014 BR-005: The Budget App refused the credentials: no item is Rejected, and nothing more is sent. Here none was in a request, so each is NotSent (S-B-125).
                CreateResult.CredentialsRefused -> {
                    stopped = UploadStop.CredentialsRefused
                    sends.map { it to ItemResult.NotSent(null) }
                }
                // S-B-125: refused to the request that held the items: each has its own outcome, Unknown for one that was in it.
                is CreateResult.CredentialsRefusedOnSending -> {
                    stopped = UploadStop.CredentialsRefused
                    sends.mapIndexed { index, item -> item to resultOf(item, answer.outcomes.getOrNull(index)) }
                }
                is CreateResult.StoppedByGate -> {
                    stopped = UploadStop.StoppedByGate
                    sends.map { it to ItemResult.NotSent(null) }
                }
            }
            written += stored(permit, budgetAccountId, results)
        }
        if (stopped != null) return Sending(written, emptyList(), stopped)
        val clearings = clear(permit, budget, items, written, context)
        return Sending(written, clearings.first, clearings.second)
    }

    /** The answer [outcome] for [item] as the Upload records it (ADR-001 §4.2.1 F-2; UC-006 A8, A9, BR-020; S-B-85). */
    private fun resultOf(item: UploadPlanItem, outcome: ItemOutcome?): ItemResult = when (outcome) {
        is ItemOutcome.Created -> ItemResult.Written.also { createdReferences[item.position] = outcome.reference }
        is ItemOutcome.AlreadyPresent -> ItemResult.AlreadyPresent.also { outcome.reference?.let { presentReferences[item.position] = it } }
        // UC-006 BR-020: Rejected is recorded only for a send no earlier request of which can have been stored: a first send, or a retry of a Rejected one; a refusal of a retry of a send whose outcome is not known leaves it unknown, with the reason shown.
        is ItemOutcome.Rejected -> if (item.reusedOutcome == null || item.reusedOutcome == SentRecordOutcome.Rejected) {
            ItemResult.Rejected(outcome.reason, outcome.refusal)
        } else {
            ItemResult.Unknown(outcome.reason)
        }
        is ItemOutcome.NotSent -> ItemResult.NotSent(outcome.reason)
        // A8 of UC-006: an item the part did not answer is Unknown, never written.
        ItemOutcome.Unknown, null -> ItemResult.Unknown()
    }

    /**
     * O-8 for one Budget Account, at once and uncancellably, so that no cancellation loses an answer already received
     * (W4-13). When it cannot be stored, the Sent Records stay Not Yet Known and O-9 makes them Unknown (ADR-007 §8).
     */
    private suspend fun stored(permit: WritePermit, budgetAccountId: Long, results: List<Pair<UploadPlanItem, ItemResult>>): List<ItemWritten> =
        withContext(NonCancellable) {
            val outcomes = results.map { (item, result) ->
                when (result) {
                    ItemResult.Written -> OutcomeToStore.Written(item.position, requireNotNull(createdReferences[item.position]))
                    ItemResult.AlreadyPresent -> OutcomeToStore.AlreadyPresent(item.position, presentReferences[item.position])
                    is ItemResult.Rejected -> OutcomeToStore.Rejected(item.position)
                    is ItemResult.Unknown -> OutcomeToStore.Unknown(item.position)
                    is ItemResult.NotSent -> OutcomeToStore.NotSent(item.position)
                }
            }
            val stored = try {
                uploads.recordOutcomes(permit.planId, budgetAccountId, outcomes)
                true
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                false
            }
            results.map { (item, result) -> ItemWritten(item, result, stored) }
        }

    // UC-006 BR-009: When both Transfer Legs are present and Upload as Cleared is on, the Transfer Counterpart is marked Cleared in the same Upload.
    /**
     * Step 8: only what the confirmed plan states is cleared. A linked transfer whose clearing intent is true and that was
     * created now is resolved by the defined read of its created leg and of the transaction its link names; a clearing
     * item names its counterpart. Each result is stored by O-14 at once and uncancellably.
     */
    private suspend fun clear(
        permit: WritePermit,
        budget: StoredBudget,
        items: List<UploadPlanItem>,
        written: List<ItemWritten>,
        context: RequestContext,
    ): Pair<List<ClearingDone>, UploadStop?> {
        val done = mutableListOf<ClearingDone>()
        val references = budget.budgetAccounts.associate { it.id to it.budgetAppReference }
        for (item in items) {
            if (!currentCoroutineContext().isActive) return done to UploadStop.Cancelled
            when (item.kind) {
                UploadWriteKind.Create -> Unit
                UploadWriteKind.LinkedTransfer -> {
                    if (item.clearCounterpart != true) continue
                    val created = written.firstOrNull { it.item == item }
                    val leg = createdReferences[item.position]
                    // A11 of UC-006: when the leg's result was not Created, nothing is cleared now; the next Comparison reconciles the counterpart.
                    if (created?.result != ItemResult.Written || leg == null) {
                        done += ClearingDone(item, ClearingResult.LeftUncleared)
                        continue
                    }
                    val found = try {
                        resolve(budget, item, leg, references, context)
                    } catch (failure: Exception) {
                        // A read that failed resolves nothing; a cancellation ends the clearing.
                        if (failure is CancellationException) return (done + ClearingDone(item, ClearingResult.LeftUncleared)) to UploadStop.Cancelled
                        Resolved.NoMatch
                    }
                    when (val resolved = found) {
                        Resolved.Refused -> return (done + ClearingDone(item, ClearingResult.LeftUncleared)) to UploadStop.CredentialsRefused
                        Resolved.NoMatch -> done += ClearingDone(item, ClearingResult.LeftUncleared)
                        is Resolved.Counterpart -> {
                            // S-B-119: the counterpart as just read decides; one already cleared or settled is recorded Cleared and no write is sent.
                            val cleared = if (resolved.alreadyCleared) {
                                true
                            } else {
                                admitted.resolvedFor(permit, item, resolved.reference)
                                markCleared(permit, item, resolved.reference, context) == ClearResult.Cleared
                            }
                            withContext(NonCancellable) {
                                storeQuietly(
                                    ClearingToStore.NewCounterpart(
                                        permit.planId, item.position, item.transferBudgetAccountId ?: item.budgetAccountId, resolved.reference, cleared, clock.instant(),
                                    ),
                                )
                            }
                            done += ClearingDone(item, if (cleared) ClearingResult.Cleared else ClearingResult.LeftUncleared)
                        }
                    }
                }
                UploadWriteKind.ClearCounterpart -> {
                    val counterpartId = item.transferCounterpartId
                    val reference = item.counterpartReference
                    if (counterpartId == null || reference == null) {
                        done += ClearingDone(item, ClearingResult.LeftUncleared)
                        continue
                    }
                    // S-B-119: the counterpart is read right before it is marked: one already cleared or settled is recorded Cleared and no write is sent; one the read cannot find or did not answer is not written now (A11).
                    val now = try {
                        standingOf(budget, item, reference, references, context)
                    } catch (failure: Exception) {
                        if (failure is CancellationException) return (done + ClearingDone(item, ClearingResult.LeftUncleared)) to UploadStop.Cancelled
                        Standing.Unusable
                    }
                    val cleared = when (now) {
                        Standing.Refused -> return (done + ClearingDone(item, ClearingResult.LeftUncleared)) to UploadStop.CredentialsRefused
                        Standing.Unusable -> false
                        Standing.AlreadyCleared -> true
                        Standing.Uncleared -> markCleared(permit, item, reference, context) == ClearResult.Cleared
                    }
                    // UC-006 BR-010: A Transfer Counterpart that could not be marked Cleared stays uncleared and is planned again while Upload as Cleared is on (A11).
                    if (cleared) withContext(NonCancellable) { storeQuietly(ClearingToStore.Cleared(counterpartId, clock.instant())) }
                    done += ClearingDone(item, if (cleared) ClearingResult.Cleared else ClearingResult.LeftUncleared)
                }
            }
        }
        return done to null
    }

    private suspend fun markCleared(permit: WritePermit, item: UploadPlanItem, reference: String, context: RequestContext): ClearResult? = try {
        admitted.clear(permit, item, reference, context)
    } catch (failure: Exception) {
        // Refused by the admitted writer, or failed: not marked Cleared now (A11).
        null
    }

    private suspend fun storeQuietly(clearing: ClearingToStore) {
        try {
            uploads.recordClearing(clearing)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // A11 of UC-006: not stored as Cleared, the counterpart stays uncleared; the next Comparison reconciles it from the stored links.
        }
    }

    private sealed interface Resolved {
        /** [alreadyCleared]: the read found it cleared or settled already (S-B-119). */
        data class Counterpart(val reference: String, val alreadyCleared: Boolean) : Resolved

        data object NoMatch : Resolved

        data object Refused : Resolved
    }

    /**
     * ADR-007 §6 step 8 (B-01, S-B-87): the created leg read by its reference gives its link; the transaction the link names
     * is read for its Budget Account and amount. Only a link to a transaction in the item's other Budget Account whose
     * amount is the opposite of the leg's is the counterpart; anything else clears nothing now.
     */
    private suspend fun resolve(
        budget: StoredBudget,
        item: UploadPlanItem,
        leg: String,
        references: Map<Long, String>,
        context: RequestContext,
    ): Resolved {
        val otherAccount = item.transferBudgetAccountId?.let(references::get) ?: return Resolved.NoMatch
        val amount = item.amount ?: return Resolved.NoMatch
        val link = when (val read = reader.readTransaction(budget.budgetAppReference, leg, context)) {
            is ReadResult.Answered -> (read.value as? TransactionLookup.Found)?.transaction?.transferLink ?: return Resolved.NoMatch
            ReadResult.CredentialsRefused -> return Resolved.Refused
            else -> return Resolved.NoMatch
        }
        if (link.budgetAccountReference != otherAccount) return Resolved.NoMatch
        val other = when (val read = reader.readTransaction(budget.budgetAppReference, link.transactionReference, context)) {
            is ReadResult.Answered -> (read.value as? TransactionLookup.Found)?.transaction ?: return Resolved.NoMatch
            ReadResult.CredentialsRefused -> return Resolved.Refused
            else -> return Resolved.NoMatch
        }
        if (other.budgetAccountReference != otherAccount || other.amount.thousandths != -amount.thousandths) return Resolved.NoMatch
        return Resolved.Counterpart(link.transactionReference, alreadyCleared = other.cleared)
    }

    /** What the read of a clearing item's counterpart, right before marking it, found (S-B-119). */
    private enum class Standing { Uncleared, AlreadyCleared, Unusable, Refused }

    /**
     * S-B-119: the counterpart of a clearing item read by its reference right before `markCleared`: a Budget App's marker
     * of a settled transaction reads as cleared, and marking such a one would take it back to cleared (E-10 (28)). Found in the item's Budget Account and uncleared, it is marked; cleared there, it is recorded Cleared
     * without a write; not found there, or no answer, nothing is written now.
     */
    private suspend fun standingOf(
        budget: StoredBudget,
        item: UploadPlanItem,
        reference: String,
        references: Map<Long, String>,
        context: RequestContext,
    ): Standing {
        val found = when (val read = reader.readTransaction(budget.budgetAppReference, reference, context)) {
            is ReadResult.Answered -> (read.value as? TransactionLookup.Found)?.transaction ?: return Standing.Unusable
            ReadResult.CredentialsRefused -> return Standing.Refused
            else -> return Standing.Unusable
        }
        if (found.budgetAccountReference != references[item.budgetAccountId]) return Standing.Unusable
        return if (found.cleared) Standing.AlreadyCleared else Standing.Uncleared
    }

    /** The Budget App identifier of each item created in this Upload, by its position, for O-8 and the clearing read. */
    private val createdReferences = mutableMapOf<Int, String>()

    /** The Budget App identifier an Already Present answer gave, by position; most give none (ADR-001 §4.2.5). */
    private val presentReferences = mutableMapOf<Int, String>()
}
