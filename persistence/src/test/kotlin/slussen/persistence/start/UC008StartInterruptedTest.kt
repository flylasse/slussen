package slussen.persistence.start

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slussen.core.consent.ConsentNotEnded
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.StartKind
import slussen.persistence.SlussenDatabases
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.MutableClock
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking

/**
 * ADR-005 §7, E-12 and E-02 on plain files (the instrumented `UC008StartInterruptedPersistenceIT` runs the same on a
 * device with SQLite's own check): the start sequence of ADR-002 §6 stopped at each of its boundaries, as a process that
 * ends there, for each cause that opens a First Upload Matching; and a last good copy whose write fails.
 */
class UC008StartInterruptedTest {
    @TempDir
    lateinit var root: File

    private val databases by lazy { File(root, "databases").apply { mkdirs() } }
    private val noBackup by lazy { File(root, "no_backup").apply { mkdirs() } }
    private val files by lazy { StartFiles(databases, noBackup) }
    private val readable = DatabaseCheck { !it.readText().startsWith("GARBAGE") }

    /** The process ending at a boundary: nothing after it runs. */
    private class Ended : RuntimeException("The process ended here.")

    private fun sequence(boundary: (StartBoundary) -> Unit = {}, copyFile: ((File, File) -> Unit)? = null) =
        if (copyFile == null) {
            StartSequence(files, readable, readable, readable, MutableClock(), boundary = boundary)
        } else {
            StartSequence(files, readable, readable, readable, MutableClock(), boundary = boundary, copyFile = copyFile)
        }

    /** The boundaries a whole start passes, in their order. */
    private fun boundariesOfAWholeStart(): List<StartBoundary> {
        val passed = mutableListOf<StartBoundary>()
        sequence(boundary = { passed += it }).run()
        return passed
    }

    private enum class Cause { NewInstallation, MarkerWithoutData, RestoredBackup, LastGoodCopy, StartOver }

    /** Plants the files of [cause] and returns what the main file must hold once the start has finished. */
    private fun plant(cause: Cause): String? {
        root.listFiles()!!.forEach { it.deleteRecursively() }
        databases.mkdirs()
        noBackup.mkdirs()
        return when (cause) {
            Cause.NewInstallation -> null
            Cause.MarkerWithoutData -> {
                files.installationId.writeText("marker")
                null
            }
            Cause.RestoredBackup -> {
                files.main.writeText("restored transactions")
                "restored transactions"
            }
            Cause.LastGoodCopy -> {
                files.main.writeText("good transactions")
                sequence().run()
                sequence().finish()
                files.main.writeText("GARBAGE bytes")
                "good transactions"
            }
            Cause.StartOver -> {
                files.main.writeText("old transactions")
                files.installationId.writeText("marker")
                files.lastGood.writeText("old transactions")
                runBlocking { FileStartOverStore(files).recordStartOver(listOf(ConsentNotEnded("Kestrel Bank", "Example Consents", slussen.core.consent.NotEndedBecause.NotConfirmed))) }
                null
            }
        }
    }

