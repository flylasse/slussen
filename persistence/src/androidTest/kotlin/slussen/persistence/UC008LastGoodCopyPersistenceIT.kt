package slussen.persistence

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.CoordinatorMode
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.OperatorSettings
import slussen.core.port.StartKind
import slussen.core.port.StoredPart
import slussen.persistence.start.SqliteDatabaseCheck
import slussen.persistence.start.StartFiles
import slussen.persistence.start.StartSequence
import slussen.persistence.start.AfterRecord
import slussen.persistence.start.UnreadableWhileRunning
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * ADR-005 §7, E-01 to E-04, on a device or emulator with API 26 and on the Operator's phone: the last good copy of
 * ADR-002 §8 made, replaced and kept by the platform's SQLite, damaged files set aside unchanged, and stored data found
 * unreadable while Slussen runs (§8 step 4, W4-05) recorded and handled by the next start. Invented data only (C-005).
 */
@DisplayName("UC-008: Check Import Status, the last good copy and unreadable data, on the device")
class UC008LastGoodCopyPersistenceIT {
    private val clock = Clock.fixed(Instant.parse("2026-10-15T12:00:00Z"), ZoneOffset.UTC)
    private val context get() = DeviceFiles.context
    private val mainFile get() = SlussenDatabases.mainFile(context)
    private val lastGood get() = File(context.noBackupFilesDir, "slussen.lastgood.db")
    private val lastGoodTemporary get() = File(context.noBackupFilesDir, "slussen.lastgood.db.tmp")

    @BeforeEach
    fun fresh() = DeviceFiles.wipe()

    private fun SlussenStorage.close() {
        main.close(); device.close(); journal.close()
    }

    private suspend fun started(): SlussenStorage = SlussenStorage.open(context, clock)

