package slussen.core.upload

import slussen.core.operation.WritePermit
import slussen.core.port.ConnectionStore
import slussen.core.port.StoredBudget
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadStore
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.budgetapp.BudgetAppWriter
import slussen.pluginapi.budgetapp.ClearResult
import slussen.pluginapi.budgetapp.CreateItem
import slussen.pluginapi.budgetapp.CreateResult
import slussen.pluginapi.request.RequestContext

/**
 * The admitted writer refused a call before anything was sent (ADR-007 §7): no permit, a permit that no longer holds, or
 * a call that does not belong to the confirmed plan. Nothing of the call left.
 */
class WriteNotAdmitted(why: String) : IllegalStateException(why)

/**
 * The only caller of the Budget App part's [BudgetAppWriter] (ADR-007 §7, ADR-001 §5, Konsist K-05, bytecode rule B-04):
 * the raw writer is wrapped here as soon as `slussen.app.di` hands it over. Every call takes the [WritePermit] the
 * coordinator issued for the confirmed plan being written, and before calling the part it checks that the permit holds
 * and that the call belongs to that plan: a `create` of transaction-send items of the plan, all of one Budget Account of
 * the plan's Budget, each sent once; a `markCleared` of a clearing item of the plan, or of the counterpart resolved for a
 * linked transfer of the plan whose clearing intent is true (W4-13). Otherwise it sends nothing and fails the call with
 * [WriteNotAdmitted]. The raw writer checks neither.
 */
