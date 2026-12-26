package slussen.persistence

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetReadToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.NumberSetting
import slussen.core.port.OperatorSettings
import slussen.core.port.ReadPeriodAtStart
import slussen.core.port.SettingChange
import slussen.core.port.SettingFollowUp
import slussen.core.port.SettingValue
import slussen.core.port.SwitchSetting
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * O-13 `SettingsStore.*` of Adjust Settings (UC-010) in `slussen.db` on a device or emulator (ADR-002 §3): one Operator
 * Setting in one transaction with `state_version` raised and what follows it, the Comparison marker (step 5, ADR-007
 * §3a) or `period_read_owed` on the existing row of each served Budget with a cursor (UC-003 BR-016), and every value
 * kept after a restart (BR-006). Invented data only (C-005).
 */
@DisplayName("UC-010: Adjust Settings, on the device")
class UC010AdjustSettingsPersistenceIT {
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

    /** Household and Care Fund read once (each has a cursor), Summer House served and not read, Old Fund read once and then no longer served. */
    private suspend fun budgets(storage: SlussenStorage): Map<String, Long> {
        val all = listOf(budget("household", "Household"), budget("care", "Care Fund"), budget("summer", "Summer House"), budget("old", "Old Fund"))
        storage.connections.serveBudgets(all, all.map { it.budgetAppReference }.toSet(), now)
        val ids = storage.connections.budgets().associate { it.name to it.id }
        listOf("Household", "Care Fund", "Old Fund").forEach { name ->
            storage.comparisons.applyChangeSet(BudgetReadToStore(ids.getValue(name), null, emptyList(), ChangeCursor("c-$name"), emptyMap(), now))
        }
        storage.comparisons.applyComparison(ids.values.toSet()) { slussen.core.port.ComparisonConclusions(statuses = emptyMap()) }
        storage.connections.serveBudgets(all, setOf("household", "care", "summer"), now)
        return ids
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-002", "BR-006"])
    @DisplayName("Steps 4-5: a longer file upload window is stored with state_version raised and period_read_owed set on the existing row of every Budget with a cursor, served or not, none for a Budget not read, no Comparison marker, and kept after a restart")
    fun aLongerReadPeriodOwesTheReadInTheSameTransaction() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val ids = budgets(storage)
        val version = storage.stateVersion()

        storage.settings.store(SettingChange(SettingValue.Number(NumberSetting.FileUploadWindow, 120), SettingFollowUp.PeriodReadOwed))
        storage.close()
        val restarted = SlussenStorage.open(DeviceFiles.context, clock)

        assertEquals(120, restarted.settings.current().fileUploadWindowDays)
        assertEquals(OperatorSettings.DEFAULT.copy(fileUploadWindowDays = 120), restarted.settings.current())
        assertEquals(version + 1, restarted.stateVersion())
        assertTrue(restarted.comparisons.periodReadOwed(ids.getValue("Household")))
        assertTrue(restarted.comparisons.periodReadOwed(ids.getValue("Care Fund")))
        assertFalse(restarted.comparisons.periodReadOwed(ids.getValue("Summer House")))
        assertNull(restarted.comparisons.changeCursorOf(ids.getValue("Summer House")))
        // S-B-21 as amended after the review of A-6: a Budget read before and no longer served owes the read too.
        assertTrue(restarted.comparisons.periodReadOwed(ids.getValue("Old Fund")))
        assertFalse(restarted.comparisons.comparisonPending())
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Step 5: a longer Upload Window within the read period is stored with the Comparison marker in the same transaction and owes no read; a lower setting clears no read owed")
    fun aStatusSettingSetsTheMarker() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val ids = budgets(storage)
        storage.settings.store(SettingChange(SettingValue.Number(NumberSetting.FileUploadWindow, 120), SettingFollowUp.PeriodReadOwed))

        storage.settings.store(SettingChange(SettingValue.Number(NumberSetting.UploadWindow, 10), SettingFollowUp.StatusesAgain))
        storage.settings.store(SettingChange(SettingValue.Number(NumberSetting.FileUploadWindow, 60), SettingFollowUp.StatusesAgain))

        assertEquals(10, storage.settings.current().uploadWindowDays)
        assertTrue(storage.comparisons.comparisonPending())
        assertTrue(storage.comparisons.periodReadOwed(ids.getValue("Household")))
        storage.close()
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-006", "BR-012"])
    @DisplayName("BR-012 (S-B-113, S-B-116, proposed): a new slussen.db holds no Matching Date Window, so the declared value applies; a raise at or above the floor the change carries is stored with the read owed and kept after a restart; one below that floor, or one without a floor, is refused and changes nothing")
    fun theMatchingDateWindowKeepsTheDeclaredFloor() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val ids = budgets(storage)
        assertNull(storage.settings.current().matchingDateWindowDays)

        storage.settings.store(
            SettingChange(SettingValue.Number(NumberSetting.MatchingDateWindow, 14), SettingFollowUp.PeriodReadOwed, matchingDateWindowFloor = 14),
        )
        val version = storage.stateVersion()
        val belowTheFloor = runCatching {
            storage.settings.store(SettingChange(SettingValue.Number(NumberSetting.MatchingDateWindow, 13), SettingFollowUp.StatusesAgain, matchingDateWindowFloor = 14))
        }
        val withoutAFloor = runCatching {
            storage.settings.store(SettingChange(SettingValue.Number(NumberSetting.MatchingDateWindow, 20), SettingFollowUp.PeriodReadOwed))
        }
        storage.close()
        val restarted = SlussenStorage.open(DeviceFiles.context, clock)

        assertTrue(belowTheFloor.exceptionOrNull() is IllegalStateException, "$belowTheFloor")
        assertTrue(withoutAFloor.exceptionOrNull() is IllegalStateException, "$withoutAFloor")
        assertEquals(OperatorSettings.DEFAULT.copy(matchingDateWindowDays = 14), restarted.settings.current())
        assertEquals(version, restarted.stateVersion())
        assertTrue(restarted.comparisons.periodReadOwed(ids.getValue("Household")))
        assertFalse(restarted.comparisons.comparisonPending())
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-012"])
    @DisplayName("BR-012, UC-003 BR-016 (S-B-116 amended, proposed): a read of the read period stores how far back it reached; at the next start, in O-11's transaction, every Budget read before, served or not while a First Upload Matching is open, whose stored read reaches back less than the read period now asks for, or is not known to, owes the read, with state_version raised; one that reaches far enough, or was never read, owes nothing; a start under the same period changes nothing")
    fun aStartUnderALongerReadPeriodOwesTheRead() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val ids = budgets(storage)
        val household = ids.getValue("Household")
        val cursor = checkNotNull(storage.comparisons.changeCursorOf(household))
        storage.comparisons.applyChangeSet(BudgetReadToStore(household, cursor, emptyList(), ChangeCursor("c-household-2"), emptyMap(), now, null, 70))
        storage.comparisons.applyChangeSet(BudgetReadToStore(household, ChangeCursor("c-household-2"), emptyList(), ChangeCursor("c-household-3"), emptyMap(), now))
        storage.comparisons.applyComparison(ids.values.toSet()) { slussen.core.port.ComparisonConclusions(statuses = emptyMap()) }
        storage.close()

        val same = SlussenStorage.open(DeviceFiles.context, clock)
        val version = same.stateVersion()
        same.registry.reconcile(emptyList(), emptyList(), ReadPeriodAtStart({ 70 }, now))
        assertFalse(same.comparisons.periodReadOwed(household), "a read of the changes alone keeps the stored period")
        assertTrue(same.comparisons.periodReadOwed(ids.getValue("Care Fund")), "a read not known to reach back the period owes it")
        assertEquals(version + 1, same.stateVersion())
        same.close()

        val longer = SlussenStorage.open(DeviceFiles.context, clock)
        longer.registry.reconcile(emptyList(), emptyList(), ReadPeriodAtStart({ settings -> settings.fileUploadWindowDays + 14 }, now))
        assertTrue(longer.comparisons.periodReadOwed(household))
        assertTrue(longer.comparisons.periodReadOwed(ids.getValue("Old Fund")), "a Budget not served owes it while a First Upload Matching is open")
        assertFalse(longer.comparisons.periodReadOwed(ids.getValue("Summer House")), "a Budget never read owes none")
        assertNull(longer.comparisons.changeCursorOf(ids.getValue("Summer House")))
        longer.close()
    }

    @Test
    @UseCase(id = "UC-010", scenario = "A5: Switch On Detailed Logging", businessRules = ["BR-006"])
    @DisplayName("A5, A9, BR-006: Detailed Logging and Upload as Cleared are stored with state_version raised and nothing following them, and kept after a restart")
    fun switchesAreStoredAndKept() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val version = storage.stateVersion()

        storage.settings.store(SettingChange(SettingValue.Switch(SwitchSetting.DetailedLogging, true), SettingFollowUp.None))
        storage.settings.store(SettingChange(SettingValue.Switch(SwitchSetting.UploadAsCleared, false), SettingFollowUp.None))
        storage.close()
        val restarted = SlussenStorage.open(DeviceFiles.context, clock)

        assertEquals(OperatorSettings.DEFAULT.copy(detailedLogging = true, uploadAsCleared = false), restarted.settings.current())
        assertEquals(version + 2, restarted.stateVersion())
        assertFalse(restarted.comparisons.comparisonPending())
        restarted.close()
    }
}
