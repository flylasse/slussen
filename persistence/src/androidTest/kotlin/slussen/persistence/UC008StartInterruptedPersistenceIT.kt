package slussen.persistence

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.consent.ConsentNotEnded
import slussen.core.consent.NotEndedBecause
import slussen.core.port.CoordinatorMode
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.StartKind
import slussen.persistence.start.FileStartOverStore
import slussen.persistence.start.StartBoundary
import slussen.persistence.start.StartFiles
import slussen.pluginapi.testfixtures.UseCase
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * ADR-005 §7, E-12, on a device or emulator with API 26: the start sequence of ADR-002 §6 ended at each of its
 * boundaries, as a process that dies there, for a new installation, a restored backup, a last good copy and Start Over,
 * the platform's SQLite and Room included. Every next start finds the start intent, finishes the work and opens a First
 * Upload Matching of the same cause; none looks like a normal start. Invented data only (C-005).
 */
@DisplayName("UC-008: Check Import Status, a start ended at each boundary, on the device")
class UC008StartInterruptedPersistenceIT {
    private val clock = Clock.fixed(Instant.parse("2026-10-15T12:00:00Z"), ZoneOffset.UTC)
    private val context get() = DeviceFiles.context
    private val mainFile get() = SlussenDatabases.mainFile(context)
    private val files get() = StartFiles(mainFile.parentFile!!, context.noBackupFilesDir)

    /** The process ending at a boundary: nothing after it runs. */
    private class Ended : RuntimeException("The process ended here.")

    @BeforeEach
    fun fresh() = DeviceFiles.wipe()

    private fun SlussenStorage.close() {
        main.close(); device.close(); journal.close()
    }

    private enum class Cause(val expected: FirstUploadMatchingCause, val kind: StartKind) {
        NewInstallation(FirstUploadMatchingCause.NewInstallation, StartKind.NewInstallation),
        RestoredBackup(FirstUploadMatchingCause.RestoredBackup, StartKind.RestoredBackup),
        LastGoodCopy(FirstUploadMatchingCause.LastGoodCopy, StartKind.LastGoodCopy),
        StartOver(FirstUploadMatchingCause.NewInstallation, StartKind.NewInstallation),
    }

    /** Plants the files of [cause] after a wipe: what a device holds when that start begins. */
    private suspend fun plant(cause: Cause) {
        DeviceFiles.wipe()
        if (cause == Cause.NewInstallation) return
        SlussenStorage.open(context, clock).close()
        SlussenStorage.open(context, clock).close()
        when (cause) {
            Cause.RestoredBackup -> {
                // Android restores slussen.db and never noBackupFilesDir (ADR-002 §5).
                context.noBackupFilesDir.listFiles()!!.forEach { it.deleteRecursively() }
            }
            Cause.LastGoodCopy ->
                SQLiteDatabase.openDatabase(mainFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("UPDATE coordinator_state SET mode = 'Mystery'") }
            Cause.StartOver ->
                FileStartOverStore(files).recordStartOver(listOf(ConsentNotEnded("Kestrel Bank", "Example Consents", NotEndedBecause.NotConfirmed)))
            Cause.NewInstallation -> Unit
        }
    }

    private suspend fun boundariesOf(cause: Cause): List<StartBoundary> {
        plant(cause)
        val passed = mutableListOf<StartBoundary>()
        SlussenStorage.open(context, clock) { passed += it }.close()
        return passed
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A8: First Upload Matching Open", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("E-12: each start that opens a First Upload Matching records its intent first and ends with First Upload Matching committed before the intent is deleted")
    fun eachCausePassesItsBoundaries() = runBlocking {
        Cause.entries.forEach { cause ->
            val boundaries = boundariesOf(cause)
            assertEquals(StartBoundary.FirstUploadMatchingOpened, boundaries.last(), "$cause: $boundaries")
            if (cause == Cause.StartOver) {
                assertEquals(StartBoundary.OldDataDeleted, boundaries.first(), "$cause: $boundaries")
            } else {
                assertEquals(StartBoundary.IntentRecorded, boundaries.first(), "$cause: $boundaries")
            }
        }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A8: First Upload Matching Open", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("E-12: a start ended at any boundary is finished by the next start, which opens a First Upload Matching of the same cause, resets the coordinator and deletes the intent; it never looks like a normal start")
    fun aStartEndedAtAnyBoundaryIsFinished() = runBlocking {
        Cause.entries.forEach { cause ->
            boundariesOf(cause).forEach { at ->
                plant(cause)
                val ended = runCatching { SlussenStorage.open(context, clock) { if (it == at) throw Ended() } }
                assertTrue(ended.exceptionOrNull() is Ended, "$cause at $at: ${ended.exceptionOrNull()}")
                assertTrue(files.intent.exists(), "$cause at $at: the intent must survive the end")

                val next = SlussenStorage.open(context, clock)

                assertNotEquals(StartKind.Normal, next.startState.startKind, "$cause at $at")
                assertEquals(cause.kind, next.startState.startKind, "$cause at $at")
                assertTrue(next.firstUploadMatching.openChecks().any { it.cause == cause.expected }, "$cause at $at")
                assertEquals(CoordinatorMode.Normal, next.coordinator.mode(), "$cause at $at")
                assertEquals(cause == Cause.StartOver, next.startState.startedOver, "$cause at $at")
                assertFalse(files.intent.exists(), "$cause at $at: the intent is deleted once First Upload Matching is committed")
                next.close()
                val after = SlussenStorage.open(context, clock)
                assertEquals(StartKind.Normal, after.startState.startKind, "$cause at $at: the start after it")
                after.close()
            }
        }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A8: First Upload Matching Open", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("E-12 (ADR-002 §6): a start ended after First Upload Matching was committed and before the intent was deleted opens a second one at the next start, which the same confirmation closes")
    fun endedBetweenSteps5And6OpensASecondOne() = runBlocking {
        plant(Cause.RestoredBackup)
        runCatching { SlussenStorage.open(context, clock) { if (it == StartBoundary.FirstUploadMatchingOpened) throw Ended() } }

        val next = SlussenStorage.open(context, clock)

        assertEquals(2, next.firstUploadMatching.openChecks().count { it.cause == FirstUploadMatchingCause.RestoredBackup })
        next.close()
        assertTrue(File(context.noBackupFilesDir, "installation.id").exists())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("E-12 (ADR-002 §8 step 4, S-B-109): a start from the running app's record ended at each boundary after the set-aside is finished by the next start, which keeps the replacement and sets nothing more aside")
    fun aRunningPathStartEndedLaterKeepsTheReplacement() = runBlocking {
        val later = listOf(StartBoundary.UnreadableSetAside, StartBoundary.LastGoodCopyInPlace, StartBoundary.LastGoodCopyMade, StartBoundary.FirstUploadMatchingOpened)
        later.forEach { at ->
            DeviceFiles.wipe()
            SlussenStorage.open(context, clock).close()
            SlussenStorage.open(context, clock).close()
            slussen.persistence.start.UnreadableWhileRunning.of(context)
                .record(UnreadableStoredData(slussen.core.port.StoredPart.TransactionsDecisionsAndSettings))
            runCatching { SlussenStorage.open(context, clock) { if (it == at) throw Ended() } }

            val next = SlussenStorage.open(context, clock)

            assertEquals(StartKind.LastGoodCopy, next.startState.startKind, "$at")
            next.close()
            val setAside = mainFile.parentFile!!.listFiles()!!.filter { it.name.startsWith("slussen.db.unreadable-") }
            assertEquals(1, setAside.size, "$at: only the file found unreadable is set aside")
        }
    }
}
