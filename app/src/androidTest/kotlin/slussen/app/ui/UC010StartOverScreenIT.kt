package slussen.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import de.mannodermaus.junit5.compose.createComposeExtension
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import slussen.app.ui.settings.StartOverActions
import slussen.app.ui.settings.StartOverDialog
import slussen.app.ui.settings.StartOverDialogUi
import slussen.app.ui.theme.SlussenTheme
import slussen.pluginapi.testfixtures.UseCase

@OptIn(ExperimentalTestApi::class)
@DisplayName("UC-010: Adjust Settings, the confirming word of Start Over on a device")
class UC010StartOverScreenIT {
    @JvmField
    @RegisterExtension
    val compose = createComposeExtension()

    @Test
    @UseCase(id = "UC-010", scenario = "A12: Start Over")
    @DisplayName("A12 step 2 (settings.html#start-over, #start-over-word-typed; S-B-112, proposed): Delete everything is disabled until DELETE is typed exactly, and a press of it while disabled confirms nothing")
    fun deleteIsEnabledOnlyByTheWord() = compose.use {
        var dialog by mutableStateOf(StartOverDialogUi("Start over?", "Slussen deletes everything it stores.", "Delete everything"))
        var confirmed = 0
        setContent {
            SlussenTheme {
                StartOverDialog(dialog, StartOverActions(onConfirm = { confirmed++ }, onType = { dialog = dialog.copy(typed = it) }))
            }
        }

        onNodeWithText("To confirm, type DELETE").assertExists()
        onNodeWithTag("confirm-start-over").assertIsNotEnabled()
        onNodeWithTag("start-over-word").performTextReplacement("DEL")
        onNodeWithTag("confirm-start-over").assertIsNotEnabled().performClick()
        onNodeWithTag("start-over-word").performTextReplacement("delete")
        onNodeWithTag("confirm-start-over").assertIsNotEnabled()
        assertEquals(0, confirmed)

        onNodeWithTag("start-over-word").performTextReplacement("DELETE")

        onNodeWithTag("confirm-start-over").assertIsEnabled().performClick()
        assertEquals(1, confirmed)
    }
}
