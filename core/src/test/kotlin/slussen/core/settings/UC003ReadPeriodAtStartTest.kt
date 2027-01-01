package slussen.core.settings

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.plugin.PluginRegistration
import slussen.core.port.NumberSetting
import slussen.core.upload.Preparation
import slussen.core.upload.PreparationRefusal
import slussen.core.upload.UploadScope
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.FakeBudgetApp

/**
 * The read period at a start (UC-003 BR-016, UC-010 BR-012; S-B-113, S-B-116 amended, proposed): each read of the read
 * period stores how far back it reached, and a start, in O-11's step, makes every Budget whose stored read reaches back
 * less than the read period now asks for, or is not known to, owe the read of its read period before any Upload Plan.
 * A later build's part that declares a larger Matching Date Window lengthens the read period as the Operator's raise
 * does. The same stores throughout, as a phone keeps them across an update; a test double declares the other value.
 * Every name, amount and identifier is invented (C-005).
 */
@DisplayName("UC-003: Compare With the Budget App, the read period checked at a start")
class UC003ReadPeriodAtStartTest {
    private val fixture = StoredStatusesFixture()
    private val slice = fixture.slice
    private val declared = slice.plugins.budgetApp.profile.matchingDateWindowDays

    /** The start of the next build on the same stores, with a Budget App part declaring [window] days (O-11). */
    private suspend fun startWith(window: Int) {
        PluginRegistration(slice.registry, slice.clock).register(
            FakeBudgetApp(profile = FakeBudgetApp.PROFILE.copy(matchingDateWindowDays = window)),
            listOf(slice.feeds, slice.openBanking, slice.wren),
            listOf(slice.fileFormat),
        )
    }

    private suspend fun owed(name: String): Boolean = slice.copyStore.periodReadOwed(fixture.budgetId(name))

    private suspend fun prepareHousehold(): Preparation = slice.uploads.prepare(UploadScope.WholeBudget(fixture.budgetId("Household")))

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016"])
    @DisplayName("BR-016: a first read stores how far back it reached, the read period and the declared window; a start under a part declaring a larger window makes every Budget read before owe the read of its read period, and no Upload Plan is prepared before it")
    fun aLargerDeclaredWindowOwesTheRead() = runTest {
        fixture.readOnce()
        assertEquals(setOf(60 + declared), slice.copyStore.readPeriods.values.toSet())
        val version = slice.stateVersion.value

        startWith(declared + 4)

        assertTrue(owed("Household"))
        assertTrue(owed("Care Fund"))
        assertTrue(slice.stateVersion.value > version)
        assertEquals(Preparation.Refused(PreparationRefusal.PeriodReadOwed), prepareHousehold())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016"])
    @DisplayName("BR-016: a start under the same read period owes no read, and a read of the changes alone keeps how far back the last read of the read period reached")
    fun theSameReadPeriodOwesNothing() = runTest {
        fixture.readOnce()
        fixture.compare()
        val version = slice.stateVersion.value

        startWith(declared)

        assertFalse(owed("Household"))
        assertFalse(owed("Care Fund"))
        assertEquals(version, slice.stateVersion.value)
        assertEquals(setOf(60 + declared), slice.copyStore.readPeriods.values.toSet())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016"])
    @DisplayName("BR-016, S-B-116: a stored read not known to reach back the read period, as every one a Migration from version 7 leaves, owes the read at the start that follows, under the same part too: the reading that never reads too little")
    fun aReadWithNoStoredPeriodOwesTheRead() = runTest {
        fixture.readOnce()
        slice.copyStore.readPeriods.clear()

        startWith(declared)

        assertTrue(owed("Household"))
        assertTrue(owed("Care Fund"))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016"])
    @DisplayName("BR-016: the read of the period owed at the start stores the longer period, after which a start under it owes nothing; a later lower Operator value does not make the stored read short")
    fun theOwedReadStoresTheLongerPeriod() = runTest {
        fixture.readOnce()
        assertTrue(slice.generalSettings.change(NumberSetting.FileUploadWindow, 90) is SettingOutcome.Stored)
        fixture.compare()
        assertEquals(setOf(90 + declared), slice.copyStore.readPeriods.values.toSet())
        assertTrue(slice.generalSettings.change(NumberSetting.FileUploadWindow, 60) is SettingOutcome.Stored)

        startWith(declared)

        assertFalse(owed("Household"))
    }
}
