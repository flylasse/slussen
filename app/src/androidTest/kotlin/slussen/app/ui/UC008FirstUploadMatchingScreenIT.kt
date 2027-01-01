package slussen.app.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import de.mannodermaus.junit5.compose.createComposeExtension
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import slussen.app.ui.firstupload.FirstUploadMatchingActions
import slussen.app.ui.firstupload.FirstUploadMatchingScreen
import slussen.app.ui.firstupload.FirstUploadMatchingViewModel
import slussen.app.ui.theme.SlussenTheme
import slussen.core.port.FirstUploadMatchingCause
import slussen.pluginapi.testfixtures.UseCase

/**
 * The First Upload Matching screen (UC-008 A9, `first-upload-matching.html`) on a device: the open state with its steps,
 * Compare now, the result of each Budget, the confirmation and the closed state, each answer at its control. Invented
 * data only (C-005).
 */
@OptIn(ExperimentalTestApi::class)
@DisplayName("UC-008: Check Import Status, the First Upload Matching screen on a device")
class UC008FirstUploadMatchingScreenIT {
    @JvmField
    @RegisterExtension
    val compose = createComposeExtension()

    private fun aBankAccountIsAdded(fixture: ScreenFixture) = kotlinx.coroutines.runBlocking {
        val slice = fixture.slice
        slice.enterCredentials()
        val read = slice.connect.readBudgets() as slussen.core.connection.BudgetsRead.Listed
        slice.connect.chooseBudgets(read.budgets, setOf("budget-care"))
        val health = slice.connectionStore.budgets().single { it.served }.budgetAccounts.single().id
        slice.connect.addFromTransactionFiles(
            slice.plugins.fileFormats.single().id, slussen.core.port.BankAccountType.Savings,
            slussen.core.port.BankChoice.Named("Harbor Health Trust"), null, health, "Harbor Health Savings", null, slussen.testing.ExampleData.USD,
        )
        slice.firstUploadMatchingStore.openCheck(FirstUploadMatchingCause.RestoredBackup, slice.clock.instant())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 (first-upload-matching.html): the open screen offers Compare now and the confirmation only after it; Compare now shows the result of each Budget, and Confirm First Upload Matching closes it with Uploads available again")
    fun compareThenConfirm() = compose.use {
        val fixture = ScreenFixture()
        aBankAccountIsAdded(fixture)
        val viewModel = FirstUploadMatchingViewModel(fixture.services)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        var left = false
        setContent {
            SlussenTheme {
                viewModel.state.collectAsState().value?.let {
                    FirstUploadMatchingScreen(it, FirstUploadMatchingActions(viewModel::compare, viewModel::confirm, viewModel::acknowledge, onBack = { left = true }, onBudget = {}))
                }
            }
        }

        onNodeWithText("Restored from a backup").assertExists()
        onNodeWithText("Slussen was restored from a backup.", substring = true).assertExists()
        onNodeWithText("Not done since First Upload Matching started.").assertExists()
        onNodeWithText("Available after step 1.").assertExists()
        onNodeWithText("Confirm First Upload Matching", useUnmergedTree = true).assertExists()

        onNodeWithText("Compare now").assertIsEnabled().performClick()
        waitUntilExactlyOneExists(hasText("I have looked at the result and checked", substring = true))
        onNodeWithText("Care Fund").assertExists()
        // A9 step 3 (review C4 item 5): not enabled until the acknowledgement is ticked.
        onNodeWithText("Confirm First Upload Matching").assertIsNotEnabled()
        onNodeWithText("I have looked at the result and checked", substring = true).performScrollTo().performClick()

        // On a phone the control lies below the screen's edge: a click there reaches nothing.
        onNodeWithText("Confirm First Upload Matching").assertIsEnabled().performScrollTo().performClick()
        waitUntilExactlyOneExists(hasText("First Upload Matching confirmed · Uploads available again"))
        onNodeWithText("Back").performClick()
        assertTrue(left)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A9 step 1 (first-upload-matching.html, a Budget could not be read): the answer names the Budget at the Compare control, and the confirmation stays unavailable")
    fun aBudgetThatCannotBeReadIsAnswered() = compose.use {
        val fixture = ScreenFixture()
        aBankAccountIsAdded(fixture)
        fixture.slice.budgetApp.reader.changesAnswer = { asked ->
            if (asked.budgetReference == "budget-care") {
                slussen.pluginapi.budgetapp.ReadResult.TransientFailure(slussen.pluginapi.request.FailureKind.ServiceUnavailable)
            } else {
                slussen.pluginapi.budgetapp.ReadResult.Answered(slussen.pluginapi.budgetapp.ChangeSet(emptyList(), slussen.pluginapi.budgetapp.ChangeCursor("c")))
            }
        }
        val viewModel = FirstUploadMatchingViewModel(fixture.services)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        setContent {
            SlussenTheme {
                viewModel.state.collectAsState().value?.let {
                    FirstUploadMatchingScreen(it, FirstUploadMatchingActions(viewModel::compare, viewModel::confirm, viewModel::acknowledge, onBack = {}, onBudget = {}))
                }
            }
        }

        onNodeWithText("Compare now").performClick()

        waitUntilExactlyOneExists(hasText("could not be read for Care Fund · First Upload Matching stays open · try again later", substring = true))
        onNodeWithText("Confirm First Upload Matching").assertIsNotEnabled()
    }
}
