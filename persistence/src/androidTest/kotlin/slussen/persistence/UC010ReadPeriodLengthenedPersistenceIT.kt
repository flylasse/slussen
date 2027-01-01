package slussen.persistence

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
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
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.NumberSetting
import slussen.core.port.SettingChange
import slussen.core.port.SettingFollowUp
import slussen.core.port.SettingValue
import slussen.core.port.StartKind
import slussen.persistence.start.SqliteDatabaseCheck
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * O-13 with a longer read period after a confirmed First Upload Matching in `slussen.db` on a device or emulator (UC-010
 * step 5, S-B-104): one transaction opens a First Upload Matching of the cause Read Period Lengthened and deletes every
 * `budget_read_state` row, and the next start's check reads that row as readable. Invented data only (C-005).
 */
@DisplayName("UC-010: Adjust Settings, a longer read period opens a First Upload Matching, on the device")
class UC010ReadPeriodLengthenedPersistenceIT {
    private val now = Instant.parse("2026-10-15T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @BeforeEach
    fun fresh() = DeviceFiles.wipe()

    private fun SlussenStorage.close() {
        main.close(); device.close(); journal.close()
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Step 5, S-B-104: after the confirmation, a longer read period opens a First Upload Matching of the cause Read Period Lengthened with every cursor deleted, in one transaction; the next start reads it as readable and it stays open")
    fun aLongerReadPeriodOpensAFirstUploadMatching() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        storage.connections.serveBudgets(
            listOf(BudgetToServe("household", "Household", CurrencyCode("USD"), listOf(BudgetAccountToStore("ba-household", "Checking", Amount(0))))),
            setOf("household"),
            now,
        )
        val household = storage.connections.budgets().single().id
        storage.comparisons.applyChangeSet(BudgetReadToStore(household, null, emptyList(), ChangeCursor("c-household"), emptyMap(), now))
        storage.comparisons.applyComparison(setOf(household), now) { ComparisonConclusions(statuses = emptyMap()) }
        assertTrue(storage.firstUploadMatching.confirmChecks(now) is ChecksConfirmed.Confirmed)

        storage.settings.store(SettingChange(SettingValue.Number(NumberSetting.FileUploadWindow, 150), SettingFollowUp.PeriodReadOwed, now))

        val open = storage.firstUploadMatching.openChecks().single()
        assertEquals(FirstUploadMatchingCause.ReadPeriodLengthened, open.cause)
        assertEquals(now, open.openedAt)
        assertNull(storage.comparisons.changeCursorOf(household))
        storage.close()
        assertTrue(SqliteDatabaseCheck(SlussenStorage.MAIN_VALUES).isReadable(SlussenDatabases.mainFile(DeviceFiles.context)))

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        assertEquals(StartKind.Normal, restarted.startState.startKind)
        assertEquals(listOf(FirstUploadMatchingCause.ReadPeriodLengthened), restarted.firstUploadMatching.openChecks().map { it.cause })
        restarted.close()
    }
}
