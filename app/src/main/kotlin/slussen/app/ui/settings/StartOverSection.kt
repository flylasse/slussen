package slussen.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.components.AnswerKind
import slussen.app.ui.components.AnswerLine
import slussen.app.ui.components.AnswerUi
import slussen.app.ui.components.Muted
import slussen.app.ui.components.RunningText
import slussen.app.ui.components.SlussenCard
import slussen.app.ui.theme.SlussenColors

/**
 * The keyboard of the field of the confirming word (UC-010 A12 step 2; S-B-112, proposed): capitals, as the word is
 * shown, and no autocorrection, which could turn what the Operator types into another word.
 */
val START_OVER_WORD_KEYBOARD = KeyboardOptions(
    capitalization = KeyboardCapitalization.Characters,
    autoCorrectEnabled = false,
    keyboardType = KeyboardType.Ascii,
    imeAction = ImeAction.Done,
)

/** What the row and the dialog of Start Over do (UC-010 A12 steps 1-2). */
data class StartOverActions(
    val onOpen: () -> Unit = {},
    val onCancel: () -> Unit = {},
    val onConfirm: () -> Unit = {},
    val onType: (String) -> Unit = {},
)

/** The row of Start Over (`settings.html#list-2`), its state while it runs (`#start-over-running`) and its answer (`#start-over-unavailable`, `#start-over-failed`). */
@Composable
internal fun StartOverControl(ui: StartOverUi, actions: StartOverActions) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
            .clickable(enabled = ui.enabled && ui.running == null, onClick = actions.onOpen).testTag("start-over"),
    ) {
        Text(StartOverTexts.ENTRY, color = SlussenColors.Red, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
        Text(StartOverTexts.ENTRY_HINT, color = SlussenColors.Text3, fontSize = 11.sp)
    }
    ui.running?.let {
        RunningText(it, running = true)
        Muted(StartOverTexts.NOTHING_DELETED_YET)
    }
    ui.answer?.let { AnswerLine(AnswerUi(it, AnswerKind.Unchanged)) }
}

/**
 * The statement and its confirmation (`#start-over`, `#start-over-word-typed`): Cancel, or the red action that names
 * what it does, enabled only once the word shown is typed exactly (UC-010 A12 step 2; S-B-112, proposed).
 */
@Composable
internal fun StartOverDialog(dialog: StartOverDialogUi, actions: StartOverActions) {
    AlertDialog(
        onDismissRequest = actions.onCancel,
        title = { Text(dialog.title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(dialog.text)
                Text(dialog.prompt, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
                OutlinedTextField(
                    value = dialog.typed,
                    onValueChange = actions.onType,
                    modifier = Modifier.fillMaxWidth().testTag("start-over-word"),
                    singleLine = true,
                    keyboardOptions = START_OVER_WORD_KEYBOARD,
                    placeholder = { Text("Type ${dialog.word}") },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = actions.onConfirm, enabled = dialog.confirmable, modifier = Modifier.testTag("confirm-start-over")) {
                Text(dialog.confirm, color = if (dialog.confirmable) SlussenColors.Red else SlussenColors.Text3)
            }
        },
        dismissButton = { TextButton(onClick = actions.onCancel) { Text("Cancel") } },
    )
}

/** The card of the new installation after Start Over (`#started-over`), with OK. */
@Composable
internal fun StartedOverCard(card: StartedOverCardUi, onClose: () -> Unit) {
    SlussenCard(border = SlussenColors.Amber) {
        Text(card.title, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold)
        Text(card.text, color = SlussenColors.Text2, fontSize = 12.sp)
        TextButton(onClick = onClose, modifier = Modifier.testTag("close-started-over")) { Text("OK") }
    }
}
