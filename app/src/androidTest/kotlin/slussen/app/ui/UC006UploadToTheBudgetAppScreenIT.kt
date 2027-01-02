package slussen.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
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
 * one Confirm Upload Plan beside Cancel, the writing without Back, the outcome in words that are true, and the entry on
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

    private fun awaiting(confirm: UploadButtonUi = UploadButtonUi(UploadTexts.CONFIRM, enabled = true)) = UploadUi(
        1, "Household",
        UploadStage.Awaiting(plan(), confirm, UploadButtonUi(UploadTexts.CANCEL, enabled = true), null),
    )

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002"])
    @DisplayName("Steps 3-4 (#awaiting): the plan shows money first with its expiry; one Confirm Upload Plan beside Cancel confirms it, with no second control")
    fun oneConfirmBesideCancel() = compose.use {
        var confirmed = 0
        var cancelled = 0
        setContent { SlussenTheme { UploadScreen(awaiting(), UploadActions(onConfirm = { confirmed++ }, onCancel = { cancelled++ })) } }

        onNodeWithText("Out −42.50").assertExists()
        onNodeWithText("Expiry 14:10", substring = true).assertExists()
        onNodeWithText(UploadTexts.CANCEL).assertIsEnabled()
        onNodeWithText(UploadTexts.CONFIRM).performClick()
        assertEquals(1, confirmed)
        assertEquals(0, cancelled)
        onNodeWithText("Write 1 transaction", substring = true).assertDoesNotExist()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("Step 4: a Confirm that is not pressable, as after a refusal at the expiry, calls nothing")
    fun aConfirmNotPressableCallsNothing() = compose.use {
        var confirmed = 0
        setContent { SlussenTheme { UploadScreen(awaiting(UploadButtonUi(UploadTexts.CONFIRM, enabled = false)), UploadActions(onConfirm = { confirmed++ })) } }

        onNodeWithText(UploadTexts.CONFIRM).assertIsNotEnabled()
        onNodeWithText(UploadTexts.CONFIRM).performClick()
        assertEquals(0, confirmed)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("Steps 5-12 (#writing): while it writes the screen says leaving changes nothing, and offers no Back")
    fun theWritingCannotBeCancelledByLeaving() = compose.use {
        setContent {
            SlussenTheme { UploadScreen(UploadUi(1, "Household", UploadStage.Writing(UploadTexts.writingSteps(app, 1, 0), UploadTexts.WRITING_NOTE)), UploadActions()) }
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
            counterparts = null, notes = listOf(UploadTexts.unknown(app, 1, refuses = true)), actions = emptyList(), readBack = false,
        )
        setContent { SlussenTheme { UploadScreen(UploadUi(1, "Household", UploadStage.Outcome(outcome)), UploadActions()) } }

        onNodeWithText("Outcome Unknown 1").assertExists()
        onNodeWithText(UploadTexts.unknown(app, 1, refuses = true)).assertExists()
        onNodeWithText("Written", substring = true).assertDoesNotExist()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A15: Budget App Cannot Be Read Before the Plan")
    @DisplayName("A15 (#read-failed): no Upload Plan, nothing written, and Try again asks again")
    fun aFailedReadOffersTryAgain() = compose.use {
        var asked: UploadAction? = null
        val noPlan = UploadStage.NoPlan("No Upload Plan · $app could not be read", "Statuses as of 14:02. Nothing was written.", listOf(UploadAction.TryAgain))
        setContent { SlussenTheme { UploadScreen(UploadUi(1, "Household", noPlan), UploadActions(onAction = { asked = it })) } }

        onNodeWithText("Statuses as of 14:02. Nothing was written.").assertExists()
        onNodeWithText("Try again").performClick()
        assertEquals(UploadAction.TryAgain, asked)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("Step 1 (budget.html, #leave): the Budget tab leads to the plan, says when a plan left was discarded, and shows no line of the version without Uploads")
    fun theBudgetTabLeadsToThePlan() = compose.use {
        var opened: UploadEntryUi? = null
        val entry = UploadEntryUi("Upload 1…", 1, "Household")
        val ui = BudgetUi(title = "Household", subtitle = "Budget · USD", sources = emptyList(), bankAccounts = emptyList(), upload = entry)
        setContent { SlussenTheme { BudgetScreen(ui, onRemedy = {}, onStartFirstUploadMatching = {}, onUpload = { opened = it }, leftNotice = UploadTexts.DISCARDED) } }

        onNodeWithText(UploadTexts.DISCARDED).assertExists()
        onNodeWithText("in this version", substring = true).assertDoesNotExist()
        onNodeWithText("Upload 1…").performClick()
        assertTrue(opened == entry)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002", "BR-019"], requirements = ["NFR-025"])
    @DisplayName("BR-002, BR-019 (budget.html#in-sync): with nothing to upload the tab has quiet words and no Upload button; an all-confirmed outcome has only its quiet link, and one with a rejected or unknown item a banner instead")
    fun theLastUploadIsQuietOnceAllIsConfirmed() = compose.use {
        var shown by androidx.compose.runtime.mutableStateOf(
            BudgetUi(title = "Household", subtitle = "Budget · USD", sources = emptyList(), bankAccounts = emptyList(), nothingToUpload = UploadTexts.NOTHING_TO_UPLOAD, lastUpload = "Last Upload · 2026-10-14 ›"),
        )
        var opened = 0
        setContent { SlussenTheme { BudgetScreen(shown, onRemedy = {}, onStartFirstUploadMatching = {}, onLastUpload = { opened++ }) } }

        onNodeWithText(UploadTexts.NOTHING_TO_UPLOAD).assertExists()
        onNodeWithText("Waiting for your decision", substring = true).assertDoesNotExist()
        onNodeWithText("Last Upload · 2026-10-14 ›").performClick()
        shown = shown.copy(uploadProblem = "Last Upload · 1 not written ›")
        onNodeWithText("Last Upload · 2026-10-14 ›").assertDoesNotExist()
        onNodeWithText("Last Upload · 1 not written ›").performClick()
        assertEquals(2, opened)
    }
}
