package slussen.app.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import de.mannodermaus.junit5.compose.createComposeExtension
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import slussen.app.ui.budget.BudgetScreen
import slussen.app.ui.budget.BudgetViewModel
import slussen.app.ui.theme.SlussenTheme
import slussen.app.ui.transfers.TransfersScreen
import slussen.app.ui.transfers.TransfersTexts
import slussen.app.ui.transfers.TransfersViewModel
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.EveryStatusScenario

@OptIn(ExperimentalTestApi::class)
@DisplayName("UC-005: Review Transfers, the screen and a Transfer Decision on a device")
class UC005ReviewTransfersScreenIT {
    @JvmField
    @RegisterExtension
    val compose = createComposeExtension()

    @Test
    @UseCase(id = "UC-005", scenario = "Main Success Scenario", businessRules = ["BR-017"])
    @DisplayName("Step 1, BR-017 (budget.html → transfers.html#list, #selected): the Budget tab's quiet link opens the Transfers; each Transfer shows its two Budget Accounts, sides and state, and a tap opens one over the list, which system back and Close each close again")
    fun listAndASelectedTransfer() = compose.use {
        val fixture = ScreenFixture()
        val scenario = EveryStatusScenario(fixture.slice)
        kotlinx.coroutines.runBlocking { scenario.compareEveryStatus(withLonelyTransfer = true) }
        val household = kotlinx.coroutines.runBlocking { fixture.slice.connectionStore.budgets().single { it.name == "Household" }.id }
        val budget = BudgetViewModel(fixture.services, household)
        val transfers = TransfersViewModel(fixture.services, household)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            budget.load()
            transfers.load()
        }
        var onTransfers by mutableStateOf(false)
        setContent {
            SlussenTheme {
                if (!onTransfers) {
                    budget.state.collectAsState().value?.let {
                        BudgetScreen(it, onRemedy = {}, onStartFirstUploadMatching = {}, onTransfers = { onTransfers = true })
                    }
                } else {
                    TransfersScreen(transfers.state.collectAsState().value, onBack = {}, onOpen = transfers::open, onClose = transfers::close)
                }
            }
        }

        onNodeWithText("including Guessed Transfers: 2").assertExists()
        onNode(hasScrollAction()).performScrollToNode(hasText(TransfersTexts.OPEN_TRANSFERS))
        onNodeWithText(TransfersTexts.OPEN_TRANSFERS).performClick()
        onNodeWithText("Transfers in Household: 4 · of them Guessed Transfers: 2").assertExists()
        onNodeWithText(TransfersTexts.DECISIONS_NOTE).assertExists()
        onNodeWithText("Checking? → Rewards Card").assertExists()
        onNodeWithText("Kestrel Checking −410.00 · 10-12 · arrived").assertExists()
        onNode(hasScrollAction()).performScrollToNode(hasText("Kestrel Reserve +500.00 · 10-11 · arrived"))
        onNodeWithText("both sides arrived · eligible, through the Kestrel Checking side").assertExists()
        onNode(hasScrollAction()).performScrollToNode(hasText("Checking −120.00 · expected by 2026-10-19 · a later Fetch may bring it"))
        onNodeWithText("Checking −120.00 · expected by 2026-10-19 · a later Fetch may bring it").assertExists()

        onNode(hasScrollAction()).performScrollToNode(hasText("Kestrel Reserve +500.00 · 10-11 · arrived"))
        onNodeWithText("Kestrel Reserve +500.00 · 10-11 · arrived").performClick()
        waitUntil(5_000) { onAllNodesWithText("Bank Transfer · 500.00 USD").fetchSemanticsNodes().isNotEmpty() }
        // NFR-024: the list stays where it was underneath, and after.
        onNodeWithText("Kestrel Reserve +500.00 · 10-11 · arrived").assertExists()
        androidx.test.espresso.Espresso.pressBack()
        waitUntil(5_000) { onAllNodesWithText("Bank Transfer · 500.00 USD").fetchSemanticsNodes().isEmpty() }
        onNodeWithText("Kestrel Reserve +500.00 · 10-11 · arrived").assertIsDisplayed()

