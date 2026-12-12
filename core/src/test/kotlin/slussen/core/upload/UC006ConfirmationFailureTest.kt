package slussen.core.upload

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.pluginapi.testfixtures.UseCase

/**
 * ADR-002 §8 step 4 (C7 review, finding 3): the confirmation runs in the process's scope, which outlives the screen. What
 * it throws, an `Error` such as unreadable stored data above all, is thrown from that scope too, so that it reaches the
 * process's handler whether or not the screen that confirmed still waits; it is never kept unseen for a caller that left.
 */
class UC006ConfirmationFailureTest : UploadWritingFixture() {
    /** Stands for unreadable stored data, an `Error` that no catch of a failure to store answers. */
    private class Unreadable : Error("stored data found unreadable while writing")

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("BR-019: an Error while writing reaches the process's scope also when the screen that confirmed has left")
    fun anErrorReachesTheProcessWhenTheCallerLeft() {
        val escaped = runCatching {
            runTest {
                serve()
                grocer()
                val plan = preparedNow().plan
                val caller = launch { runCatching { confirm(plan.id) } }
                slice.uploadStore.interrupt = { point ->
                    if (point == "recordOutcomes:after") {
                        caller.cancel()
                        throw Unreadable()
                    }
                }
                caller.join()
            }
        }.exceptionOrNull()

        assertTrue(escaped is Unreadable || escaped?.suppressed.orEmpty().any { it is Unreadable } || escaped?.cause is Unreadable, "$escaped")
    }
}
