package slussen.app.platform.restart

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import slussen.persistence.UnreadableStoredData
import slussen.pluginapi.testfixtures.UseCase

/**
 * ADR-002 §8 step 4 (W4-05): stored data found unreadable while Slussen runs reaches one handler of the process, which
 * records it for the next start and restarts the process, asking to be opened again only while the app is in the
 * foreground; anything else that is not caught goes on to the handler it replaced.
 */
@DisplayName("UC-008: Check Import Status, stored data found unreadable while Slussen runs")
class UC008UnreadableDataRestartTest {
    private val events = mutableListOf<String>()

    private class Exited : RuntimeException("the process ended")

    private fun restart(foreground: Boolean, recordFails: Boolean = false, reopenFails: Boolean = false) = UnreadableDataRestart(
        record = { found ->
            events += "recorded ${found.part}"
            if (recordFails) error("the record could not be written")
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
    )

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4): unreadable data found while the app is in the foreground is recorded, the app asks to be opened again, and the process ends")
    fun inTheForegroundRecordsReopensAndEnds() {
        assertThrows<Exited> { restart(foreground = true).restart(UnreadableStoredData("slussen.db")) }

        assertEquals(listOf("recorded slussen.db", "reopened", "exited"), events)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4): in the background, as in a Scheduled Fetch's process, it is recorded and the process ends without opening anything")
    fun inTheBackgroundRecordsAndEnds() {
        assertThrows<Exited> { restart(foreground = false).restart(UnreadableStoredData("journal.db")) }

        assertEquals(listOf("recorded journal.db", "exited"), events)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4): the process ends in every case, also when the record or the reopening fails: it never goes on with that data")
    fun theProcessEndsInEveryCase() {
        assertThrows<Exited> { restart(foreground = true, recordFails = true, reopenFails = true).restart(UnreadableStoredData("slussen.db")) }

        assertEquals(listOf("recorded slussen.db", "reopened", "exited"), events)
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

        assertThrows<Exited> { handler.uncaughtException(Thread.currentThread(), RuntimeException("wrapped", UnreadableStoredData("device.db"))) }
        assertEquals(listOf("recorded device.db", "exited"), events)
        assertEquals(1, passedOn.size)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("A1 (ADR-002 §8 step 4): what is looked for is unreadable stored data alone, in the failure or its causes")
    fun foundInTheCauses() {
        val found = UnreadableStoredData("slussen.db")
        val restart = restart(foreground = false)

        assertSame(found, restart.foundIn(IllegalStateException("outer", RuntimeException("inner", found))))
        assertNull(restart.foundIn(IllegalStateException("outer", RuntimeException("inner"))))
    }
}
