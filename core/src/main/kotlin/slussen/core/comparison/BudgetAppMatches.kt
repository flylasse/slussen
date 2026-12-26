package slussen.core.comparison

import slussen.core.port.BudgetAppTransactionState
import slussen.core.port.StoredBudgetAppTransaction

/**
 * The matches the Budget App made between two transactions of the stored copy [copy] (`BUDGET_APP_TRANSACTION.matched_reference`,
 * S-B-128; ADR-001 §4.2.3): either of the two may name the other, and a read can leave out the import. Pure.
 */
class BudgetAppMatches(copy: List<StoredBudgetAppTransaction>) {
    private val present = copy.filter { it.state == BudgetAppTransactionState.Present }
    private val presentByReference = present.associateBy { it.budgetAppReference }
    private val naming = present.filter { it.matchedReference != null }.groupBy { it.matchedReference!! }

    /**
     * The present transaction that the one Slussen sent is matched to, or null: the one that names it, by its reference in
     * the copy ([sent]) or the one the Budget App answered ([reference]), or the one it names itself.
     */
    fun of(sent: StoredBudgetAppTransaction?, reference: String?): StoredBudgetAppTransaction? =
        presentByReference[sent?.matchedReference] ?: listOfNotNull(sent?.budgetAppReference, reference).firstNotNullOfOrNull { naming[it]?.first() }
}
