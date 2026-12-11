package slussen.persistence.start

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.FirstUploadMatchingCause
import slussen.persistence.SlussenStorage
import slussen.pluginapi.testfixtures.UseCase

/**
 * The start check of ADR-002 §8 step 1 knows the cause Read Period Lengthened (S-B-104): a `recovery_check` row a longer
 * read period opened is readable at the next start, never taken as damage that starts from the last good copy. The
 * check on SQLite itself runs on a device in `UC010ReadPeriodLengthenedPersistenceIT`.
 */
@DisplayName("UC-010: Adjust Settings, the cause Read Period Lengthened at the start check")
class UC010ReadPeriodLengthenedStartCheckTest {
    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Step 5, S-B-104, ADR-002 §8 step 1: the logical check at every start allows the cause Read Period Lengthened in recovery_check")
    fun theStartCheckAllowsTheCause() {
        val causes = SlussenStorage.MAIN_VALUES.single { it.table == "recovery_check" && it.column == "cause" }.allowed
        assertTrue(FirstUploadMatchingCause.ReadPeriodLengthened.text in causes)
    }
}
