package slussen.app.ui.upload

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.components.Banner
import slussen.app.ui.components.FirstUploadMatchingBanner
import slussen.app.ui.components.Muted
import slussen.app.ui.components.ScreenTitle
import slussen.app.ui.components.SectionTitle
import slussen.app.ui.components.SlussenCard
import slussen.app.ui.theme.SlussenColors

/** What the Operator does on the Upload screen; each goes to the [UploadViewModel] or to the screen an action names. */
class UploadActions(
    val onBack: () -> Unit = {},
    val onConfirm: () -> Unit = {},
    val onWrite: () -> Unit = {},
    val onNotNow: () -> Unit = {},
    val onCancel: () -> Unit = {},
    /** UC-006 A3: a transaction waiting for a decision opens its Review Decision or Transfer Decision on top of the plan. */
    val onDecide: (WaitingLineUi) -> Unit = {},
    val onAction: (UploadAction) -> Unit = {},
)

/** The Upload Plan and the Upload outcome (UC-006; `upload-plan.html`, `upload-outcome.html`), every stage in its place. */
@Composable
fun UploadScreen(ui: UploadUi, actions: UploadActions) {
    when (val stage = ui.stage) {
        is UploadStage.Reading -> Column(Modifier.padding(horizontal = 12.dp)) {
            ScreenTitle("Upload Plan", ui.title, onBack = actions.onBack)
            // Step 2 (`#reading`): the read of the Budget App and its Comparison come first; no plan exists until then.
            SlussenCard { stage.steps.forEachIndexed { index, step -> Text((if (index == 0) "… " else "· ") + step, color = if (index == 0) SlussenColors.Text else SlussenColors.Text3, fontSize = 13.sp) } }
        }
        is UploadStage.NoPlan -> Column(Modifier.padding(horizontal = 12.dp)) {
            ScreenTitle("Upload Plan", ui.title, onBack = actions.onBack)
            // A13 (`#recovery`): the same explanation and reason line as on the Overview; amber or blue, never red.
            val firstUploadMatching = stage.firstUploadMatching
            if (firstUploadMatching != null) {
                Text(stage.headline, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold)
                FirstUploadMatchingBanner(firstUploadMatching) { actions.onAction(UploadAction.StartFirstUploadMatching) }
            } else {
                Banner(stage.headline, stage.detail)
                Actions(stage.actions, actions)
            }
        }
        is UploadStage.Awaiting -> Plan(stage, actions)
        is UploadStage.Writing -> Column(Modifier.padding(horizontal = 12.dp)) {
            // UC-006 BR-019: no Back here: leaving changes nothing, and the outcome is shown when the Operator comes back. (`#writing`)
            ScreenTitle("Upload", ui.title)
            SlussenCard { stage.steps.forEach { Text("· $it", color = SlussenColors.Text2, fontSize = 13.sp) } }
            Muted(stage.note)
        }
        is UploadStage.Ended -> Column(Modifier.padding(horizontal = 12.dp)) {
            ScreenTitle("Upload Plan", ui.title, onBack = actions.onBack)
            Banner(stage.headline, stage.detail)
            Actions(stage.actions, actions)
        }
        is UploadStage.Outcome -> Outcome(stage.outcome, actions)
    }
}

@Composable
private fun Actions(list: List<UploadAction>, actions: UploadActions) {
    list.forEach { action -> OutlinedButton(onClick = { actions.onAction(action) }) { Text(action.title) } }
}

