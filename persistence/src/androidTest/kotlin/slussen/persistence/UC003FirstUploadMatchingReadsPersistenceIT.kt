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
 * The reads of Compare With the Budget App around a First Upload Matching in `slussen.db` on a device or emulator (UC-003
 * BR-016, BR-019; ADR-002 §3 O-12, O-13, §6 step 5): a start that opens one deletes every `budget_read_state` row in the
 * transaction that opens it and keeps the stored copy; a longer read period owes the read of every Budget while one is
 * open, clearing `compared_at`, and only of the served ones afterwards (review C3). Invented data only (C-005).
 */
@DisplayName("UC-003: Compare With the Budget App, the reads around a First Upload Matching, on the device")
class UC003FirstUploadMatchingReadsPersistenceIT {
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
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016"])
    @DisplayName("ADR-002 §6 step 5, BR-016: a start that opens a First Upload Matching (here a restore: slussen.db without installation.id) deletes every stored cursor in the transaction that opens it and resets the coordinator; the stored copy is kept")
    fun aStartThatOpensOneDeletesEveryCursor() = runBlocking {
        val first = SlussenStorage.open(DeviceFiles.context, clock)
        val ids = readOnce(first)
        assertNotNull(first.comparisons.changeCursorOf(ids.getValue("Household")))
        first.close()
        File(DeviceFiles.context.noBackupFilesDir, "installation.id").delete()

        val restored = SlussenStorage.open(DeviceFiles.context, clock)

        assertEquals(StartKind.RestoredBackup, restored.startState.startKind)
        assertEquals(FirstUploadMatchingCause.RestoredBackup, restored.firstUploadMatching.openChecks().last().cause)
        assertNull(restored.comparisons.changeCursorOf(ids.getValue("Household")))
        assertNull(restored.comparisons.changeCursorOf(ids.getValue("Old Fund")))
        assertFalse(restored.comparisons.periodReadOwed(ids.getValue("Household")))
        assertEquals(listOf("ynab-1"), restored.comparisons.budgetAppTransactionsOf(ids.getValue("Household")).map { it.budgetAppReference })
        assertEquals(CoordinatorMode.Normal, restored.coordinator.mode())
        restored.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016", "BR-019"])
    @DisplayName("UC-010 step 5, UC-003 BR-016 (review C3): a longer read period owes the read of every Budget with a cursor while a First Upload Matching is open and clears its compared_at; once confirmed, it opens a new one with every cursor deleted, so that none owes a read (S-B-104)")
    fun aLongerReadPeriodOwesTheReadOfABudgetNotServedOnlyWhileOneIsOpen() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val ids = readOnce(storage)
        comparedEveryBudget(storage, ids)
        assertNotNull(storage.firstUploadMatching.openChecks().single().comparedAt)

        storage.settings.store(SettingChange(SettingValue.Number(NumberSetting.FileUploadWindow, 120), SettingFollowUp.PeriodReadOwed))

        assertTrue(storage.comparisons.periodReadOwed(ids.getValue("Old Fund")))
        assertTrue(storage.comparisons.periodReadOwed(ids.getValue("Household")))
        assertNull(storage.firstUploadMatching.openChecks().single().comparedAt)

        storage.comparisons.applyChangeSet(BudgetReadToStore(ids.getValue("Old Fund"), ChangeCursor("c-old"), emptyList(), ChangeCursor("c-old-2"), emptyMap(), now))
        storage.comparisons.applyChangeSet(BudgetReadToStore(ids.getValue("Household"), ChangeCursor("c-household"), emptyList(), ChangeCursor("c-household-2"), emptyMap(), now))
        comparedEveryBudget(storage, ids)
        assertTrue(storage.firstUploadMatching.confirmChecks(now) is ChecksConfirmed.Confirmed)

        storage.settings.store(SettingChange(SettingValue.Number(NumberSetting.FileUploadWindow, 150), SettingFollowUp.PeriodReadOwed))

        assertEquals(listOf(FirstUploadMatchingCause.ReadPeriodLengthened), storage.firstUploadMatching.openChecks().map { it.cause })
        ids.values.forEach { budget ->
            assertNull(storage.comparisons.changeCursorOf(budget))
            assertFalse(storage.comparisons.periodReadOwed(budget))
        }
        storage.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004", "BR-016"])
    @DisplayName("BR-004, O-4 (review C4): a first read (no cursor) prunes, in its own transaction, the transactions of the copy within the read period that it did not return; a read from a cursor prunes nothing")
    fun aCompleteFirstReadPrunesWhatItDidNotReturn() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val ids = readOnce(storage)
        val household = ids.getValue("Household")
        storage.comparisons.applyChangeSet(BudgetReadToStore(household, ChangeCursor("c-household"), emptyList(), ChangeCursor("c-household-2"), emptyMap(), now))
        assertEquals(listOf("Present"), storage.comparisons.budgetAppTransactionsOf(household).map { it.state.text }, "a read from a cursor reports its deletions itself")

        storage.firstUploadMatching.openCheck(FirstUploadMatchingCause.RestoredBackup, now)
        storage.comparisons.applyChangeSet(
            BudgetReadToStore(household, null, emptyList(), ChangeCursor("c-household-3"), emptyMap(), now, firstReadFrom = LocalDate.of(2026, 10, 1)),
        )

        assertEquals(listOf("Deleted"), storage.comparisons.budgetAppTransactionsOf(household).map { it.state.text })
        storage.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004", "BR-016"])
    @DisplayName("BR-004, O-4 (S-B-122): a first read that left out an import but returned the typed entry that names it as its match keeps the import Present in the copy")
    fun aFirstReadKeepsTheMatchedImport() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val household = readOnce(storage).getValue("Household")
        val typed = BudgetAppTransactionRead(
            "ynab-typed", "ba-household", LocalDate.of(2026, 10, 13), Amount(-20_000), "PLANTED-PAYEE", null, null,
            EntryKind.Typed, null, ReadState.Present, cleared = false, approved = false, matchedReference = "ynab-1",
        )
        storage.firstUploadMatching.openCheck(FirstUploadMatchingCause.RestoredBackup, now)

        storage.comparisons.applyChangeSet(
            BudgetReadToStore(household, null, listOf(typed), ChangeCursor("c-household-2"), emptyMap(), now, firstReadFrom = LocalDate.of(2026, 10, 1)),
        )

        assertEquals(mapOf("ynab-1" to "Present", "ynab-typed" to "Present"), storage.comparisons.budgetAppTransactionsOf(household).associate { it.budgetAppReference to it.state.text })
        // S-B-128: the match is stored with the copy.
        assertEquals(mapOf("ynab-1" to null, "ynab-typed" to "ynab-1"), storage.comparisons.budgetAppTransactionsOf(household).associate { it.budgetAppReference to it.matchedReference })
        storage.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016", "BR-019"])
    @DisplayName("BR-016, UC-013 step 4 (review C4 item 1): a read of the read period owed while a First Upload Matching is open clears its compared_at in the same transaction; a Budget without a cursor owes none and clears nothing")
    fun aReadOwedDuringTheMatchingClearsComparedAt() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val ids = readOnce(storage)
        storage.comparisons.applyComparison(ids.values.toSet(), now) { ComparisonConclusions(statuses = emptyMap()) }
        storage.connections.serveBudgets(listOf(budget("summer", "Summer House")), setOf("summer"), now)
        val summer = storage.connections.budgets().single { it.name == "Summer House" }.id

        storage.comparisons.owePeriodRead(summer)
        assertNotNull(storage.firstUploadMatching.openChecks().single().comparedAt)

        storage.comparisons.owePeriodRead(ids.getValue("Household"))
        assertTrue(storage.comparisons.periodReadOwed(ids.getValue("Household")))
        assertNull(storage.firstUploadMatching.openChecks().single().comparedAt)
        storage.close()
    }
}
