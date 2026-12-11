package slussen.app.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import de.mannodermaus.junit5.compose.createComposeExtension
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import slussen.app.ui.budget.BudgetScreen
import slussen.app.ui.budget.BudgetUi
import slussen.app.ui.theme.SlussenTheme
import slussen.app.ui.upload.OutcomeGroupUi
import slussen.app.ui.upload.OutcomeItemUi
import slussen.app.ui.upload.OutcomeUi
import slussen.app.ui.upload.PlanGroupUi
import slussen.app.ui.upload.PlanLineUi
import slussen.app.ui.upload.PlanUi
import slussen.app.ui.upload.UploadAction
import slussen.app.ui.upload.UploadActions
import slussen.app.ui.upload.UploadButtonUi
import slussen.app.ui.upload.UploadEntryUi
import slussen.app.ui.upload.UploadScreen
import slussen.app.ui.upload.UploadStage
import slussen.app.ui.upload.UploadTexts
import slussen.app.ui.upload.UploadUi
import slussen.pluginapi.testfixtures.UseCase

/**
 * The Upload screens on a device (UC-006; `upload-plan.html`, `upload-outcome.html`): the plan with money first and the
 * confirmation in two distinct controls, the writing without Back, the outcome in words that are true, and the entry on
 * the Budget tab. Invented data only (C-005).
 */
@OptIn(ExperimentalTestApi::class)
@DisplayName("UC-006: Upload to the Budget App, the screens on a device")
class UC006UploadToTheBudgetAppScreenIT {
    @JvmField
    @RegisterExtension
    val compose = createComposeExtension()

    private val app = "Example Budget App"

    private fun plan() = PlanUi(
        planId = 1,
        title = "Household",
        rebuilt = null,
        inflow = "0.00",
        outflow = "−42.50",
        net = "−42.50 USD",
        counts = listOf("1" to "Transactions", "1" to "New", "0" to "Match a Typed Entry"),
        scope = "Household · Checking",
        cleared = "Arrive Cleared",
        counterparts = "Counterparts Cleared: none",
        expiry = "Expiry 14:10",
        groups = listOf(PlanGroupUi("Checking", 1, "−42.50", listOf(PlanLineUi("10-14", "Corner Grocer", null, "−42.50", "New")))),
        counterpartLines = emptyList(),
        waitingTitle = null,
        waiting = emptyList(),
        notes = listOf(UploadTexts.approval(app)),
        footer = "In 0.00 · Out −42.50",
    )

    private fun awaiting(write: UploadButtonUi?) = UploadUi(
        1, null, "Household",
        UploadStage.Awaiting(plan(), UploadButtonUi(UploadTexts.CONFIRM, enabled = write == null), write, UploadButtonUi(UploadTexts.CANCEL, enabled = true), null),
    )

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002"])
    @DisplayName("Steps 3-4 (#awaiting): the plan shows money first with its expiry; Confirm only arms, and the write is a second, distinct control")
    fun confirmingTakesTwoDistinctControls() = compose.use {
        var confirmed = 0
        var written = 0
        setContent { SlussenTheme { UploadScreen(awaiting(write = null), UploadActions(onConfirm = { confirmed++ }, onWrite = { written++ })) } }

        onNodeWithText("Out −42.50").assertExists()
        onNodeWithText("Expiry 14:10", substring = true).assertExists()
        onNodeWithText(UploadTexts.CONFIRM).performClick()
        assertEquals(1, confirmed)
        assertEquals(0, written)
        onNodeWithText("Write 1 transaction", substring = true).assertDoesNotExist()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("Step 4: once armed, Confirm is no longer pressable, the write control and Not now are shown")
    fun anArmedConfirmationShowsTheWrite() = compose.use {
        var written = 0
        setContent {
            SlussenTheme { UploadScreen(awaiting(UploadButtonUi("Write 1 transaction to $app", enabled = true)), UploadActions(onWrite = { written++ })) }
        }

        onNodeWithText(UploadTexts.CONFIRM).assertIsNotEnabled()
        onNodeWithText(UploadTexts.NOT_NOW).assertIsEnabled()
        onNodeWithText("Write 1 transaction to $app").performClick()
        assertEquals(1, written)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("Steps 5-12 (#writing): while it writes the screen says leaving changes nothing, and offers no Back")
    fun theWritingCannotBeCancelledByLeaving() = compose.use {
        setContent {
            SlussenTheme { UploadScreen(UploadUi(1, null, "Household", UploadStage.Writing(UploadTexts.writingSteps(app, 1), UploadTexts.WRITING_NOTE)), UploadActions()) }
        }

        onNodeWithText(UploadTexts.WRITING_NOTE).assertExists()
        onNodeWithText(UploadTexts.CANCEL).assertDoesNotExist()
        onNodeWithText("‹", substring = true).assertDoesNotExist()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-012"])
    @DisplayName("A8 (#outcome-unknown): an unknown send is shown as Outcome Unknown with its note, never as written")
    fun anUnknownOutcomeIsShownAsUnknown() = compose.use {
        val outcome = OutcomeUi(
            title = "Household", subtitle = null, writtenIn = null, writtenOut = null,
            groups = listOf(OutcomeGroupUi("Checking", listOf("Outcome Unknown 1"), listOf(OutcomeItemUi("Corner Grocer", "−42.50", "Outcome Unknown", null)))),
            counterparts = null, notes = listOf(UploadTexts.unknown(app, 1)), actions = emptyList(), readBack = false,
        )
        setContent { SlussenTheme { UploadScreen(UploadUi(1, null, "Household", UploadStage.Outcome(outcome)), UploadActions()) } }

        onNodeWithText("Outcome Unknown 1").assertExists()
        onNodeWithText(UploadTexts.unknown(app, 1)).assertExists()
        onNodeWithText("Written", substring = true).assertDoesNotExist()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A15: Budget App Cannot Be Read Before the Plan")
    @DisplayName("A15 (#read-failed): no Upload Plan, nothing written, and Try again asks again")
    fun aFailedReadOffersTryAgain() = compose.use {
        var asked: UploadAction? = null
        val noPlan = UploadStage.NoPlan("No Upload Plan · $app could not be read", "Statuses as of 14:02. Nothing was written.", listOf(UploadAction.TryAgain))
        setContent { SlussenTheme { UploadScreen(UploadUi(1, null, "Household", noPlan), UploadActions(onAction = { asked = it })) } }

        onNodeWithText("Statuses as of 14:02. Nothing was written.").assertExists()
        onNodeWithText("Try again").performClick()
        assertEquals(UploadAction.TryAgain, asked)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("Step 1 (budget.html, #leave): the Budget tab leads to the plan, says when a plan left was discarded, and shows no line of the version without Uploads")
    fun theBudgetTabLeadsToThePlan() = compose.use {
        var opened: UploadEntryUi? = null
        val entry = UploadEntryUi("Review Upload Plan · Eligible 1", 1, "Household")
        val ui = BudgetUi(title = "Household", subtitle = "Budget · USD · from stored data", counts = "Eligible 1", sources = emptyList(), bankAccounts = emptyList(), upload = entry)
        setContent { SlussenTheme { BudgetScreen(ui, onRemedy = {}, onStartFirstUploadMatching = {}, onUpload = { opened = it }, leftNotice = UploadTexts.DISCARDED) } }

        onNodeWithText(UploadTexts.DISCARDED).assertExists()
        onNodeWithText("in this version", substring = true).assertDoesNotExist()
        onNodeWithText("Review Upload Plan · Eligible 1").performClick()
        assertTrue(opened == entry)
    }
}