/** Steps 3 and 4 (`#awaiting`): money first, then the transactions per Budget Account, what waits, and Confirm and Cancel. */
@Composable
private fun Plan(stage: UploadStage.Awaiting, actions: UploadActions) {
    val plan = stage.plan
    LazyColumn(modifier = Modifier.padding(horizontal = 12.dp)) {
        item {
            ScreenTitle("Upload Plan", plan.title, onBack = actions.onBack)
            plan.rebuilt?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
            SlussenCard {
                Text("In ${plan.inflow}", color = SlussenColors.Text, fontWeight = FontWeight.SemiBold)
                Text("Out ${plan.outflow}", color = SlussenColors.Text, fontWeight = FontWeight.SemiBold)
                Text("Net ${plan.net}", color = SlussenColors.Text2, fontSize = 12.sp)
                Muted(plan.counts.joinToString(" · ") { (count, what) -> "$count $what" })
                Muted(plan.scope)
                Muted(listOf(plan.cleared, plan.counterparts, plan.expiry).joinToString(" · "))
            }
            plan.notes.forEach { Muted(it) }
        }
        plan.groups.forEach { group ->
            item(key = "group-${group.name}") { SectionTitle("${group.name} · ${group.count} · ${group.net}") }
            items(group.transactions) { entry ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
                    Text(entry.date, color = SlussenColors.Text3, fontSize = 12.sp, modifier = Modifier.padding(end = 8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(entry.payee, color = SlussenColors.Text, fontSize = 13.sp)
                        entry.detail?.let { Text(it, color = SlussenColors.Text2, fontSize = 11.sp) }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(entry.amount, color = SlussenColors.Text, fontSize = 13.sp)
                        Text(entry.chip, color = SlussenColors.Teal, fontSize = 11.sp)
                    }
                }
            }
        }
        if (plan.counterpartLines.isNotEmpty()) {
            item { SectionTitle("Counterparts marked Cleared") }
            items(plan.counterpartLines) { entry -> Muted(listOfNotNull(entry.text, entry.amount).joinToString(" · ")) }
        }
        plan.waitingTitle?.let { title ->
            item { SectionTitle(title) }
            items(plan.waiting) { entry ->
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = stage.cancel.enabled) { actions.onDecide(entry) }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(entry.date, color = SlussenColors.Text3, fontSize = 12.sp, modifier = Modifier.padding(end = 8.dp))
                    Text(entry.payee, color = SlussenColors.Text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Column(horizontalAlignment = Alignment.End) {
                        Text(entry.amount, color = SlussenColors.Text, fontSize = 13.sp)
                        Text(entry.status, color = SlussenColors.Amber, fontSize = 11.sp)
                    }
                }
            }
        }
        item {
            Muted(plan.footer)
            stage.answer?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
            val write = stage.write
            if (write == null) {
                Button(onClick = actions.onConfirm, enabled = stage.confirm.enabled) { Text(stage.confirm.text) }
            } else {
                // Step 4: the second, distinct control; one slip of the finger on Confirm writes nothing.
                Button(onClick = actions.onWrite, enabled = write.enabled) { Text(write.text) }
                TextButton(onClick = actions.onNotNow) { Text(UploadTexts.NOT_NOW) }
            }
            OutlinedButton(onClick = actions.onCancel, enabled = stage.cancel.enabled) { Text(stage.cancel.text) }
        }
    }
}

/** Step 13 (`upload-outcome.html`): per Budget Account, Written only where the Budget App confirmed it. */
@Composable
private fun Outcome(outcome: OutcomeUi, actions: UploadActions) {
    LazyColumn(modifier = Modifier.padding(horizontal = 12.dp)) {
        item {
            ScreenTitle("Upload Outcome", listOfNotNull(outcome.title, outcome.subtitle).joinToString(" · "), onBack = actions.onBack)
            if (outcome.writtenIn != null || outcome.writtenOut != null) {
                SlussenCard {
                    outcome.writtenIn?.let { Text("Written in $it", color = SlussenColors.Text, fontWeight = FontWeight.SemiBold) }
                    outcome.writtenOut?.let { Text("Written out $it", color = SlussenColors.Text, fontWeight = FontWeight.SemiBold) }
                }
            }
        }
        items(outcome.groups + listOfNotNull(outcome.counterparts)) { group ->
            SlussenCard {
                Text(group.name, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold)
                Muted(group.tallies.joinToString(" · "))
                group.items.forEach { item ->
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                        Text(item.text, color = SlussenColors.Text, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Text(item.amount, color = SlussenColors.Text, fontSize = 12.sp)
                    }
                    Text(item.result, color = SlussenColors.Amber, fontSize = 11.sp)
                    item.reason?.let { Muted(it) }
                }
            }
        }
        item {
            outcome.notes.forEach { Text(it, color = SlussenColors.Text2, fontSize = 12.sp) }
            Actions(outcome.actions, actions)
        }
    }
}
