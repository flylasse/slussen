package slussen.persistence

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetReadToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.ComparisonConclusions
import slussen.core.port.DataProviderRegistration
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.NewOfferedBankAccount
import slussen.core.port.NumberSetting
import slussen.core.port.ServiceKey
import slussen.core.port.SettingChange
import slussen.core.port.SettingFollowUp
import slussen.core.port.SettingValue
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.provider.RequestLimitDeclaration
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import slussen.pluginapi.value.Secret
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * ADR-005 §7, E-05, on a device or emulator with API 26: each atomic operation of ADR-002 §3 that the Upload ITs do not
 * cover (O-2, O-4, O-5, O-11, O-12, O-13, O-15, O-16) leaves nothing visible after a failure injected before its commit.
 * Each runs inside a transaction of its database that fails right after it; every row of that database is then the same
 * as before. O-1, O-3 and O-6 to O-10, O-14 are proven by their use cases' ITs. Invented data only (C-005).
 */
@DisplayName("ADR-002 §3: the atomic operations, a failure before each commit, on the device")
class AtomicOperationsPersistenceIT {
    private val now = Instant.parse("2026-10-15T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val usd = CurrencyCode("USD")

    @BeforeEach
    fun fresh() = DeviceFiles.wipe()

    private class Injected : RuntimeException("A failure injected before the commit (ADR-002 §3).")

    private fun SlussenStorage.close() {
        main.close(); device.close(); journal.close()
    }

    /** Every row of every table of [database], as text, for a comparison before and after a failed operation. */
    private fun everythingIn(database: RoomDatabase): Map<String, List<String>> {
        val db = database.openHelper.readableDatabase
        val tables = db.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name <> 'room_master_table'").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        return tables.associateWith { table ->
            db.query("SELECT * FROM $table").use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add((0 until cursor.columnCount).joinToString("|") { if (cursor.isNull(it)) "null" else cursor.getString(it) })
                }.sorted()
            }
        }
    }

    /** Runs [operation] inside a transaction of [database] that fails right after it, and checks that nothing of it is left. */
    private suspend fun failingBeforeTheCommit(database: RoomDatabase, operation: suspend () -> Unit) {
        val before = everythingIn(database)
        val failure = runCatching { database.withTransaction { operation(); throw Injected() } }.exceptionOrNull()
        assertTrue(failure is Injected, "$failure")
        assertEquals(before, everythingIn(database))
    }

    private fun household() = BudgetToServe("budget-household", "Household", usd, listOf(BudgetAccountToStore("ba-checking", "Checking", Amount(4140050))))

    private suspend fun SlussenStorage.served(): Long {
        connections.serveBudgets(listOf(household()), setOf("budget-household"), now)
        return connections.budgets().single().id
    }

    @Test
    @UseCase(id = "UC-009", businessRules = ["BR-009"])
    @DisplayName("E-05 (O-2): Offered Bank Accounts replaced in device.db, failing before the commit, leave the earlier ones")
    fun o2() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        fun offered(reference: String) = NewOfferedBankAccount(null, reference, null, reference, null, null, null, null, null, now)
        storage.offered.replaceOffered(1, null, listOf(offered("acct-first")))

        failingBeforeTheCommit(storage.device) { storage.offered.replaceOffered(1, null, listOf(offered("acct-second"))) }

        assertEquals(listOf("acct-first"), storage.offered.offered().map { it.providerReference })
        storage.close()
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-016"])
    @DisplayName("E-05 (O-4): a change set of the Budget App, failing before the commit, stores no copy, no balance and no cursor")
    fun o4() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val budget = storage.served()

        failingBeforeTheCommit(storage.main) {
            storage.comparisons.applyChangeSet(BudgetReadToStore(budget, null, emptyList(), ChangeCursor("c-household"), emptyMap(), now))
        }
        storage.close()
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-019"])
    @DisplayName("E-05 (O-5): a Comparison's conclusions, failing before the commit, change no status and leave compared_at and the pending Comparison as they were")
    fun o5() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val budget = storage.served()
        storage.comparisons.applyChangeSet(BudgetReadToStore(budget, null, emptyList(), ChangeCursor("c-household"), emptyMap(), now))

        failingBeforeTheCommit(storage.main) {
            storage.comparisons.applyComparison(setOf(budget), now) { ComparisonConclusions(statuses = emptyMap()) }
        }
        storage.close()
    }

    @Test
    @UseCase(id = "UC-001", businessRules = ["BR-007"])
    @DisplayName("E-05 (O-11): the Data Providers of the build, failing before the commit, are not registered")
    fun o11() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val declared = DataProviderRegistration("Kestrel Feeds", "example-feeds", true, false, 60, RequestLimitDeclaration.Published(20, "an invented source"))

        failingBeforeTheCommit(storage.main) { storage.registry.reconcile(listOf(declared), emptyList()) }
        storage.close()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("E-05 (O-12): a First Upload Matching opened, or the open ones confirmed, failing before the commit, leaves them, the coordinator and every budget_read_state row as they were")
    fun o12() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val budget = storage.served()
        storage.comparisons.applyChangeSet(BudgetReadToStore(budget, null, emptyList(), ChangeCursor("c-household"), emptyMap(), now))

        failingBeforeTheCommit(storage.main) { storage.firstUploadMatching.openCheck(FirstUploadMatchingCause.ReadPeriodLengthened, now) }
        storage.comparisons.applyComparison(setOf(budget), now) { ComparisonConclusions(statuses = emptyMap()) }
        failingBeforeTheCommit(storage.main) { storage.firstUploadMatching.confirmChecks(now) }
        storage.close()
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-002"])
    @DisplayName("E-05 (O-13): an Operator Setting stored, failing before the commit, keeps the earlier value and raises no state_version")
    fun o13() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)

        failingBeforeTheCommit(storage.main) {
            storage.settings.store(SettingChange(SettingValue.Number(NumberSetting.FetchSchedule, 1), SettingFollowUp.None))
        }
        storage.close()
    }

    @Test
    @UseCase(id = "UC-013", scenario = "Main Success Scenario")
    @DisplayName("E-05 (O-15): Budgets served, failing before the commit, store no Budget and no Budget Account")
    fun o15() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)

        failingBeforeTheCommit(storage.main) { storage.connections.serveBudgets(listOf(household()), setOf("budget-household"), now) }

        assertEquals(emptyList<Any>(), storage.connections.budgets())
        storage.close()
    }

    @Test
    @UseCase(id = "UC-014", scenario = "Main Success Scenario", businessRules = ["BR-003"])
    @DisplayName("E-05 (O-16): a service credential replaced or removed, failing before the commit, leaves the earlier one in device.db")
    fun o16() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        storage.credentialVault.replace(ServiceKey.budgetApp, Secret("an invented token of this test"), now)

        failingBeforeTheCommit(storage.device) { storage.credentialVault.replace(ServiceKey.budgetApp, Secret("another invented token"), now) }
        failingBeforeTheCommit(storage.device) { storage.credentialVault.remove(ServiceKey.budgetApp) }
        storage.close()
    }
}
