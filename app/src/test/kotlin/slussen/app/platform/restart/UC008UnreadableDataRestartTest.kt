package slussen.app.platform.restart

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import slussen.core.port.StoredPart
import slussen.persistence.UnreadableStoredData
import slussen.persistence.start.AfterRecord
import slussen.pluginapi.testfixtures.UseCase

/**
 * ADR-002 §8 step 4 (W4-05, S-B-109, S-B-110): stored data found unreadable while Slussen runs reaches one handler of the
 * process, which records it for the next start and ends the process as the record says: for `slussen.db` at once,
 * opened again only in the foreground after a first record that succeeded; for `device.db` or `journal.db` once no
 * Upload is being written. Anything else not caught goes on to the handler it replaced.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@DisplayName("UC-008: Check Import Status, stored data found unreadable while Slussen runs")
class UC008UnreadableDataRestartTest {
    private val events = mutableListOf<String>()
    private val main = StoredPart.TransactionsDecisionsAndSettings
    private val device = StoredPart.CredentialsConsentsAndOfferedBankAccounts
    private val journal = StoredPart.DecisionJournal
    private val waiting = TestScope(StandardTestDispatcher())

    /** Released by the test when the Upload being written ends. */
    private val uploadEnded = CompletableDeferred<Unit>()

    private class Exited : RuntimeException("the process ended")

    private fun restart(foreground: Boolean, after: AfterRecord = AfterRecord.EndAndReopen, recordFails: Boolean = false, reopenFails: Boolean = false) =
        UnreadableDataRestart(
            record = { found ->
                events += "recorded ${found.part}"
                if (recordFails) error("the record could not be written")
                if (found.part == main) after else AfterRecord.EndWhenNoUploadIsWritten
            },
            inForeground = { foreground },
            reopen = {
                events += "reopened"
                if (reopenFails) error("the device refused")
            },
            exit = {
                events += "exited"
                throw Exited()
            },
            whenNoUploadIsWritten = { end ->
                uploadEnded.await()
                end()
            },
            waiting = waiting,
        )

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4): slussen.db found unreadable in the foreground is recorded, the app asks to be opened again, and the process ends")
    fun inTheForegroundRecordsReopensAndEnds() {
        assertThrows<Exited> { restart(foreground = true).handle(UnreadableStoredData(main)) }

        assertEquals(listOf("recorded $main", "reopened", "exited"), events)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4): in the background, as in a Scheduled Fetch's process, it is recorded and the process ends without opening anything")
    fun inTheBackgroundRecordsAndEnds() {
        assertThrows<Exited> { restart(foreground = false).handle(UnreadableStoredData(main)) }

        assertEquals(listOf("recorded $main", "exited"), events)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("S-B-109: the process ends in every case; when the record fails, or a second record came with no normal start between, the app is not opened again, so it never loops")
    fun noReopeningWithoutAFirstRecord() {
        assertThrows<Exited> { restart(foreground = true, recordFails = true).handle(UnreadableStoredData(main)) }
        assertEquals(listOf("recorded $main", "exited"), events)
        events.clear()

        assertThrows<Exited> { restart(foreground = true, after = AfterRecord.EndOnly).handle(UnreadableStoredData(main)) }
        assertEquals(listOf("recorded $main", "exited"), events)
        events.clear()

        assertThrows<Exited> { restart(foreground = true, reopenFails = true).handle(UnreadableStoredData(main)) }
        assertEquals(listOf("recorded $main", "reopened", "exited"), events)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("S-B-110: device.db or journal.db found unreadable while an Upload is written is recorded at once, and the process ends only once the Upload ended, once however often it is found")
    fun deviceOrJournalWaitsForTheUpload() {
        val handler = restart(foreground = true)

        handler.handle(UnreadableStoredData(device))
        handler.handle(UnreadableStoredData(journal))
        waiting.advanceUntilIdle()
        assertEquals(listOf("recorded $device", "recorded $journal"), events)

        uploadEnded.complete(Unit)
        runCatching { waiting.advanceUntilIdle() }

        assertEquals(listOf("recorded $device", "recorded $journal", "exited"), events)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("S-B-110: a record of device.db that fails still ends the process once no Upload is being written, and never opens the app")
    fun aFailedRecordOfDeviceStillWaits() {
        restart(foreground = true, recordFails = true).handle(UnreadableStoredData(device))
        waiting.advanceUntilIdle()
        assertEquals(listOf("recorded $device"), events)

        uploadEnded.complete(Unit)
        runCatching { waiting.advanceUntilIdle() }

        assertEquals(listOf("recorded $device", "exited"), events)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4): the handler of what no code caught finds unreadable data also as the cause of another failure, and passes everything else to the handler it replaced")
    fun theUncaughtHandlerFindsItAndPassesTheRestOn() {
        val passedOn = mutableListOf<Throwable>()
        val handler = restart(foreground = false).handler { _, failure -> passedOn += failure }
        val other = IllegalStateException("something else")

        handler.uncaughtException(Thread.currentThread(), other)
        assertSame(other, passedOn.single())
        assertEquals(emptyList<String>(), events)

        assertThrows<Exited> { handler.uncaughtException(Thread.currentThread(), RuntimeException("wrapped", UnreadableStoredData(main))) }
        assertEquals(listOf("recorded $main", "exited"), events)
        assertEquals(1, passedOn.size)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4, E-03): install sets the handler for every thread, in front of the one set before, which still gets everything else")
    fun installSetsTheHandlerForEveryThread() {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        val passedOn = mutableListOf<Throwable>()
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> passedOn += failure }
        try {
            restart(foreground = false).install()
            val installed = Thread.getDefaultUncaughtExceptionHandler()

            assertThrows<Exited> { installed.uncaughtException(Thread.currentThread(), UnreadableStoredData(main)) }
            installed.uncaughtException(Thread.currentThread(), IllegalStateException("something else"))

            assertEquals(listOf("recorded $main", "exited"), events)
            assertTrue(passedOn.single() is IllegalStateException)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4, E-03): work whose failures a library catches, as the Fetch Schedule's worker's, hands unreadable data to the handler and still fails; other failures pass unhandled")
    fun theWorkerHandsItOver() = runBlocking {
        val handler = restart(foreground = false)

        assertThrows<Exited> { handler.watching<Unit> { throw UnreadableStoredData(main) } }
        assertEquals(listOf("recorded $main", "exited"), events)
        events.clear()

        val other = runCatching { handler.watching<Unit> { error("the network failed") } }.exceptionOrNull()
        assertTrue(other is IllegalStateException, "$other")
        assertEquals(emptyList<String>(), events)
        assertEquals("answered", handler.watching { "answered" })
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4): what is looked for is unreadable stored data alone, in the failure or its causes")
    fun foundInTheCauses() {
        val found = UnreadableStoredData(main)
        val restart = restart(foreground = false)

        assertSame(found, restart.foundIn(IllegalStateException("outer", RuntimeException("inner", found))))
        assertNull(restart.foundIn(IllegalStateException("outer", RuntimeException("inner"))))
    }
}
