package slussen.core.firstupload

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.NumberSetting
import slussen.pluginapi.testfixtures.UseCase
import java.time.Duration

/**
 * A longer read period after a confirmed First Upload Matching (UC-010 step 5, UC-008 BR-009, S-B-104): the change opens
 * a First Upload Matching of the cause Read Period Lengthened with every stored cursor removed, as a start that opens one
 * does, so that the next read of every Budget is a first read over the longer period; Uploads wait for its confirmation
 * and its notice is plain information. A shorter period opens none. Invented data only (C-005).
 */
@DisplayName("UC-010: Adjust Settings, a longer read period opens a First Upload Matching")
class UC010ReadPeriodLengthenedTest : FirstUploadMatchingFixture() {
    /** Household read and its First Upload Matching of a new installation confirmed. */
    private suspend fun confirmed() {
        ready(served = setOf("budget-household"))
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.NewInstallation, now)
        toConfirm()
        assertInstanceOf(ConfirmOutcome.Confirmed::class.java, start.confirm())
        assertFalse(slice.firstUploadMatching.uploadsWait())
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Step 5, S-B-104: a longer read period after the confirmation opens a First Upload Matching of the cause Read Period Lengthened, removes every stored cursor so that the next read is a first read over the longer period, and Uploads wait for its confirmation")
    fun aLongerReadPeriodOpensAFirstUploadMatching() = runTest {
        confirmed()
        slice.clock.advance(Duration.ofMinutes(3))

        slice.generalSettings.change(NumberSetting.FileUploadWindow, 150)

        val open = slice.firstUploadMatchingStore.openChecks().single()
        assertEquals(FirstUploadMatchingCause.ReadPeriodLengthened, open.cause)
        assertEquals(slice.clock.instant(), open.openedAt)
        assertTrue(slice.copyStore.cursors.isEmpty(), "every stored cursor removed, as at a start that opens one")
        assertTrue(slice.firstUploadMatching.uploadsWait())
        val notice = slice.firstUploadMatching.notice()!!
        assertEquals(listOf(FirstUploadMatchingCause.ReadPeriodLengthened), notice.causes)
        assertEquals(FirstUploadMatchingTone.Information, notice.tone)

        toConfirm()
        assertNull(readsOf("budget-household").last().since, "a first read over the longer period")
        assertInstanceOf(ConfirmOutcome.Confirmed::class.java, start.confirm())
        assertFalse(slice.firstUploadMatching.uploadsWait())
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-006", "BR-012"])
    @DisplayName("BR-012 (S-B-113, proposed): a raised Matching Date Window after the confirmation lengthens the read period too, so it opens a First Upload Matching of the cause Read Period Lengthened and Uploads wait, as a longer file upload window does")
    fun aRaisedMatchingDateWindowOpensAFirstUploadMatching() = runTest {
        confirmed()
        val declared = slice.plugins.budgetApp.profile.matchingDateWindowDays

        slice.generalSettings.change(NumberSetting.MatchingDateWindow, declared + 4)

        assertEquals(FirstUploadMatchingCause.ReadPeriodLengthened, slice.firstUploadMatchingStore.openChecks().single().cause)
        assertTrue(slice.copyStore.cursors.isEmpty())
        assertTrue(slice.firstUploadMatching.uploadsWait())
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-006", "BR-012"])
    @DisplayName("BR-012, UC-003 BR-016 (S-B-116 amended, proposed): after the confirmation, a start under a later build whose part declares a larger Matching Date Window opens a First Upload Matching of the cause Read Period Lengthened with every cursor removed, as the Operator's raise does")
    fun aLargerDeclaredWindowAtAStartOpensAFirstUploadMatching() = runTest {
        confirmed()
        val declared = slice.plugins.budgetApp.profile.matchingDateWindowDays

        slussen.core.plugin.PluginRegistration(slice.registry, slice.clock).register(
            slussen.testing.FakeBudgetApp(profile = slussen.testing.FakeBudgetApp.PROFILE.copy(matchingDateWindowDays = declared + 4)),
            listOf(slice.feeds, slice.openBanking, slice.wren),
            listOf(slice.fileFormat),
        )

        assertEquals(FirstUploadMatchingCause.ReadPeriodLengthened, slice.firstUploadMatchingStore.openChecks().single().cause)
        assertEquals(slice.clock.instant(), slice.firstUploadMatchingStore.openChecks().single().openedAt)
        assertTrue(slice.copyStore.cursors.isEmpty())
        assertTrue(slice.firstUploadMatching.uploadsWait())
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Step 5, S-B-104: a shorter read period opens no First Upload Matching and removes no cursor")
    fun aShorterReadPeriodOpensNone() = runTest {
        confirmed()

        slice.generalSettings.change(NumberSetting.FileUploadWindow, 30)

        assertTrue(slice.firstUploadMatchingStore.openChecks().isEmpty())
        assertFalse(slice.copyStore.cursors.isEmpty())
        assertFalse(slice.firstUploadMatching.uploadsWait())
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Step 5, S-B-104: while a First Upload Matching is open, a longer read period opens no second one; it owes the read and undoes the Comparison")
    fun whileOneIsOpenNoSecondOpens() = runTest {
        ready(served = setOf("budget-household"))
        checking()
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.RestoredBackup, now)
        toConfirm()

        slice.generalSettings.change(NumberSetting.FileUploadWindow, 150)

        assertEquals(listOf(FirstUploadMatchingCause.RestoredBackup), slice.firstUploadMatchingStore.openChecks().map { it.cause })
        assertNull(slice.firstUploadMatchingStore.checks.single().comparedAt)
        assertTrue(slice.copyStore.periodReadOwed(budget("Household").id))
    }
}
