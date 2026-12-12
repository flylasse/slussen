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

    private val main = StoredPart.TransactionsDecisionsAndSettings
    private val device = StoredPart.CredentialsConsentsAndOfferedBankAccounts
    private val journal = StoredPart.DecisionJournal

    /** The parts whose writes the record stopped, in order. */
    private val stopped = mutableListOf<StoredPart>()

    private fun running() = UnreadableWhileRunning(files, stop = { stopped += it })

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

        running().record(UnreadableStoredData(main))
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
    @DisplayName("A1 (ADR-002 §8 step 4, S-B-109): a start ended at any boundary after it set aside the slussen.db found unreadable is finished by the next one from the last good copy, which is never set aside itself while the first is kept")
    fun anInterruptedStartAfterTheRunningPathFinishes() {
        val later = listOf(StartBoundary.UnreadableSetAside, StartBoundary.LastGoodCopyInPlace, StartBoundary.LastGoodCopyMade)
        later.forEach { at ->
            root.listFiles()!!.forEach { it.deleteRecursively() }
            databases.mkdirs()
            noBackup.mkdirs()
            runningWith(main = "transactions with an unreadable row", lastGood = "good transactions")
            files.unreadableWhileRunning.delete()
            running().record(UnreadableStoredData(main))
            val ended = runCatching {
                StartSequence(files, passesEveryCheck, passesEveryCheck, passesEveryCheck, MutableClock(), boundary = { if (it == at) error("ended") }).run()
            }
            assertTrue(ended.isFailure, "$at")

            val outcome = sequence().run()

            assertEquals(FirstUploadMatchingCause.LastGoodCopy, outcome.firstUploadMatchingCause, "$at")
            assertEquals("good transactions", files.main.readText(), "$at: the replacement is kept")
            assertEquals(listOf("transactions with an unreadable row"), setAside(databases, "slussen.db"), "$at: only the unreadable one is set aside")
        }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-012"], requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 steps 4, 5): device.db or journal.db found unreadable while running is set aside unchanged at the next start and named, with no start intent and no First Upload Matching")
    fun unreadableDeviceOrJournalWhileRunningIsOnlyNamed() {
        runningWith(main = "good transactions", lastGood = "good transactions")
        files.device.writeText("credentials with an unreadable row")
        files.journal.writeText("journal with an unreadable row")

        val running = running()
        running.record(UnreadableStoredData(device))
        running.record(UnreadableStoredData(journal))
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

        running().record(UnreadableStoredData(main))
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
                throw UnreadableStoredData(main)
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

        val found = runCatching { KeepUnreadableFiles.callbackOf(roomsOwn, KeepUnreadableFiles.partOf("device.db")).onCorruption(database) }.exceptionOrNull()

        assertTrue(found is UnreadableStoredData, "$found")
        assertEquals(device, (found as UnreadableStoredData).part)
        assertEquals("a corrupt database", files.device.readText())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("S-B-109: a second record of slussen.db with no normal start between writes no start intent and opens the app no more; the next start goes as far as its own check goes, and after a normal start a record is the first again")
    fun aSecondRecordNeverLoops() {
        runningWith(main = "transactions with a row the check misses", lastGood = "transactions with a row the check misses")
        assertEquals(AfterRecord.EndAndReopen, running().record(UnreadableStoredData(main)))
        val first = sequence().run()
        sequence().finish()
        assertEquals(StartKind.LastGoodCopy, first.kind)

        assertEquals(AfterRecord.EndOnly, running().record(UnreadableStoredData(main)))
        assertFalse(files.intent.exists(), "no start intent: the next start goes only as far as its own check")
        val second = sequence().run()

        assertEquals(StartKind.Normal, second.kind)
        assertEquals(listOf("transactions with a row the check misses"), setAside(databases, "slussen.db"), "nothing more is set aside")
        assertEquals(AfterRecord.EndAndReopen, running().record(UnreadableStoredData(main)))
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-012"], requirements = ["NFR-005"])
    @DisplayName("S-B-110: device.db or journal.db found unreadable while running stops that part's writes before anything else, and the process ends only once no Upload is being written")
    fun deviceOrJournalStopsItsWritesFirst() {
        runningWith(main = "good transactions", lastGood = "good transactions")
        val order = mutableListOf<String>()
        val recorder = UnreadableWhileRunning(files, flushDirectory = { order += "recorded" }, stop = { order += "stopped $it" })

        assertEquals(AfterRecord.EndWhenNoUploadIsWritten, recorder.record(UnreadableStoredData(device)))
        assertEquals(AfterRecord.EndWhenNoUploadIsWritten, recorder.record(UnreadableStoredData(journal)))

        assertEquals(listOf("stopped $device", "recorded", "stopped $journal", "recorded"), order)
        assertFalse(files.intent.exists())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("ADR-002 §8 step 4: a record of device.db or journal.db that could not be renamed into place fails, never counted as recorded")
    fun aRecordThatCannotBeRenamedFails() {
        files.unreadableFound.mkdirs()
        File(files.unreadableFound, "in the way").writeText("x")

        val failed = runCatching { running().record(UnreadableStoredData(device)) }

        assertTrue(failed.exceptionOrNull() is IllegalStateException, "$failed")
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("ADR-002 §6, §8 step 4: a start deletes every temporary file the running app or Start Over left; a temporary list of unreadable parts names nothing")
    fun leftoverTemporaryFilesAreDeleted() {
        runningWith(main = "good transactions", lastGood = "good transactions")
        listOf(files.unreadableFoundTemporary, files.runningIntentTemporary, files.startOverIntentTemporary, files.intentTemporary).forEach {
            it.writeText("${device.name}\n")
        }

        val outcome = sequence().run()

        assertEquals(emptyList<UnreadablePart>(), outcome.unreadableParts)
        listOf(files.unreadableFoundTemporary, files.runningIntentTemporary, files.startOverIntentTemporary, files.intentTemporary).forEach {
            assertFalse(it.exists(), "${it.name} is left")
        }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("ADR-002 §3 O-17: Start Over deletes the list of parts the running app found unreadable, so the new installation names none")
    fun startOverForgetsWhatWasFound() {
        runningWith(main = "old transactions", lastGood = "old transactions")
        files.device.writeText("old credentials")
        running().record(UnreadableStoredData(device))
        runBlocking { FileStartOverStore(files).recordStartOver(emptyList()) }

        val outcome = sequence().run()

        assertTrue(outcome.startedOver)
        assertEquals(emptyList<UnreadablePart>(), outcome.unreadableParts)
        assertFalse(files.unreadableFound.exists())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("ADR-002 §8 step 4: the record of the running app waits for the start intent's lock, which Start Over's record holds while it checks and writes")
    fun theRecordWaitsForTheIntentsLock() {
        runningWith(main = "transactions", lastGood = "transactions")
        val recording = Thread { running().record(UnreadableStoredData(main)) }

        synchronized(StartIntentLock) {
            recording.start()
            recording.join(WAIT_MILLIS)
            assertTrue(recording.isAlive, "the record went on while the lock was held")
            assertFalse(files.intent.exists())
        }
        recording.join()

        assertTrue(files.intent.exists())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("ADR-002 §8 step 4: the running app and Start Over each write the start intent through a temporary file of its own, never the other's or the start's")
    fun eachWriterHasItsOwnTemporaryFile() {
        runningWith(main = "transactions", lastGood = "transactions")
        files.startOverIntentTemporary.writeText("Start Over half written")
        files.intentTemporary.writeText("the start's own")

        running().record(UnreadableStoredData(main))

        assertEquals("Start Over half written", files.startOverIntentTemporary.readText())
        assertEquals("the start's own", files.intentTemporary.readText())
        files.intent.delete()
        files.runningIntentTemporary.writeText("running half written")

        runBlocking { FileStartOverStore(files).recordStartOver(emptyList()) }

        assertEquals("running half written", files.runningIntentTemporary.readText())
        assertEquals("the start's own", files.intentTemporary.readText())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("ADR-002 §8 step 4: the part a database file holds is known by its name; one not known is slussen.db, which holds every Upload back, and a line of the list that names no part is left out")
    fun partsAreKnownByName() {
        assertEquals(main, KeepUnreadableFiles.partOf("slussen.db"))
        assertEquals(device, KeepUnreadableFiles.partOf("/data/no_backup/device.db"))
        assertEquals(journal, KeepUnreadableFiles.partOf("journal.db"))
        assertEquals(main, KeepUnreadableFiles.partOf("devise.db"))
        assertEquals(main, KeepUnreadableFiles.partOf(null))
        files.unreadableFound.writeText("devise.db\n${journal.name}\n")

        assertEquals(setOf(journal), readFoundWhileRunning(files))
    }

    private companion object {
        /** How long the test lets the record run while the lock is held before it looks. */
        const val WAIT_MILLIS = 300L
    }
}
