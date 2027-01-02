package slussen.app.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import de.mannodermaus.junit5.compose.createComposeExtension
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import slussen.app.ui.bankaccount.BankAccountScreen
import slussen.app.ui.bankaccount.BankAccountViewModel
import slussen.app.ui.bankaccount.reviewActionsOf
import slussen.app.ui.theme.SlussenTheme
import slussen.core.port.TransactionStatus
import slussen.core.status.TransactionKey
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.EveryStatusScenario

@OptIn(ExperimentalTestApi::class)
@DisplayName("UC-004: Review Doubtful Transactions, the Review Decision sheet on a device")
class UC004ReviewDoubtfulTransactionsScreenIT {
    @JvmField
    @RegisterExtension
    val compose = createComposeExtension()

    @Test
    @UseCase(id = "UC-004", scenario = "A1: Import Anyway", businessRules = ["BR-001", "BR-006", "BR-010"], requirements = ["NFR-024"])
    @DisplayName("Steps 1-9, A1, BR-010 (review-decision.html#possible-import, #decided): a tap on a doubtful line opens its choices over the list; one tap on Import Anyway stores it, closes the overlay, and the list stands where it was with the new status")
    fun importAnywayOverTheList() = compose.use {
        val fixture = ScreenFixture()
        val scenario = EveryStatusScenario(fixture.slice)
        runBlocking { scenario.compareEveryStatus() }
        val screen = BankAccountViewModel(fixture.services, scenario.bankAccount("Kestrel Checking"))
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            screen.load()
        }
        setContent {
            SlussenTheme {
                BankAccountScreen(
                    screen.state.collectAsState().value, onBack = {}, onOpen = screen::open, onStatuses = screen::openStatuses,
                    onClose = screen::close, review = reviewActionsOf(screen),
                )
            }
        }

        onNode(hasScrollAction()).performScrollToNode(hasText("Possible Import By Other Path"))
        val line = onNode(hasText("Possible Import By Other Path") and hasClickAction())
        val before = line.fetchSemanticsNode().positionInRoot
        line.performClick()
        waitUntil(5_000) { onAllNodesWithText("Import Anyway").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Already Present").assertExists()
        onNodeWithText("Defer").assertExists()
        // The list is still there underneath.
        onNodeWithText("Household → Budget Account Checking", substring = true).assertExists()
        onNodeWithText("Import Anyway").performScrollTo().performClick()

        waitUntil(5_000) { onAllNodesWithText("Defer").fetchSemanticsNodes().isEmpty() }
        onNodeWithText("Review Decision stored: Import Anyway · Transaction Status now New").assertExists()
        // NFR-024: the line is where it was, with its new status.
        val after = onNode(hasText(payee(fixture, scenario)) and hasText("New") and hasClickAction()).assertIsDisplayed().fetchSemanticsNode().positionInRoot
        assertEquals(before.y, after.y, 1f)
        assertEquals(TransactionStatus.New, fixture.slice.importStatusStore.bankTransactions.single { it.id == scenario.transaction("possible") }.status)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A3: Exactly One Resembling Transaction", businessRules = ["BR-010"], requirements = ["NFR-024"])
    @DisplayName("A3, BR-010 (#one-resembling): Already Present with the single resembling Import, which it names, is stored with one tap and closes")
    fun alreadyPresentWithOneTap() = compose.use {
        val fixture = ScreenFixture()
        val scenario = EveryStatusScenario(fixture.slice)
        runBlocking { scenario.compareEveryStatus() }
        val screen = BankAccountViewModel(fixture.services, scenario.bankAccount("Kestrel Checking"))
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            screen.load(TransactionKey(unreadable = false, id = scenario.transaction("possible")))
        }
        setContent {
            SlussenTheme {
                BankAccountScreen(
                    screen.state.collectAsState().value, onBack = {}, onOpen = screen::open, onStatuses = screen::openStatuses,
                    onClose = screen::close, review = reviewActionsOf(screen),
                )
            }
        }

        onNodeWithText("The same as Riverside Apoth.", substring = true).assertExists()
        onNodeWithText("Already Present").performScrollTo().performClick()

        waitUntil(5_000) { onAllNodesWithText("Defer").fetchSemanticsNodes().isEmpty() }
        assertEquals(TransactionStatus.AlreadyInBudgetApp, fixture.slice.importStatusStore.bankTransactions.single { it.id == scenario.transaction("possible") }.status)
    }

    private fun payee(fixture: ScreenFixture, scenario: EveryStatusScenario): String =
        fixture.slice.importStatusStore.bankTransactions.single { it.id == scenario.transaction("possible") }.payee!!
}
