package slussen.app.ui.overview

import slussen.core.port.ServiceKey

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.budget.RemedyAction
import slussen.app.ui.Texts
import slussen.app.ui.components.Banner
import slussen.app.ui.components.InlineAction
import slussen.app.ui.components.BudgetAppLine
import slussen.app.ui.components.FetchButton
import slussen.app.ui.components.FetchResultLine
import slussen.app.ui.components.FirstUploadMatchingBanner
import slussen.app.ui.components.toneColours
import slussen.app.ui.components.Muted
import slussen.app.ui.components.ScreenTitle
import slussen.app.ui.components.SlussenCard
import slussen.app.ui.theme.SlussenColors

/**
 * The Overview tab (UC-008 steps 1-3, A1, A7, A8, A10; `docs/mockups/overview.html`): while no Bank Account is added,
 * only the card that leads to Settings (`#new-installation`, `#first-run-next`); otherwise the notices that appear at
 * every opening (First Upload Matching with its explanation, reason lines and action, in its tone, never an error: A8,
 * BR-009, `#first-added`, `#recovery`, `#damaged-critical`), the Fetch of all Data Providers above the Budget cards with
 * its state while it runs and the result of each tap (P9-16, `budget.html#fetch-states`) and one line on what a Fetch
 * does in this build (UC-001 A11, with the confirmation of a warning, A16; P9-14), the expiring Bank Consents, and every
 * Budget with its counts and blocked states.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OverviewScreen(
    ui: OverviewUi,
    onBudget: (Long) -> Unit,
    onOpenSettings: () -> Unit,
    onStartFirstUploadMatching: () -> Unit,
    onRecentFetches: () -> Unit,
    onFetchAll: () -> Unit,
    onConfirmFetch: () -> Unit,
    onCancelFetch: () -> Unit,
    onReadAgain: () -> Unit = {},
    onRemedy: (RemedyAction) -> Unit = {},
    onRenew: (ServiceKey, Long) -> Unit = { _, _ -> },
    /** UC-015: Copy balances. */
    onCopyBalances: () -> Unit = {},
) {
    val firstRun = ui.firstRun
    if (firstRun != null) {
        // UC-008 BR-011: While no Bank Account is added, the Overview shows nothing but the notices of stored data that could not be read and the card that leads to Settings.
        LazyColumn(modifier = Modifier.padding(horizontal = 12.dp)) {
            item { ScreenTitle("Slussen", ui.heading) }
            items(ui.unreadableNotices) { Banner(it.title, it.detail, SlussenColors.Surface2, SlussenColors.Text) }
            item {
                SlussenCard(border = SlussenColors.Teal) {
                    Text(firstRun.title, color = SlussenColors.Text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(firstRun.next, color = SlussenColors.Teal, fontSize = 13.sp)
                    if (firstRun.then != null) Muted(firstRun.then)
                    Button(onClick = onOpenSettings) { Text("Open Settings") }
                }
            }
        }
        return
    }
    LazyColumn(modifier = Modifier.padding(horizontal = 12.dp)) {
        item {
            ScreenTitle("Slussen", ui.heading)
            // FR-040, NFR-023 (`#read-one-failed`): the line of the Budget App, whose Read again answers on the line itself.
            BudgetAppLine(ui.budgetAppLine, onReadAgain, onRemedy)
        }
        items(ui.unreadableNotices) { Banner(it.title, it.detail, SlussenColors.Surface2, SlussenColors.Text) }
        val firstUploadMatching = ui.firstUploadMatching
        if (firstUploadMatching != null) {
            // UC-008 BR-009: information or a caution, never an error colour.
            item { FirstUploadMatchingBanner(firstUploadMatching, onStartFirstUploadMatching) }
        }
        if (ui.message != null) item { Banner(ui.message, null, SlussenColors.Surface2, SlussenColors.Text) }
        ui.backupWarning?.let { warning -> item { Banner(warning.title, warning.detail) } }
        // P9-14: the Fetch action stands above the Budget cards, where it is seen without scrolling.
        item {
            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                // UC-008 BR-007: The overview pairs the Fetch all Data Providers action with the action that copies the Account Balances of all Budgets as text.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FetchButton(ui.fetchButton, onFetchAll, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp))
                    OutlinedButton(onClick = onCopyBalances, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) { Text(Texts.COPY_BALANCES) }
                }
                ui.copied?.let {
                    Text(
                        (if (it.done) "✓ " else "") + it.text, color = if (it.done) SlussenColors.Green else SlussenColors.Amber, fontSize = 12.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                // P9-16: the result of each tap, marked, one per Data Provider.
                ui.fetchResults.forEach { result ->
                    FetchResultLine(result, onMappings = {
                        onRemedy(RemedyAction("Open Account Mappings", available = true, service = null, note = null, accountMappings = true))
                    })
                }
            }
        }
        // UC-008 BR-002: each expiring Bank Consent with its expiry date and the renew action (UC-007 BR-003).
        items(ui.expiringConsents) { expiring ->
            SlussenCard(border = SlussenColors.Amber) {
                Text(expiring.text, color = SlussenColors.Amber, fontSize = 13.sp)
                OutlinedButton(onClick = { onRenew(expiring.service, expiring.bankId) }) { Text(expiring.action) }
            }
        }
        items(ui.budgets) { budget ->
            val blocked = budget.blocked.isNotEmpty() || budget.firstUploadMatching != null
            SlussenCard(
                border = if (blocked || budget.waits) SlussenColors.Amber else SlussenColors.Line, opens = "open this Budget", onOpen = { onBudget(budget.budgetId) },
            ) {
                FlowRow(itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(budget.name, color = SlussenColors.Text, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(budget.currency, color = SlussenColors.Text2, fontSize = 12.sp)
                    Spacer(Modifier.width(8.dp))
                    Muted(budget.counts)
                }
                // A1 step 2 of UC-003: statuses never shown as current when the read since failed.
                budget.statuses?.let { Muted(it) }
                budget.readAgainNote?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
                budget.firstUploadMatching?.let { chip -> Text(chip.text, color = toneColours(chip.tone).second, fontSize = 12.sp) }
                // UC-008 BR-007: The overview omits "Nothing blocked" on clean Budget cards (NFR-025).
                budget.blocked.forEach { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
            }
        }
        item {
            ui.statuses?.let { Muted(it) }
            InlineAction("Recent Fetches", onRecentFetches)
        }
    }
    val warning = ui.fetchWarning
    if (warning != null) {
        AlertDialog(
            onDismissRequest = onCancelFetch,
            title = { Text(warning.title) },
            text = {
                Column {
                    Text(warning.text)
                    Muted(warning.risk)
                }
            },
            confirmButton = { TextButton(onClick = onConfirmFetch) { Text("Fetch") } },
            dismissButton = { TextButton(onClick = onCancelFetch) { Text("Cancel") } },
        )
    }
}
