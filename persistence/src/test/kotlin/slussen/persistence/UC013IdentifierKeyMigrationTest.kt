package slussen.persistence

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.connection.BudgetsRead
import slussen.core.connection.PairOutcome
import slussen.core.identity.BankAccountFingerprint
import slussen.core.port.BankAccountType
import slussen.core.port.BankChoice
import slussen.persistence.main.SlussenDatabase
import slussen.persistence.main.SlussenMigrations
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.BankAccountNumber
import slussen.pluginapi.value.CurrencyCode
import slussen.testing.ExampleData
import slussen.testing.ExampleData.EUR
import slussen.testing.ExampleData.USD
import slussen.testing.ExampleData.amount
import slussen.testing.TestSlice

/**
 * The key the Migration to `slussen.db` version 7 gives a Bank Account from its stored data, against the key O-15 gives
 * the same Bank Account added again from the same Source on a new installation or after Start Over (ADR-008 §2a, ADR-002
 * §7; S-B-101 as amended after the review of G-47): equal for every form that can be derived again, `N:` (a Data
 * Provider's number), `P:` (its reference) and `B:` (a File Format's balance from a Data Provider), so that the earlier
 * Uploads are found by their Import Identifiers; different for `G:`, which cannot be derived again, and then UC-003
 * BR-008's resemblance holds the transactions for review (UC003ComparisonWithSentRecordsTest). The Migration runs on
 * SQLite itself, O-15 through the core on the fakes of `:testing`. Invented data only (C-005).
 */
@DisplayName("UC-013: the key the Migration gives equals the key O-15 gives again")
class UC013IdentifierKeyMigrationTest {
    private val connection: SQLiteConnection = BundledSQLiteDriver().open(":memory:")

    @AfterEach
    fun close() = connection.close()

    private val checkingNumber = "US44 1000 2000 4410"
    private val saverNumber = "US44 1000 2000 7731"

    private fun fingerprintOf(number: String) = BankAccountFingerprint.of(ExampleData.feedsProfile.sourceKey, "Kestrel Bank", BankAccountNumber(number))

    /** The keys the Migration gives four Bank Accounts of a version 6 `slussen.db`, by name. */
    private fun migratedKeys(): Map<String, String?> {
        RoomSchemas.create(SlussenDatabase::class, 6, connection)
        val at = 1760529600000
        listOf(
            "INSERT INTO data_provider VALUES (1, 'Kestrel Feeds', '${ExampleData.feedsProfile.sourceKey}', 1, 0, 60, 20, 1)",
            "INSERT INTO file_format VALUES (2, 'Harbor Health statement', 'example-format')",
            "INSERT INTO bank VALUES (1, 'Kestrel Bank', NULL)",
            "INSERT INTO bank_account VALUES (1, '00000000-0000-4000-8000-000000000001', 1, NULL, 1, NULL, NULL, 'Kestrel Checking', 'USD', 'Checking', NULL, " +
                "'acct-4410', '${fingerprintOf(checkingNumber)}', NULL, $at, 0, NULL, NULL)",
            "INSERT INTO bank_account VALUES (2, '00000000-0000-4000-8000-000000000002', 1, NULL, 1, NULL, NULL, 'Pinecrest Rewards', 'USD', 'Credit Card', NULL, " +
                "'acct-1182', NULL, NULL, $at, 0, NULL, NULL)",
            "INSERT INTO bank_account VALUES (3, '00000000-0000-4000-8000-000000000003', 1, NULL, NULL, 2, 1, 'Harbor Saver', 'USD', 'Savings', NULL, " +
                "NULL, NULL, 'acct-7731', $at, 0, NULL, NULL)",
            "INSERT INTO bank_account VALUES (4, '00000000-0000-4000-8000-000000000004', 1, NULL, NULL, 2, NULL, 'Harbor Euro', 'EUR', 'Savings', NULL, " +
                "NULL, NULL, NULL, $at, 0, NULL, NULL)",
        ).forEach(connection::execSQL)

        SlussenMigrations.MIGRATION_6_7.migrate(connection)

        return RoomSchemas.rows(connection, "SELECT name, import_identifier_key FROM bank_account ORDER BY id").associate { it[0]!! to it[1] }
    }

