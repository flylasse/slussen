package slussen.app.ui.firstupload

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.components.Banner
import slussen.app.ui.components.FirstUploadMatchingBanner
import slussen.app.ui.components.Muted
import slussen.app.ui.components.NavigationLine
import slussen.app.ui.components.ScreenTitle
import slussen.app.ui.components.SlussenCard
import slussen.app.ui.theme.SlussenColors

/** What the First Upload Matching screen does with the Operator's taps (UC-008 A9). */
data class FirstUploadMatchingActions(
    val onCompare: () -> Unit,
    val onConfirm: () -> Unit,
    /** A9 step 3: the Operator ticks or unticks that they looked at the result and checked the Budget App. */
    val onAcknowledge: (Boolean) -> Unit,
    /** A9 step 3: cancel, and back once it is closed: the screen is left and nothing is stored. */
    val onBack: () -> Unit,
    /** A9 step 2: the Transaction Statuses of one Budget, on its tab. */
    val onBudget: (Long) -> Unit,
)

/**
 * UC-008 A9 (`first-upload-matching.html`): the cause, the explanation and reason lines in the tone of BR-009, then the
 * three steps: compare with the Budget App, look at the result of every Budget, confirm. Each action shows its state
 * and its answer at its own control (NFR-023). Information or a caution, never an error colour.
 */
@Composable
fun FirstUploadMatchingScreen(ui: FirstUploadMatchingScreenUi, actions: FirstUploadMatchingActions) {
    LazyColumn(modifier = Modifier.padding(horizontal = 12.dp)) {
        item { ScreenTitle("First Upload Matching", ui.subtitle, onBack = actions.onBack) }
        val closed = ui.closed
        if (closed != null) {
            // A9 steps 4-5 (`#closed`): confirmed, Uploads available again; or none open.
            item {
                Banner(closed, null, SlussenColors.BlueBackground, SlussenColors.Blue)
                OutlinedButton(onClick = actions.onBack) { Text("Back") }
            }
            return@LazyColumn
        }
        ui.notice?.let { notice -> item { FirstUploadMatchingBanner(notice, onStart = null) } }
        item {
            SlussenCard {
                Step("1", "Compare with ${ui.budgetAppName}", ui.compareLine)
                // `#comparing`: each Budget as it is read.
                ui.progress.forEach { Muted(it) }
                ui.comparedLine?.takeIf { it != ui.compareLine }?.let { Muted(it) }
                StepButton(ui.compareButton, actions.onCompare)
            }
        }
        item {
            SlussenCard {
                Step("2", "Look at the result", "Every transaction ${ui.budgetAppName} already has is marked.")
            }
        }
        // A9 step 2 (`#confirming`): each Budget's read, what the Budget App already holds, what would be uploaded and what needs a decision.
        items(ui.budgets, key = { it.budgetId }) { budget ->
            NavigationLine(budget.name, budget.line + " · See the Transaction Statuses ›") { actions.onBudget(budget.budgetId) }
        }
        item {
            SlussenCard {
                Step("3", "Confirm", null)
                // A9 step 3: the acknowledgement is ticked before the confirmation is enabled.
                ui.statement?.let { statement ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.toggleable(ui.acknowledged, role = Role.Checkbox, onValueChange = actions.onAcknowledge)) {
                        Checkbox(checked = ui.acknowledged, onCheckedChange = null)
                        Text(statement, color = SlussenColors.Text, fontSize = 12.sp)
                    }
                }
                StepButton(ui.confirmButton, actions.onConfirm)
                ui.confirmLine?.let { Muted(it) }
                // A9 step 3: Cancel ends the use case; nothing is stored.
                TextButton(onClick = actions.onBack) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun Step(number: String, title: String, detail: String?) {
    Row(verticalAlignment = Alignment.Top) {
        Text(number, color = SlussenColors.Blue, fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.padding(end = 8.dp))
        androidx.compose.foundation.layout.Column {
            Text(title, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            if (detail != null) Text(detail, color = SlussenColors.Text2, fontSize = 12.sp)
        }
    }
}

/** A step's action with its state: disabled, or running with progress (NFR-023). */
@Composable
private fun StepButton(button: StepButtonUi, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = button.enabled) {
        if (button.running) CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp).size(14.dp), strokeWidth = 2.dp)
        Text(button.text)
    }
}