        onNode(hasScrollAction()).performScrollToNode(hasText("Checking? → Rewards Card"))
        onNodeWithText("Checking? → Rewards Card").performClick()
        waitUntil(5_000) { onAllNodesWithText("Pinecrest Rewards Card has no Funded By, so its paying side is only proposed.").fetchSemanticsNodes().isNotEmpty() }
        // Close stands below the fold of a Guessed Transfer's details.
        onNodeWithText("Close").performScrollTo().performClick()
        waitUntil(5_000) { onAllNodesWithText("Close").fetchSemanticsNodes().isEmpty() }
    }

    @Test
    @UseCase(id = "UC-005", scenario = "A2: Hold the Transfer Back", businessRules = ["BR-007", "BR-017"], requirements = ["NFR-024"])
    @DisplayName("A2, BR-017 (#selected, #held): a selected Transfer offers its Transfer Decisions with what each does; one tap on Hold back stores it and closes, the list says so, and both Transfer Legs are Held Transfer")
    fun aTransferIsHeldBack() = compose.use {
        val fixture = ScreenFixture()
        val scenario = EveryStatusScenario(fixture.slice)
        kotlinx.coroutines.runBlocking { scenario.compareEveryStatus() }
        val household = kotlinx.coroutines.runBlocking { fixture.slice.connectionStore.budgets().single { it.name == "Household" }.id }
        val transfers = TransfersViewModel(fixture.services, household)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { transfers.load(scenario.transaction("leg-out")) }
        setContent {
            SlussenTheme {
                TransfersScreen(
                    transfers.state.collectAsState().value, onBack = {}, onOpen = transfers::open, onClose = transfers::close,
                    decisions = slussen.app.ui.transfers.transferDecisionActionsOf(transfers, onReviewLeg = {}, onAccountMappings = {}),
                )
            }
        }

        waitUntil(5_000) { onAllNodesWithText("Hold back").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Neither Transfer Leg is in any Upload Plan until you change it.").assertExists()
        onNodeWithText("Hold back").performScrollTo().performClick()

        waitUntil(5_000) { onAllNodesWithText("Hold back").fetchSemanticsNodes().isEmpty() }
        onNodeWithText("Transfer Decision stored: Held").assertExists()
        org.junit.jupiter.api.Assertions.assertEquals(
            slussen.core.port.TransactionStatus.HeldTransfer,
            fixture.slice.importStatusStore.bankTransactions.single { it.id == scenario.transaction("leg-in") }.status,
        )
    }

    @Test
    @UseCase(id = "UC-005", scenario = "A3: Choose Another Budget Account", businessRules = ["BR-016", "BR-017"], requirements = ["NFR-024"])
    @DisplayName("BR-017, NFR-024: a Guessed Transfer opened from the Budget's list of what waits opens over it; choosing a Budget Account stores it with one tap, closes, and the list stays with the line decided in its place")
    fun aGuessedTransferIsDecidedOverTheWaitingList() = compose.use {
        val fixture = ScreenFixture()
        val scenario = EveryStatusScenario(fixture.slice)
        kotlinx.coroutines.runBlocking { scenario.compareEveryStatus() }
        val household = kotlinx.coroutines.runBlocking { fixture.slice.connectionStore.budgets().single { it.name == "Household" }.id }
        val list = slussen.app.ui.decisions.DecisionsViewModel(fixture.services, household)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { list.load() }
        var opened by mutableStateOf<slussen.app.ui.decisions.OpenDecision?>(null)
        var answer by mutableStateOf<String?>(null)
        setContent {
            SlussenTheme {
                slussen.app.ui.decisions.DecisionsScreen(list.state.collectAsState().value, onBack = {}) {
                    opened = slussen.app.ui.decisions.OpenDecision.OfTransfer(it.line.key.id, household)
                }
                opened?.let { open ->
                    slussen.app.ui.decisions.DecisionOverlay(open, fixture.services, onInstead = { opened = it }, onDone = { opened = null; answer = it }, onAccountMappings = {})
                }
            }
        }

        onNode(hasScrollAction()).performScrollToNode(hasText("Pinecrest Rewards Card · Card Payment; its paying side is not known", substring = true))
        onNodeWithText("Pinecrest Rewards Card · Card Payment; its paying side is not known", substring = true).performClick()
        waitUntil(5_000) { onAllNodesWithText("Choose the paying Budget Account…").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Choose the paying Budget Account…").performScrollTo().performClick()
        // BR-016: the toggle is set as Slussen proposes; off, the choice is for this Transfer only.
        onNodeWithText("Keep the one you choose as the Funded By of Pinecrest Rewards Card").performScrollTo().performClick()
        onNodeWithText("Reserve Savings").performScrollTo().performClick()

        waitUntil(5_000) { opened == null }
        org.junit.jupiter.api.Assertions.assertTrue(answer!!.startsWith("Transfer Decision stored: Budget Account Chosen"), answer)
        // NFR-024: the list still stands where it was scrolled to, with the line in its place; its count is at its top.
        onNodeWithText("Lonely Transfer from Reserve Savings", substring = true).assertIsDisplayed()
        onNode(hasScrollAction()).performScrollToNode(hasText("Household · 7"))
    }
}