    /** The same four Bank Accounts added again through O-15 on a new installation, from the same Source and number, by name. */
    private suspend fun addedAgainKeys(): Map<String, String?> {
        val slice = TestSlice().also { it.random.nextBytes(ByteArray(64)) }
        slice.enterCredentials()
        val read = slice.connect.readBudgets() as BudgetsRead.Listed
        slice.connect.chooseBudgets(read.budgets, setOf("budget-household", "budget-summer", "budget-care"))
        val bank = slice.connectionStore.bankNamed("Kestrel Bank").id
        val now = slice.clock.instant()
        slice.offeredStore.replaceOffered(
            slice.feedsId,
            null,
            listOf(
                ExampleData.offered("acct-4410", "CHK", "checking", USD, "4410", amount(100), bank, now, fingerprint = fingerprintOf(checkingNumber)),
                ExampleData.offered("acct-1182", "Pinecrest Rewards Visa", "credit card", USD, null, amount(-100), bank, now, fingerprint = null),
                ExampleData.offered("acct-7731", "Reserve Saver", "savings", USD, "7731", amount(100), bank, now, fingerprint = fingerprintOf(saverNumber)),
            ),
        )
        suspend fun budgetAccount(name: String) = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id
        suspend fun offered(reference: String) = slice.offeredStore.offered().single { it.providerReference == reference }.id
        suspend fun fromProvider(reference: String, budgetAccountName: String, name: String, type: BankAccountType) =
            assertInstanceOf(PairOutcome.Added::class.java, slice.connect.add(offered(reference), budgetAccount(budgetAccountName), name, type, BankChoice.Known(bank), null))
        suspend fun fromFiles(name: String, budgetAccountName: String, balanceFrom: String?, currency: CurrencyCode) = assertInstanceOf(
            PairOutcome.Added::class.java,
            slice.connect.addFromTransactionFiles(
                slice.plugins.fileFormats.single().id, BankAccountType.Savings, BankChoice.Known(bank), balanceFrom?.let { offered(it) },
                budgetAccount(budgetAccountName), name, null, currency,
            ),
        )
        fromProvider("acct-4410", "Checking", "Kestrel Checking", BankAccountType.Checking)
        fromProvider("acct-1182", "Rewards Card", "Pinecrest Rewards", BankAccountType.CreditCard)
        fromFiles("Harbor Saver", "Reserve Savings", balanceFrom = "acct-7731", currency = USD)
        fromFiles("Harbor Euro", "Savings", balanceFrom = null, currency = EUR)
        return slice.connectionStore.bankAccounts().associate { it.name to it.importIdentifierKey?.text }
    }

    @Test
    @UseCase(id = "UC-013", scenario = "Main Success Scenario", businessRules = ["BR-003", "BR-006"], requirements = ["NFR-017", "NFR-020"])
    @DisplayName("S-B-101 (the review of G-47): for every form, the key the Migration gives a Bank Account from its own data equals the key O-15 gives it added again from the same Source: N: from its number, P: from its reference, B: from its balance's Data Provider and reference; a G: key differs, since it cannot be derived again")
    fun theMigrationAndO15GiveTheSameKey() = runTest {
        val migrated = migratedKeys()
        val again = addedAgainKeys()

        assertEquals(listOf("N:", "P:", "B:", "G:"), listOf("Kestrel Checking", "Pinecrest Rewards", "Harbor Saver", "Harbor Euro").map { migrated.getValue(it)!!.take(2) })
        listOf("Kestrel Checking", "Pinecrest Rewards", "Harbor Saver").forEach { name -> assertEquals(migrated.getValue(name), again.getValue(name), name) }
        assertTrue(again.getValue("Harbor Euro")!!.startsWith("G:"))
        assertNotEquals(migrated.getValue("Harbor Euro"), again.getValue("Harbor Euro"), "a G: key is not derived again")
    }
}