    /** `state_version` as a file holds it, read with the platform's SQLite. */
    private fun stateVersionIn(file: File): Long =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT state_version FROM coordinator_state", null).use { it.moveToFirst(); it.getLong(0) }
        }

    private fun setAside(directory: File, stem: String) = directory.listFiles()!!.filter { it.name.startsWith("$stem.unreadable-") }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("E-01: the last good copy is made at a start, replaced on each later start with what slussen.db held, and survives repeated starts with no temporary file left")
    fun theLastGoodCopyFollowsEachStart() = runBlocking {
        started().close()
        (1..3).forEach { n ->
            val storage = started()
            storage.main.openHelper.writableDatabase.execSQL("UPDATE coordinator_state SET state_version = ?", arrayOf<Any>(1000L + n))
            storage.close()

            started().close()

            assertEquals(1000L + n, stateVersionIn(lastGood))
            assertFalse(lastGoodTemporary.exists())
        }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("E-02: a last good copy whose write fails leaves the previous one in place with the partial copy deleted at once, the start goes on, and the next start removes a temporary file left by a process that ended")
    fun aFailedCopyKeepsThePreviousOne() = runBlocking {
        started().close()
        started().also { it.main.openHelper.writableDatabase.execSQL("UPDATE coordinator_state SET state_version = 7") }.close()
        started().close()
        assertEquals(7L, stateVersionIn(lastGood))
        started().also { it.main.openHelper.writableDatabase.execSQL("UPDATE coordinator_state SET state_version = 8") }.close()
        val files = StartFiles(mainFile.parentFile!!, context.noBackupFilesDir)
        val check = SqliteDatabaseCheck(SlussenStorage.MAIN_VALUES)
        val failing: (File, File) -> Unit = { from, to ->
            if (to == files.lastGoodTemporary) {
                to.writeBytes(from.readBytes().copyOf(512))
                throw IOException("A write failure planted by the test.")
            }
            from.copyTo(to, overwrite = true)
        }

        val outcome = StartSequence(files, check, check, check, clock, copyFile = failing).run()

        assertEquals(StartKind.Normal, outcome.kind)
        assertEquals(7L, stateVersionIn(lastGood))
        assertFalse(lastGoodTemporary.exists(), "the partial copy is deleted at once")
        lastGoodTemporary.writeText("a partial copy left by a process that ended")
        started().close()
        assertFalse(lastGoodTemporary.exists())
        assertEquals(8L, stateVersionIn(lastGood))
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("E-03: slussen.db with a planted unknown Values text is set aside unchanged, the last good copy is used, the part is named and a First Upload Matching of cause Last Good Copy opens")
    fun anUnknownValuesTextStartsFromTheLastGoodCopy() = runBlocking {
        started().close()
        started().close()
        SQLiteDatabase.openDatabase(mainFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("UPDATE coordinator_state SET mode = 'Mystery'") }
        val planted = mainFile.readBytes()

        val storage = started()

        assertEquals(StartKind.LastGoodCopy, storage.startState.startKind)
        assertEquals(StoredPart.TransactionsDecisionsAndSettings, storage.startState.unreadableParts.single().part)
        assertTrue(storage.startState.unreadableParts.single().startedFromLastGoodCopy)
        assertTrue(storage.firstUploadMatching.openChecks().any { it.cause == FirstUploadMatchingCause.LastGoodCopy })
        assertEquals(CoordinatorMode.Normal, storage.coordinator.mode())
        val kept = setAside(mainFile.parentFile!!, "slussen.db").single()
        assertTrue(kept.readBytes().contentEquals(planted), "the original is kept unchanged")
        storage.close()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-012"], requirements = ["NFR-005"])
    @DisplayName("E-03 (S-13): a damaged journal.db and a damaged device.db are kept unchanged and named, and open no First Upload Matching and block no Upload")
    fun damagedJournalAndDeviceOpenNoFirstUploadMatching() = runBlocking {
        started().close()
        val openBefore = started().let { storage ->
            // Room makes journal.db at its first use.
            storage.journal.openHelper.writableDatabase
            storage.firstUploadMatching.openChecks().size.also { storage.close() }
        }
        val journal = SlussenDatabases.journalFile(context)
        val device = SlussenDatabases.deviceFile(context)
        listOf(journal, device).forEach { file ->
            val bytes = file.readBytes()
            for (i in 100 until bytes.size) bytes[i] = 0x5A
            file.writeBytes(bytes)
        }

        val storage = started()

        assertEquals(StartKind.Normal, storage.startState.startKind)
        assertEquals(
            setOf(StoredPart.CredentialsConsentsAndOfferedBankAccounts, StoredPart.DecisionJournal),
            storage.startState.unreadableParts.map { it.part }.toSet(),
        )
        assertEquals(openBefore, storage.firstUploadMatching.openChecks().size)
        assertEquals(CoordinatorMode.Normal, storage.coordinator.mode())
        assertEquals(1, setAside(context.noBackupFilesDir, "journal.db").size)
        assertEquals(1, setAside(context.noBackupFilesDir, "device.db").size)
        storage.close()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("E-04: with no last good copy, an unreadable slussen.db starts empty with the default content: every default Operator Setting and the default Transfer Descriptions")
    fun withoutALastGoodCopyItStartsEmpty() = runBlocking {
        started().close()
        lastGood.delete()
        val bytes = mainFile.readBytes()
        for (i in 100 until bytes.size) bytes[i] = 0x5A
        mainFile.writeBytes(bytes)

        val storage = started()

        assertEquals(StartKind.LastGoodCopy, storage.startState.startKind)
        assertFalse(storage.startState.unreadableParts.single().startedFromLastGoodCopy)
        assertEquals(OperatorSettings.DEFAULT, storage.settings.current())
        assertTrue(storage.settings.transferDescriptions().isNotEmpty())
        assertTrue(storage.firstUploadMatching.openChecks().any { it.cause == FirstUploadMatchingCause.LastGoodCopy })
        storage.close()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("E-03 (ADR-002 §8 step 4, W4-05): stored data a read finds unreadable while running is recorded; the next start sets slussen.db aside unchanged, starts from the last good copy and opens a First Upload Matching")
    fun unreadableWhileRunningIsHandledByTheNextStart() = runBlocking {
        started().close()
        started().also { storage ->
            storage.connections.serveBudgets(
                listOf(BudgetToServe("budget-household", "Household", CurrencyCode("USD"), listOf(BudgetAccountToStore("ba-checking", "Checking", Amount(0))))),
                setOf("budget-household"),
                clock.instant(),
            )
        }.close()
        started().close()
        val storage = started()
        storage.main.openHelper.writableDatabase.execSQL("UPDATE budget SET currency = 'us dollars'")

        val found = runCatching { storage.connections.budgets() }.exceptionOrNull()

        assertTrue(found is UnreadableStoredData, "$found")
        assertEquals(StoredPart.TransactionsDecisionsAndSettings, (found as UnreadableStoredData).part)
        UnreadableWhileRunning.of(context).record(found)
        storage.close()
        val planted = mainFile.readBytes()

        val next = started()

        assertEquals(StartKind.LastGoodCopy, next.startState.startKind)
        assertTrue(next.firstUploadMatching.openChecks().any { it.cause == FirstUploadMatchingCause.LastGoodCopy })
        assertEquals(listOf("USD"), next.connections.budgets().map { it.currency.code })
        assertTrue(setAside(mainFile.parentFile!!, "slussen.db").single().readBytes().contentEquals(planted))
        next.close()
        assertEquals(StartKind.Normal, started().also { it.close() }.startState.startKind)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-012"], requirements = ["NFR-005"])
    @DisplayName("E-03 (ADR-002 §8 steps 4, 5): journal.db found unreadable while running is set aside and named at the next start, with no First Upload Matching")
    fun unreadableJournalWhileRunningIsOnlyNamed() = runBlocking {
        started().close()
        val openBefore = started().let { storage -> storage.firstUploadMatching.openChecks().size.also { storage.close() } }

        UnreadableWhileRunning.of(context).record(UnreadableStoredData(StoredPart.DecisionJournal))
        val next = started()

        assertEquals(StartKind.Normal, next.startState.startKind)
        assertEquals(listOf(StoredPart.DecisionJournal), next.startState.unreadableParts.map { it.part })
        assertEquals(openBefore, next.firstUploadMatching.openChecks().size)
        assertEquals(1, setAside(context.noBackupFilesDir, "journal.db").size)
        next.close()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("E-03 (ADR-002 §8 step 4): a page SQLite finds corrupt while running reports unreadable stored data of slussen.db and keeps the file, never deleting it as SQLite's default does")
    fun aCorruptPageKeepsTheFile() = runBlocking {
        started().close()
        val storage = started()
        val rootPage = storage.main.openHelper.readableDatabase.query("SELECT rootpage FROM sqlite_master WHERE name = 'budget'").use { it.moveToFirst(); it.getLong(0) }
        val pageSize = storage.main.openHelper.readableDatabase.query("PRAGMA page_size").use { it.moveToFirst(); it.getLong(0) }
        storage.close()
        RandomAccessFile(mainFile, "rw").use { file ->
            file.seek((rootPage - 1) * pageSize)
            file.write(ByteArray(pageSize.toInt()) { 0x5A })
        }
        val damaged = mainFile.readBytes()
        val database = SlussenDatabases.openMain(context)

        val found = runCatching { database.openHelper.readableDatabase.query("SELECT * FROM budget").use { it.count } }.exceptionOrNull()

        val unreadable = generateSequence(found) { it.cause }.filterIsInstance<UnreadableStoredData>().firstOrNull()
        assertNotNull(unreadable, "$found")
        assertEquals(StoredPart.TransactionsDecisionsAndSettings, unreadable!!.part)
        assertTrue(mainFile.exists())
        assertTrue(mainFile.readBytes().contentEquals(damaged))
        runCatching { database.close() }
        Unit
    }

    private suspend fun servedHousehold() {
        started().also { storage ->
            storage.connections.serveBudgets(
                listOf(BudgetToServe("budget-household", "Household", CurrencyCode("USD"), listOf(BudgetAccountToStore("ba-checking", "Checking", Amount(0))))),
                setOf("budget-household"),
                clock.instant(),
            )
        }.close()
        started().close()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("S-B-109: a currency the mapper cannot read is found by the start's own check too, so it never enters the last good copy; the start sets the file aside and starts from the copy")
    fun aCurrencyTheMapperCannotReadIsFoundAtTheStart() = runBlocking {
        servedHousehold()
        SQLiteDatabase.openDatabase(mainFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("UPDATE budget SET currency = 'us dollars'") }
        assertFalse(SqliteDatabaseCheck(SlussenStorage.MAIN_VALUES, SlussenStorage.MAIN_ROWS).isReadable(mainFile))

        val next = started()

        assertEquals(StartKind.LastGoodCopy, next.startState.startKind)
        assertEquals(listOf("USD"), next.connections.budgets().map { it.currency.code })
        next.close()
        assertTrue(SqliteDatabaseCheck(SlussenStorage.MAIN_VALUES, SlussenStorage.MAIN_ROWS).isReadable(lastGood))
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("S-B-109: a second record of slussen.db by the running app with no normal start between asks for no reopening and writes no start intent; the next start goes as far as its own check")
    fun aSecondRecordDoesNotLoop() = runBlocking {
        servedHousehold()
        val recorder = UnreadableWhileRunning.of(context)
        assertEquals(AfterRecord.EndAndReopen, recorder.record(UnreadableStoredData(StoredPart.TransactionsDecisionsAndSettings)))
        assertEquals(StartKind.LastGoodCopy, started().also { it.close() }.startState.startKind)

        assertEquals(AfterRecord.EndOnly, recorder.record(UnreadableStoredData(StoredPart.TransactionsDecisionsAndSettings)))
        val next = started()

        assertEquals(StartKind.Normal, next.startState.startKind)
        assertEquals(1, setAside(mainFile.parentFile!!, "slussen.db").size)
        next.close()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-012"], requirements = ["NFR-005"])
    @DisplayName("S-B-110: device.db or journal.db found unreadable while running stops its writes at once, each refused as an ordinary failure to store, while its reads and slussen.db go on")
    fun aStoppedPartRefusesWritesAndKeepsReading() = runBlocking {
        started().close()
        val storage = started()
        val recorder = UnreadableWhileRunning.of(context)

        assertEquals(AfterRecord.EndWhenNoUploadIsWritten, recorder.record(UnreadableStoredData(StoredPart.CredentialsConsentsAndOfferedBankAccounts)))
        assertEquals(AfterRecord.EndWhenNoUploadIsWritten, recorder.record(UnreadableStoredData(StoredPart.DecisionJournal)))

        val deviceWrite = runCatching { storage.device.openHelper.writableDatabase.execSQL("DELETE FROM service_credential") }.exceptionOrNull()
        val journalWrite = runCatching { storage.journal.openHelper.writableDatabase.execSQL("DELETE FROM decision_journal_entry") }.exceptionOrNull()
        assertTrue(deviceWrite is Exception, "$deviceWrite")
        assertTrue(journalWrite is Exception, "$journalWrite")
        assertEquals(0, storage.device.openHelper.readableDatabase.query("SELECT COUNT(*) FROM service_credential").use { it.moveToFirst(); it.getInt(0) })
        storage.settings.current()
        storage.main.openHelper.writableDatabase.execSQL("UPDATE coordinator_state SET scheduled_fetch_deferred = scheduled_fetch_deferred")
        storage.close()
    }
}
