package slussen.core.upload

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.operation.OperationCoordinator
import slussen.core.port.CoordinatorMode
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.InMemoryCoordinatorStore

/**
 * ADR-002 §8 step 4 (S-B-110): after damage to `device.db` or `journal.db` found while running, the process is ended
 * only once no Upload is being written. The end waits for the coordinator's lane, which an Upload holds from the commit
 * of O-7 to O-9, and holds it, so that no Upload starts before the process ends.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UC008EndAfterTheUploadTest {
    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("S-B-110: the end waits while an Upload is written, runs once it ended, and holds the lane so that no Upload starts meanwhile")
    fun theEndWaitsForTheUpload() = runTest {
        val store = InMemoryCoordinatorStore(mode = CoordinatorMode.PlanOpen).apply { uploadPlanId = 7 }
        val coordinator = OperationCoordinator(store)
        val events = mutableListOf<String>()
        val written = CompletableDeferred<Unit>()
        val ending = CompletableDeferred<Unit>()
        coordinator.runAtStart { }

        launch {
            coordinator.runOnPlan(7) {
                events += "writing"
                written.await()
                events += "written"
            }
        }
        runCurrent()
        launch { coordinator.whenNoUploadIsWritten { events += "ended"; ending.await() } }
        runCurrent()
        assertEquals(listOf("writing"), events)

        written.complete(Unit)
        runCurrent()
        assertEquals(listOf("writing", "written", "ended"), events)
        launch { coordinator.runOnPlan(7) { events += "another Upload" } }
        runCurrent()
        assertEquals(listOf("writing", "written", "ended"), events)
        ending.complete(Unit)
    }
}
