package slussen.core.status

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.identity.IdentifierKeys
import slussen.core.port.BankAccountType
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.StoredAccountMapping
import slussen.core.port.StoredBankAccount
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import slussen.testing.TestSlice
import java.time.Duration

/**
 * Check Import Status (UC-008): the Blocked Reason of a Bank Account without an identifier key (BR-006, S-B-100): one
 * left on version 1 by a Migration to `slussen.db` version 7 that a Sent Record or a collision refused (ADR-008 §2a).
 * [IdentifierKeys.lacksKey] reads the stored key. Invented data only.
 */
@DisplayName("UC-008: Check Import Status, a Bank Account without an identifier key")
class UC008IdentifierKeyBlockedTest {
    private val slice = TestSlice()
    private val now = slice.clock.instant()

    private suspend fun checking(key: slussen.core.identity.IdentifierKey? = slussen.core.identity.IdentifierKeys.generated("00000000-0000-4000-8000-000000007001")): Pair<Long, Long> {
        val listed = ExampleData.budgetsRead().map { budget ->
            BudgetToServe(budget.reference, budget.name, budget.currency, budget.budgetAccounts.map { BudgetAccountToStore(it.reference, it.name, it.balance) })
        }
        slice.connectionStore.serveBudgets(listed, listed.map { it.budgetAppReference }.toSet(), now.minus(Duration.ofDays(3)))
        val household = slice.connectionStore.budgets().single { it.name == "Household" }
        slice.connectionStore.bankAccountList += StoredBankAccount(
            7001, "00000000-0000-4000-8000-000000007001", slice.connectionStore.bankNamed("Kestrel Bank").id, null, slice.feedsId, null, null,
            "Kestrel Checking", USD, BankAccountType.Checking, null, "acct-7001", null, null, now.minus(Duration.ofDays(30)), false, null, null,
            StoredAccountMapping(7002, 7001, household.budgetAccounts.single { it.name == "Checking" }.id, null),
            importIdentifierKey = key,
        )
        return household.id to 7001L
    }

    private suspend fun blocked(budgetId: Long, bankAccountId: Long): List<Blocked> =
        slice.status.workspace(budgetId).bankAccounts.single { it.bankAccountId == bankAccountId }.blocked

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("BR-006 (S-B-100): a Bank Account with an identifier key has no Blocked Reason for it")
    fun aBankAccountWithAKeyIsNotBlockedForIt() = runTest {
        val (budget, checking) = checking()

        assertFalse(IdentifierKeys.lacksKey(slice.connectionStore.bankAccountList.single()))
        assertFalse(blocked(budget, checking).any { it.reason == BlockedReason.NoImportIdentifierKey })
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("BR-006 (S-B-100): a Bank Account without an identifier key shows that nothing of it is uploaded, with Start Over as the action that gives it one")
    fun aBankAccountWithoutAKeyIsBlocked() = runTest {
        val (budget, checking) = checking(key = null)

        assertTrue(IdentifierKeys.lacksKey(slice.connectionStore.bankAccountList.single()))
        assertEquals(
            listOf(Blocked(BlockedReason.NoImportIdentifierKey, Remedy.StartOver, null, "Kestrel Checking")),
            blocked(budget, checking).filter { it.reason == BlockedReason.NoImportIdentifierKey },
        )
    }
}
