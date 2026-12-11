package slussen.persistence.start

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.StartKind
import slussen.core.port.StoredPart
import slussen.core.port.UnreadablePart
import slussen.persistence.KeepUnreadableFiles
import slussen.persistence.UnreadableStoredData
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.MutableClock
import java.io.File
import java.lang.reflect.Proxy

/**
 * ADR-002 §8 step 4 (W4-05), stored data found unreadable while Slussen runs, on plain files: what the running process
 * records before it ends, and how the next start treats it. The check here passes every file, as SQLite's would for data
 * that only a read while running finds unreadable. The instrumented `UC008LastGoodCopyPersistenceIT` runs it on a device.
 */
class UC008UnreadableWhileRunningTest {
    @TempDir
    lateinit var root: File

    private val databases by lazy { File(root, "databases").apply { mkdirs() } }
    private val noBackup by lazy { File(root, "no_backup").apply { mkdirs() } }
    private val files by lazy { StartFiles(databases, noBackup) }
    private val passesEveryCheck = DatabaseCheck { true }

    private fun sequence() = StartSequence(files, passesEveryCheck, passesEveryCheck, passesEveryCheck, MutableClock())

    /** A normal start, after which slussen.db holds [main] and its last good copy [lastGood]. */
    private fun runningWith(main: String, lastGood: String) {
        files.installationId.writeText("marker")
        files.main.writeText(lastGood)
        assertEquals(StartKind.Normal, sequence().run().kind)
        files.main.writeText(main)
    }

    private fun setAside(directory: File, stem: String) = directory.listFiles()!!.filter { it.name.startsWith("$stem.unreadable-") }.map { it.readText() }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4): slussen.db found unreadable while running is set aside unchanged at the next start, even where the start's check passes it; the last good copy takes its place and a First Upload Matching opens")
    fun unreadableMainWhileRunningStartsFromTheLastGoodCopy() {
        runningWith(main = "transactions with an unreadable row", lastGood = "good transactions")
        files.mainJournal.writeText("leftover journal")

        UnreadableWhileRunning(files).record(UnreadableStoredData("slussen.db"))
        val outcome = sequence().run()

        assertEquals(StartKind.LastGoodCopy, outcome.kind)
        assertEquals(FirstUploadMatchingCause.LastGoodCopy, outcome.firstUploadMatchingCause)
        assertEquals(listOf(UnreadablePart(StoredPart.TransactionsDecisionsAndSettings, startedFromLastGoodCopy = true)), outcome.unreadableParts)
        assertEquals("good transactions", files.main.readText())
        assertEquals(listOf("transactions with an unreadable row"), setAside(databases, "slussen.db"))
        assertEquals(listOf("leftover journal"), setAside(databases, "slussen.db-journal"))
        sequence().finish()
        assertEquals(StartKind.Normal, sequence().run().kind)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4): a start ended after it set aside the slussen.db found unreadable is finished by the next one from the last good copy, which is never set aside itself while the first is kept")
    fun anInterruptedStartAfterTheRunningPathFinishes() {
        runningWith(main = "transactions with an unreadable row", lastGood = "good transactions")
        UnreadableWhileRunning(files).record(UnreadableStoredData("slussen.db"))
        val ended = runCatching {
            StartSequence(files, passesEveryCheck, passesEveryCheck, passesEveryCheck, MutableClock(), boundary = { if (it == StartBoundary.UnreadableSetAside) error("ended") }).run()
        }
        assertTrue(ended.isFailure)

        val outcome = sequence().run()

        assertEquals(FirstUploadMatchingCause.LastGoodCopy, outcome.firstUploadMatchingCause)
        assertEquals("good transactions", files.main.readText())
        assertEquals(listOf("transactions with an unreadable row"), setAside(databases, "slussen.db"))
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-012"], requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 steps 4, 5): device.db or journal.db found unreadable while running is set aside unchanged at the next start and named, with no start intent and no First Upload Matching")
    fun unreadableDeviceOrJournalWhileRunningIsOnlyNamed() {
        runningWith(main = "good transactions", lastGood = "good transactions")
        files.device.writeText("credentials with an unreadable row")
        files.journal.writeText("journal with an unreadable row")

        val running = UnreadableWhileRunning(files)
        running.record(UnreadableStoredData("device.db"))
        running.record(UnreadableStoredData("journal.db"))
        assertFalse(files.intent.exists())
        val outcome = sequence().run()

        assertEquals(StartKind.Normal, outcome.kind)
        assertNull(outcome.firstUploadMatchingCause)
        assertEquals(
            listOf(StoredPart.CredentialsConsentsAndOfferedBankAccounts, StoredPart.DecisionJournal),
            outcome.unreadableParts.map { it.part },
        )
        assertFalse(files.device.exists())
        assertFalse(files.journal.exists())
        assertEquals(listOf("credentials with an unreadable row"), setAside(noBackup, "device.db"))
        assertEquals(listOf("journal with an unreadable row"), setAside(noBackup, "journal.db"))
        assertEquals("good transactions", files.main.readText())
        assertEquals(emptyList<UnreadablePart>(), sequence().run().unreadableParts)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("ADR-002 §8 step 4, §3 O-17: unreadable data found after Start Over was recorded leaves Start Over's record as it is, so the next start still deletes everything")
    fun startOverIsNeverOverwritten() {
        runningWith(main = "old transactions", lastGood = "old transactions")
        runBlocking { FileStartOverStore(files).recordStartOver(emptyList()) }

        UnreadableWhileRunning(files).record(UnreadableStoredData("slussen.db"))
        val outcome = sequence().run()

        assertTrue(outcome.startedOver)
        assertEquals(FirstUploadMatchingCause.NewInstallation, outcome.firstUploadMatchingCause)
        assertFalse(files.main.exists())
        assertFalse(files.lastGood.exists())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("NFR-023 (ADR-002 §8 step 4): unreadable stored data is no Exception, so no catch that answers a failure to store lets the app go on with it")
    fun unreadableStoredDataPassesEveryCatchOfAFailure() {
        val answeredAsAFailure = runCatching {
            try {
                throw UnreadableStoredData("slussen.db")
            } catch (failure: Exception) {
                "answered as a failure to store"
            }
        }

        assertTrue(answeredAsAFailure.exceptionOrNull() is UnreadableStoredData, "$answeredAsAFailure")
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("ADR-002 §8 step 4: SQLite reporting a corrupt database keeps the file, never deletes it as SQLite's default does, and reports it as unreadable stored data of that file")
    fun corruptionKeepsTheFile() {
        files.device.writeText("a corrupt database")
        val database = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, method, _ ->
            when (method.name) {
                "getPath" -> files.device.path
                "isOpen" -> false
                else -> null
            }
        } as SupportSQLiteDatabase
        val roomsOwn = object : SupportSQLiteOpenHelper.Callback(7) {
            override fun onCreate(db: SupportSQLiteDatabase) = Unit
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }

        val found = runCatching { KeepUnreadableFiles.callbackOf(roomsOwn).onCorruption(database) }.exceptionOrNull()

        assertTrue(found is UnreadableStoredData, "$found")
        assertEquals("device.db", (found as UnreadableStoredData).part)
        assertEquals("a corrupt database", files.device.readText())
    }
}