class AdmittedBudgetAppWriter internal constructor(
    private val raw: BudgetAppWriter,
    private val uploads: UploadStore,
    private val connections: ConnectionStore,
) {
    /** The positions of each plan handed to the part already, so that no item and no clearing is sent twice. */
    private val handed = mutableMapOf<Long, MutableSet<Int>>()
    private val clearedOnce = mutableMapOf<Long, MutableSet<Int>>()

    /** The Bank Transactions of each plan handed to the part already: one send of each (the audit, owed to C5b). */
    private val handedTransactions = mutableMapOf<Long, MutableSet<Long>>()

    /** The counterpart references resolved for a linked transfer's clearing (ADR-007 §6 step 8), by plan and position. */
    private val resolved = mutableMapOf<Long, MutableMap<Int, String>>()

    // UC-006 BR-001: Slussen writes to the Budget App only after the Operator confirms an Upload Plan.
    /**
     * Sends [items], transaction-send items of the plan of [permit], all of one Budget Account, through the part in one
     * call, exactly as the plan states them (ADR-001 §4.2.4).
     */
    suspend fun create(permit: WritePermit, items: List<UploadPlanItem>, context: RequestContext): CreateResult {
        val (budgetReference, payload) = beforeTheCall { checkedCreate(permit, items) }
        return raw.create(budgetReference, payload, context)
    }

    /**
     * Runs the checks before a call of the part: whatever fails there, a storage error or a cancellation included, is
     * [WriteNotAdmitted], since nothing of the call left (the audit: never told as one that may have arrived).
     */
    private suspend fun <T> beforeTheCall(checks: suspend () -> T): T = try {
        checks()
    } catch (refused: WriteNotAdmitted) {
        throw refused
    } catch (failure: Exception) {
        throw WriteNotAdmitted("The call could not be checked, so nothing of it was sent.")
    }

    private suspend fun checkedCreate(permit: WritePermit, items: List<UploadPlanItem>): Pair<String, List<CreateItem>> {
        val budget = admittedBudget(permit)
        if (items.isEmpty()) throw WriteNotAdmitted("A call holds at least one item.")
        val planned = uploads.itemsOf(permit.planId)
        // ADR-007 §7: only transaction-send items of the confirmed plan, exactly as it states them.
        if (!items.all { it.kind != UploadWriteKind.ClearCounterpart && it in planned }) throw WriteNotAdmitted("An item is not one of the confirmed plan.")
        // UC-006 BR-012: one Budget Account for each call (W4-13).
        val budgetAccountId = items.map { it.budgetAccountId }.distinct().singleOrNull() ?: throw WriteNotAdmitted("A call writes to one Budget Account.")
        val references = budget.budgetAccounts.associate { it.id to it.budgetAppReference }
        val budgetAccount = references[budgetAccountId] ?: throw WriteNotAdmitted("The Budget Account is not of the plan's Budget.")
        val positions = items.map { it.position }
        val transactions = items.map { it.storedBankTransaction ?: throw WriteNotAdmitted("A send names its Bank Transaction.") }
        val sent = synchronized(handed) { handed.getOrPut(permit.planId) { mutableSetOf() } }
        val sentTransactions = synchronized(handedTransactions) { handedTransactions.getOrPut(permit.planId) { mutableSetOf() } }
        synchronized(sent) {
            // UC-006 BR-006: no item of a plan is handed to the part twice, and no Bank Transaction is sent by two items.
            if (positions.toSet().size != positions.size || positions.any { it in sent }) throw WriteNotAdmitted("An item was handed to the Budget App already.")
            if (transactions.toSet().size != transactions.size || transactions.any { it in sentTransactions }) {
                throw WriteNotAdmitted("A Bank Transaction was handed to the Budget App already.")
            }
            sent += positions
            sentTransactions += transactions
        }
        val payload = items.map { item ->
            val other = item.transferBudgetAccountId?.let { references[it] ?: throw WriteNotAdmitted("The other Budget Account is not of the plan's Budget.") }
            if (item.kind == UploadWriteKind.LinkedTransfer && other == null) throw WriteNotAdmitted("A linked transfer names its other Budget Account.")
            CreateItem(
                budgetAccountReference = budgetAccount,
                importIdentifier = item.importIdentifier ?: throw WriteNotAdmitted("A send carries its Import Identifier."),
                date = item.bookedDate ?: throw WriteNotAdmitted("A send carries its date."),
                amount = item.amount ?: throw WriteNotAdmitted("A send carries its amount."),
                payee = item.payeeSent,
                memo = item.memoSent,
                cleared = item.cleared ?: false,
                transferBudgetAccountReference = other,
            )
        }
        return budget.budgetAppReference to payload
    }

    /**
     * ADR-007 §6 step 8: the Transfer Counterpart [counterpartReference] the read of the leg created by the linked transfer
     * [item] resolved, which [clear] may then mark Cleared.
     */
    internal fun resolvedFor(permit: WritePermit, item: UploadPlanItem, counterpartReference: String) {
        synchronized(resolved) { resolved.getOrPut(permit.planId) { mutableMapOf() }[item.position] = counterpartReference }
    }

    // UC-006 BR-011: Marking a Transfer Counterpart Cleared is the only change Slussen makes to an existing Budget App Transaction, only for one created by a Transfer Slussen uploaded.
    /**
     * Marks Cleared, through the part, the Transfer Counterpart [counterpartReference] of [item]: a clearing item of the
     * plan naming it, or a linked transfer of the plan whose clearing intent is true and whose counterpart was resolved as
     * it (ADR-007 §6 step 8).
     */
    suspend fun clear(permit: WritePermit, item: UploadPlanItem, counterpartReference: String, context: RequestContext): ClearResult {
        val budgetReference = beforeTheCall { checkedClear(permit, item, counterpartReference) }
        return raw.markCleared(budgetReference, counterpartReference, context)
    }

    private suspend fun checkedClear(permit: WritePermit, item: UploadPlanItem, counterpartReference: String): String {
        val budget = admittedBudget(permit)
        if (item !in uploads.itemsOf(permit.planId)) throw WriteNotAdmitted("The clearing is not one of the confirmed plan.")
        val belongs = when (item.kind) {
            UploadWriteKind.ClearCounterpart -> item.counterpartReference == counterpartReference
            UploadWriteKind.LinkedTransfer -> item.clearCounterpart == true &&
                synchronized(resolved) { resolved[permit.planId]?.get(item.position) } == counterpartReference
            UploadWriteKind.Create -> false
        }
        if (!belongs) throw WriteNotAdmitted("The counterpart is not the one the plan marks Cleared.")
        if (budget.budgetAccounts.none { it.id == item.budgetAccountId }) throw WriteNotAdmitted("The clearing is not in the plan's Budget.")
        val done = synchronized(clearedOnce) { clearedOnce.getOrPut(permit.planId) { mutableSetOf() } }
        synchronized(done) {
            if (!done.add(item.position)) throw WriteNotAdmitted("The clearing was sent already.")
        }
        return budget.budgetAppReference
    }

    /** The Budget of the plan [permit] is for, while the permit holds; otherwise the call fails before anything is sent. */
    private suspend fun admittedBudget(permit: WritePermit): StoredBudget {
        // ADR-007 §7: no permit exists outside steps 7 and 8 of a plan the Operator confirmed.
        if (!permit.holds()) throw WriteNotAdmitted("No write permit holds for this plan.")
        val plan = uploads.plan(permit.planId) ?: throw WriteNotAdmitted("The plan is not stored.")
        return connections.budgets().firstOrNull { it.id == plan.budgetId } ?: throw WriteNotAdmitted("The plan's Budget is not stored.")
    }
}