    private fun expectedCause(cause: Cause) = when (cause) {
        Cause.NewInstallation, Cause.MarkerWithoutData, Cause.StartOver -> FirstUploadMatchingCause.NewInstallation
        Cause.RestoredBackup -> FirstUploadMatchingCause.RestoredBackup
        Cause.LastGoodCopy -> FirstUploadMatchingCause.LastGoodCopy
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A8: First Upload Matching Open", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("E-12: each cause passes the boundaries of ADR-002 §6 in order, the start intent recorded before anything else is changed")
    fun eachCausePassesItsBoundaries() {
        plant(Cause.NewInstallation)
        assertEquals(listOf(StartBoundary.IntentRecorded, StartBoundary.InstallationMarked), boundariesOfAWholeStart())
        plant(Cause.MarkerWithoutData)
        assertEquals(listOf(StartBoundary.IntentRecorded), boundariesOfAWholeStart())
        plant(Cause.RestoredBackup)
        assertEquals(listOf(StartBoundary.IntentRecorded, StartBoundary.InstallationMarked, StartBoundary.LastGoodCopyMade), boundariesOfAWholeStart())
        plant(Cause.LastGoodCopy)
        assertEquals(
            listOf(StartBoundary.IntentRecorded, StartBoundary.UnreadableSetAside, StartBoundary.LastGoodCopyInPlace, StartBoundary.LastGoodCopyMade),
            boundariesOfAWholeStart(),
        )
        plant(Cause.StartOver)
        assertEquals(listOf(StartBoundary.OldDataDeleted, StartBoundary.InstallationMarked), boundariesOfAWholeStart())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A8: First Upload Matching Open", businessRules = ["BR-009"], requirements = ["NFR-005"])
    @DisplayName("E-12: a start ended at any boundary, for a new installation, a restored backup, a last good copy or Start Over, is finished by the next start, which opens a First Upload Matching of the same cause and never looks like a normal start")
    fun aStartEndedAtAnyBoundaryIsFinishedByTheNext() {
        Cause.entries.forEach { cause ->
            plant(cause)
            val boundaries = boundariesOfAWholeStart()
            boundaries.forEach { at ->
                val mainAfter = plant(cause)
                val ended = runCatching { sequence(boundary = { if (it == at) throw Ended() }).run() }.exceptionOrNull()
                assertTrue(ended is Ended, "$cause at $at: the start did not end there ($ended)")

                val next = sequence().run()

                assertEquals(expectedCause(cause), next.firstUploadMatchingCause, "$cause at $at")
                assertNotEquals(StartKind.Normal, next.kind, "$cause at $at")
                assertEquals(cause == Cause.StartOver, next.startedOver, "$cause at $at")
                assertTrue(files.installationId.exists(), "$cause at $at")
                assertEquals(mainAfter, files.main.takeIf { it.exists() }?.readText(), "$cause at $at")
                if (cause == Cause.LastGoodCopy) {
                    assertEquals(listOf("GARBAGE bytes"), databases.listFiles()!!.filter { it.name.startsWith("slussen.db.unreadable-") }.map { it.readText() }, "$cause at $at")
                }
                sequence().finish()
                // Room creates slussen.db once the start has run; the start after it is normal.
                if (!files.main.exists()) files.main.writeText("created by Room")
                assertEquals(StartKind.Normal, sequence().run().kind, "$cause at $at: after the finished start")
            }
        }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("E-02: a last good copy whose write fails leaves the previous one in place, the start goes on, and the next start removes the leftover temporary file")
    fun aFailedCopyKeepsThePreviousLastGoodCopy() {
        files.main.writeText("first transactions")
        files.installationId.writeText("marker")
        sequence().run()
        assertEquals("first transactions", files.lastGood.readText())
        files.main.writeText("second transactions")
        val failing: (File, File) -> Unit = { from, to ->
            if (to == files.lastGoodTemporary) {
                to.writeText(from.readText().take(3))
                throw IOException("A write failure planted by the test.")
            }
            to.writeText(from.readText())
        }

        val outcome = sequence(copyFile = failing).run()

        assertEquals(StartKind.Normal, outcome.kind)
        assertEquals("first transactions", files.lastGood.readText())
        assertEquals("second transactions", files.main.readText())
        assertFalse(files.lastGoodTemporary.exists(), "the partial copy is deleted at once")
        files.lastGoodTemporary.writeText("sec")
        var leftoverAtTheCopy: Boolean? = null
        sequence(copyFile = { from, to ->
            if (to == files.lastGoodTemporary) leftoverAtTheCopy = to.exists()
            to.writeText(from.readText())
        }).run()
        assertEquals(false, leftoverAtTheCopy)
        assertEquals("second transactions", files.lastGood.readText())
        assertFalse(files.lastGoodTemporary.exists())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("E-01: the last good copy is made at a start and replaced on each later start, and repeated starts leave no temporary file")
    fun theLastGoodCopyIsReplacedOnEachStart() {
        files.installationId.writeText("marker")
        (1..3).forEach { n ->
            files.main.writeText("transactions $n")
            assertEquals(StartKind.Normal, sequence().run().kind)
            assertEquals("transactions $n", files.lastGood.readText())
            assertFalse(files.lastGoodTemporary.exists())
        }
        assertEquals(SlussenDatabases.MAIN_FILE, files.main.name)
    }
}
