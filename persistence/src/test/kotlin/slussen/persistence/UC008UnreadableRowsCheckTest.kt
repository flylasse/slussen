package slussen.persistence

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.persistence.device.DeviceDatabase
import slussen.persistence.main.SlussenDatabase
import slussen.persistence.start.SqliteDatabaseCheck.UnreadableRows
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.CurrencyCode

/**
 * S-B-109 (ADR-002 §8 step 1): the start's check covers every condition on which a mapper of the running app throws
 * `UnreadableStoredData`, besides the `Values:` texts, so that no last good copy holds a row the app cannot read. Run on
 * SQLite against each database's committed schema; `UC008LastGoodCopyPersistenceIT` runs the check itself on a device.
 */
class UC008UnreadableRowsCheckTest {
    private val main: SQLiteConnection = BundledSQLiteDriver().open(":memory:").also {
        RoomSchemas.create(SlussenDatabase::class, RoomSchemas.committedVersions(SlussenDatabase::class).max(), it)
    }
    private val device: SQLiteConnection = BundledSQLiteDriver().open(":memory:").also {
        RoomSchemas.create(DeviceDatabase::class, RoomSchemas.committedVersions(DeviceDatabase::class).max(), it)
    }

    @AfterEach
    fun close() {
        main.close()
        device.close()
    }

    private fun tablesWithACurrency(connection: SQLiteConnection): Set<String> =
        RoomSchemas.rows(connection, "SELECT m.name FROM sqlite_master m JOIN pragma_table_info(m.name) c WHERE m.type = 'table' AND c.name = 'currency'")
            .map { it[0]!! }.toSet()

    /** Whether [rows] finds the one row [values] gives, as `SELECT … AS column` pairs, unreadable. */
    private fun unreadable(rows: UnreadableRows, values: String): Boolean =
        RoomSchemas.rows(main, "SELECT COUNT(*) FROM (SELECT $values) WHERE ${rows.where}").single()[0] == "1"

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("S-B-109: every table with a currency in slussen.db and device.db is checked at the start, and the check finds a currency unreadable exactly where CurrencyCode refuses it")
    fun everyCurrencyIsChecked() {
        assertEquals(tablesWithACurrency(main), SlussenStorage.MAIN_CURRENCY_TABLES.toSet())
        assertEquals(tablesWithACurrency(device), SlussenStorage.DEVICE_CURRENCY_TABLES.toSet())
        val rows = SlussenStorage.MAIN_ROWS.first { it.table == "bank_transaction" }
        listOf("USD", "SEK", "usd", "US", "USDX", "U\$D", "ÜSD", "", "U D").forEach { code ->
            val refused = runCatching { CurrencyCode(code) }.isFailure
            assertEquals(refused, unreadable(rows, "'$code' AS currency"), "currency '$code'")
        }
        assertEquals(false, unreadable(rows, "NULL AS currency"), "an empty currency where it may be")
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("S-B-109: an Upload Plan whose header line is no header or lacks its state_version, or whose write line is a header or names no Budget Account, is unreadable at the start, as RoomUploadStore finds it while running")
    fun anUploadPlanTheMapperCannotReadIsChecked() {
        val rows = SlussenStorage.MAIN_ROWS.single { it.table == "upload_plan_item" }
        fun line(position: Int, kind: String, stateVersion: String, budgetAccount: String) =
            "$position AS position, '$kind' AS write_kind, $stateVersion AS state_version, $budgetAccount AS budget_account_id"

        assertEquals(false, unreadable(rows, line(0, "Header", "7", "NULL")))
        assertEquals(false, unreadable(rows, line(1, "Create", "NULL", "3")))
        assertEquals(false, unreadable(rows, line(2, "ClearCounterpart", "NULL", "3")))
        assertEquals(true, unreadable(rows, line(0, "Create", "7", "3")), "a write line in the header's place")
        assertEquals(true, unreadable(rows, line(0, "Header", "NULL", "NULL")), "a header without its state_version")
        assertEquals(true, unreadable(rows, line(1, "Header", "7", "3")), "a header in a write line's place")
        assertEquals(true, unreadable(rows, line(1, "LinkedTransfer", "NULL", "NULL")), "a write line naming no Budget Account")
        SlussenStorage.MAIN_ROWS.forEach { RoomSchemas.rows(main, "SELECT COUNT(*) FROM ${it.table} WHERE ${it.where}") }
        SlussenStorage.DEVICE_ROWS.forEach { RoomSchemas.rows(device, "SELECT COUNT(*) FROM ${it.table} WHERE ${it.where}") }
    }
}
