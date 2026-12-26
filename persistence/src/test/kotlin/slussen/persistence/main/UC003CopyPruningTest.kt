package slussen.persistence.main

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.BudgetAppTransactionState
import slussen.core.port.EnteredBy
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import java.time.LocalDate

/**
 * O-4's pruning after a complete first read in `slussen.db` on the JVM (UC-003 BR-004, ADR-002 §3; review C4): the body
 * of [CopyPruningDao.pruneAfterAFirstRead] run on a list-backed subclass of the DAO (the SQL and O-4's transaction around
 * it are proven on a device in `UC003FirstUploadMatchingReadsPersistenceIT`). Invented data only (C-005).
 */
@DisplayName("UC-003: Compare With the Budget App, O-4's pruning after a first read on the JVM")
class UC003CopyPruningTest {
    private val from: LocalDate = LocalDate.of(2026, 7, 1)

    /** `budget_app_transaction` of one Budget as a list. */
    private class ListedCopy(val held: MutableList<BudgetAppTransactionEntity>) : CopyPruningDao() {
        override suspend fun copyOf(budgetId: Long): List<BudgetAppTransactionEntity> = held.toList()

        override suspend fun setState(ids: List<Long>, state: String) {
            held.replaceAll { if (it.id in ids) it.copy(state = state) else it }
        }
    }

    private fun stored(id: Long, reference: String, date: LocalDate, state: BudgetAppTransactionState = BudgetAppTransactionState.Present) = BudgetAppTransactionEntity(
        id = id, budgetAccountId = 7, budgetAppReference = reference, transactionDate = date, amount = -20_000, payee = "PLANTED-PAYEE",
        memo = null, importIdentifier = null, enteredBy = EnteredBy.TypedEntry.text, transferLinkReference = null, mergedIntoReference = null,
        cleared = false, approved = false, state = state.text,
    )

    private fun read(reference: String, date: LocalDate) =
        BudgetAppTransactionRead(reference, "ba-checking", date, Amount(-20_000), "PLANTED-PAYEE", null, null, EntryKind.Typed, null, ReadState.Present, cleared = false, approved = false)

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004", "BR-016"])
    @DisplayName("BR-004: a Present transaction of the copy dated within the read period that the first read did not return is set to Deleted; one returned, one dated before the period and one already merged are left as they are")
    fun aCompleteFirstReadPrunesWithinTheReadPeriodOnly() = runTest {
        val copy = ListedCopy(
            mutableListOf(
                stored(1, "ynab-gone", from.plusDays(10)),
                stored(2, "ynab-kept", from.plusDays(10)),
                stored(3, "ynab-older", from.minusDays(1)),
                stored(4, "ynab-merged", from.plusDays(3), BudgetAppTransactionState.Merged),
                stored(5, "ynab-first-day", from),
            ),
        )

        val pruned = copy.pruneAfterAFirstRead(1, listOf(read("ynab-kept", from.plusDays(10))), from)

        assertEquals(2, pruned)
        assertEquals(
            listOf("Deleted", "Present", "Present", "Merged", "Deleted"),
            copy.held.map { it.state },
        )
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004"])
    @DisplayName("BR-004 (S-B-122): O-4 keeps Present what a returned transaction names as its match, and the other side linked to it")
    fun aFirstReadKeepsWhatAReturnedTransactionNamesAsItsMatch() = runTest {
        val copy = ListedCopy(
            mutableListOf(
                stored(1, "ynab-import", from.plusDays(10)).copy(transferLinkReference = "ynab-side"),
                stored(2, "ynab-side", from.plusDays(10)).copy(transferLinkReference = "ynab-import"),
                stored(3, "ynab-gone", from.plusDays(10)),
            ),
        )

        assertEquals(1, copy.pruneAfterAFirstRead(1, listOf(read("ynab-typed", from.plusDays(10)).copy(matchedReference = "ynab-import")), from))

        assertEquals(listOf("Present", "Present", "Deleted"), copy.held.map { it.state })
    }
}
