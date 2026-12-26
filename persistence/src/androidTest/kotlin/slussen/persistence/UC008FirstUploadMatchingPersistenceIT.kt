package slussen.persistence

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetReadToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.ChecksConfirmed
import slussen.core.port.ComparisonConclusions
import slussen.core.port.CoordinatorMode
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.NumberSetting
import slussen.core.port.SettingChange
import slussen.core.port.SettingFollowUp
import slussen.core.port.SettingValue
import slussen.core.port.StartKind
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * O-12 `confirmChecks` of First Upload Matching in `slussen.db` on a device or emulator (ADR-002 §3; UC-008 A9, BR-009;
 * UC-006 BR-017): the confirmation closes every open one only when each has `compared_at`, all or nothing, with
 * `state_version` raised, and leaves no read owed by a Budget not served (review C3). The opening (O-12 `openCheck`) is in
 * `UC003FirstUploadMatchingReadsPersistenceIT`. Invented data only (C-005).
 */
@DisplayName("UC-008: Check Import Status, A9 First Upload Matching, on the device")
class UC008FirstUploadMatchingPersistenceIT {
    private val now = Instant.parse("2026-10-15T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val usd = CurrencyCode("USD")

    @BeforeEach
    fun fresh() = DeviceFiles.wipe()

    private fun SlussenStorage.close() {
        main.close(); device.close(); journal.close()
    }

    private suspend fun SlussenStorage.stateVersion(): Long = checkNotNull(main.coordinator().stateVersion())

    private fun budget(reference: String, name: String) = BudgetToServe(reference, name, usd, listOf(BudgetAccountToStore("ba-$reference", "Checking $name", Amount(0))))

    /** Household served and read once with one transaction in its copy, Old Fund stored as not served (as a First Upload Matching stores one) and read once. */
    private suspend fun readOnce(storage: SlussenStorage): Map<String, Long> {
        storage.connections.serveBudgets(listOf(budget("household", "Household")), setOf("household"), now)
        storage.connections.keepListedBudgets(listOf(budget("old", "Old Fund")), now)
        val ids = storage.connections.budgets().associate { it.name to it.id }
        val held = BudgetAppTransactionRead(
            "ynab-1", "ba-household", LocalDate.of(2026, 10, 12), Amount(-20_000), "PLANTED-PAYEE", null, "SLS2-${"a".repeat(26)}",
            EntryKind.Imported, null, ReadState.Present, cleared = false, approved = false,
        )
        storage.comparisons.applyChangeSet(BudgetReadToStore(ids.getValue("Household"), null, listOf(held), ChangeCursor("c-household"), emptyMap(), now))
        storage.comparisons.applyChangeSet(BudgetReadToStore(ids.getValue("Old Fund"), null, emptyList(), ChangeCursor("c-old"), emptyMap(), now))
        storage.comparisons.applyComparison(ids.values.toSet()) { ComparisonConclusions(statuses = emptyMap()) }
        return ids
    }

    /** O-5 of a Comparison that read every Budget the Budget App lists (UC-003 BR-019). */
    private suspend fun comparedEveryBudget(storage: SlussenStorage, ids: Map<String, Long>) {
        storage.comparisons.applyComparison(ids.values.toSet(), now) { ComparisonConclusions(statuses = emptyMap()) }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 4, O-12: the confirmation is refused, storing nothing, while an open First Upload Matching has no compared_at; once every one has, one confirmation closes them all with state_version raised, clears the read owed by a Budget not served, and is kept after a restart")
    fun theConfirmationIsAllOrNothing() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val ids = readOnce(storage)
        storage.firstUploadMatching.openCheck(FirstUploadMatchingCause.LastGoodCopy, now)
        val version = storage.stateVersion()

        assertEquals(ChecksConfirmed.NotCompared, storage.firstUploadMatching.confirmChecks(now))
        assertEquals(2, storage.firstUploadMatching.openChecks().size)
        assertEquals(version, storage.stateVersion())

        storage.comparisons.applyChangeSet(BudgetReadToStore(ids.getValue("Old Fund"), null, emptyList(), ChangeCursor("c-old-2"), emptyMap(), now))
        storage.comparisons.applyChangeSet(BudgetReadToStore(ids.getValue("Household"), null, emptyList(), ChangeCursor("c-household-2"), emptyMap(), now))
        // A read that becomes owed undoes the Comparison (UC-008 BR-009), so it runs again before the confirmation.
        storage.comparisons.owePeriodRead(ids.getValue("Old Fund"))
        storage.comparisons.owePeriodRead(ids.getValue("Household"))
        comparedEveryBudget(storage, ids)
        val before = storage.stateVersion()

        val confirmed = storage.firstUploadMatching.confirmChecks(now) as ChecksConfirmed.Confirmed

        assertEquals(listOf(FirstUploadMatchingCause.NewInstallation, FirstUploadMatchingCause.LastGoodCopy), confirmed.checks.map { it.cause })
        assertEquals(before + 1, storage.stateVersion())
        assertFalse(storage.comparisons.periodReadOwed(ids.getValue("Old Fund")))
        assertTrue(storage.comparisons.periodReadOwed(ids.getValue("Household")))
        assertEquals(ChecksConfirmed.NoneOpen, storage.firstUploadMatching.confirmChecks(now))
        storage.close()
        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        assertTrue(restarted.firstUploadMatching.openChecks().isEmpty())
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 3, BR-009, O-12 (review C4 item 1): the confirmation is refused, storing nothing, while a Bank Transaction of a mapped Bank Account has no status, with how many; once it has one, it is confirmed")
    fun theConfirmationWaitsForEveryBankTransactionToBeCompared() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val profile = slussen.testing.ExampleData.feedsProfile
        val feeds = storage.registry.reconcile(
            listOf(
                slussen.core.port.DataProviderRegistration(
                    profile.name, profile.sourceKey, profile.givesStableReference, profile.needsBankConsent, profile.defaultFetchCooldownMinutes, profile.requestLimit,
                ),
            ),
            emptyList(),
        ).dataProviders.single().id
        storage.connections.serveBudgets(listOf(budget("household", "Household")), setOf("household"), now)
        val household = storage.connections.budgets().single()
        val added = storage.connections.addBankAccount(
            slussen.core.port.NewBankAccount(
                generatedIdentifier = "6f1c2a4e-0b7d-4c1e-9a55-2f8e3b1c0d4a", bank = slussen.core.port.BankChoice.Named("Kestrel Bank"), providerBankId = null,
                dataProviderId = feeds, fileFormatId = null, balanceDataProviderId = null, balanceProviderReference = null, name = "Kestrel Checking",
                currency = usd, type = slussen.core.port.BankAccountType.Checking, providerReference = "acct-4410", bankAccountFingerprint = null,
                identifiedAt = now, startDate = null, budgetAccountId = household.budgetAccounts.single().id,
                importIdentifierKey = slussen.core.identity.IdentifierKeys.generated("6f1c2a4e-0b7d-4c1e-9a55-2f8e3b1c0d4a"),
            ),
        ) as slussen.core.port.AddOutcome.Added
        val fetch = storage.fetches.recordFetch(slussen.core.port.NewFetch(feeds, now, slussen.core.port.StartedBy.Operator, slussen.core.port.FetchOutcome.Fetched), keep = 60)
        storage.fetches.storeBankAccountDelivery(
            slussen.core.port.BankAccountDelivery(
                fetch, added.bankAccountId, slussen.core.port.FetchResultOutcome.Fetched, 1, balance = null,
                transactions = slussen.core.port.DeliveredTransactions(
                    "example-feeds", null, now,
                    listOf(slussen.core.port.DeliveredTransaction("TX-1", LocalDate.of(2026, 10, 14), Amount(-50000), usd, "ONLINE TRANSFER", null)), emptyList(),
                ),
            ),
        )
        comparedEveryBudget(storage, mapOf("Household" to household.id))
        val version = storage.stateVersion()

        assertEquals(ChecksConfirmed.NotEveryTransactionCompared(1), storage.firstUploadMatching.confirmChecks(now))
        assertEquals(1, storage.firstUploadMatching.openChecks().size)
        assertEquals(version, storage.stateVersion())

        val transaction = storage.fetches.bankTransactionsOf(added.bankAccountId).single().id
        storage.comparisons.applyComparison(setOf(household.id), now) {
            ComparisonConclusions(statuses = mapOf(transaction to slussen.core.port.TransactionStatus.New))
        }
        assertTrue(storage.firstUploadMatching.confirmChecks(now) is ChecksConfirmed.Confirmed)
        storage.close()
    }
}
