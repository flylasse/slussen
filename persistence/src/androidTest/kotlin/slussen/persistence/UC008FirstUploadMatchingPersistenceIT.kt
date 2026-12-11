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
        comparedEveryBudget(storage, ids)
        storage.comparisons.owePeriodRead(ids.getValue("Old Fund"))
        storage.comparisons.owePeriodRead(ids.getValue("Household"))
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
}
