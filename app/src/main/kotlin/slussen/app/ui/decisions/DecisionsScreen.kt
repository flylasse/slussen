package slussen.app.ui.decisions

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.bankaccount.TransactionLineView
import slussen.app.ui.components.Muted
import slussen.app.ui.components.ScreenTitle
import slussen.app.ui.theme.SlussenColors

/** The Budget's "Waiting for your decision" list (UC-005 BR-017; `budget.html#household`); a tap opens the decision over it. */
@Composable
fun DecisionsScreen(state: DecisionsState, onBack: () -> Unit, onDecide: (DecisionLineUi) -> Unit) {
    val ui = state.ui
    LazyColumn(modifier = Modifier.padding(horizontal = 12.dp)) {
        item {
            ScreenTitle("Waiting for your decision", ui?.subtitle, onBack = onBack)
            // NFR-023: a read that failed is said here; the list keeps what it showed.
            state.failure?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
            ui?.nothingWaits?.let { Muted(it) }
        }
        items(ui?.lines.orEmpty(), key = { "${it.line.key.unreadable}-${it.line.key.id}" }) { entry ->
            Column {
                TransactionLineView(entry.line, where = entry.bankAccountName) { onDecide(entry) }
                HorizontalDivider(color = SlussenColors.Line)
            }
        }
    }
}
