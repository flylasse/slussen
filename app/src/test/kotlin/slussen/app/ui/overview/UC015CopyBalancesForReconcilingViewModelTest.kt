package slussen.app.ui.overview

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import slussen.app.ui.MainDispatcherExtension
import slussen.app.ui.UiFixture
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.EveryStatusScenario

@ExtendWith(MainDispatcherExtension::class)
@DisplayName("UC-015: Copy Balances for Reconciling, the action on the Overview")
class UC015CopyBalancesForReconcilingViewModelTest {
    private val fixture = UiFixture()
    private val scenario = EveryStatusScenario(fixture.slice)

    private fun overview() = OverviewViewModel(fixture.services).also { it.load() }

    @Test
    @UseCase(id = "UC-015", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-002", "BR-004"])
    @DisplayName("Steps 1-3, BR-002, BR-004: one tap copies every mapped Bank Account as text and says how many, contacting neither a Data Provider nor the Budget App; before the tap nothing is copied, and the next opening puts the answer away")
    fun oneTapCopiesEveryBalance() {
        runBlocking { scenario.compareEveryStatus() }
        val screen = overview()
        val reads = fixture.slice.budgetApp.reader.changeReads.size
        assertNull(fixture.clipboard)

        screen.copyBalances()

        val lines = fixture.clipboard!!.lines()
        assertEquals("Slussen balances, copied 2026-10-15 14:10", lines.first())
        assertEquals(3, lines.count { it.endsWith("no balance from the bank") }, fixture.clipboard)
        assertEquals(CopiedUi("Balances copied: 3 Bank Accounts · 3 not known or outdated", done = true), screen.state.value!!.copied)
        assertEquals(0, fixture.slice.feeds.fetches)
        assertEquals(reads, fixture.slice.budgetApp.reader.changeReads.size)

        screen.load()
        assertNull(screen.state.value!!.copied)
    }

    @Test
    @UseCase(id = "UC-015", scenario = "A4: Text Cannot Be Copied")
    @DisplayName("A4: a device that does not take the text is answered with that nothing was copied and that the Operator can try again")
    fun aDeviceThatDoesNotTakeTheText() {
        runBlocking { scenario.compareEveryStatus() }
        fixture.clipboardTakes = false
        val screen = overview()

        screen.copyBalances()

        assertNull(fixture.clipboard)
        val copied = screen.state.value!!.copied!!
        assertFalse(copied.done)
        assertTrue(copied.text.endsWith("try again"), copied.text)
    }
}
