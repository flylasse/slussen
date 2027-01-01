package slussen.app.ui.budget

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.components.Balances
import slussen.app.ui.components.BlockedReasonLine
import slussen.app.ui.components.BudgetAppLine
import slussen.app.ui.components.Banner
import slussen.app.ui.components.CardLink
import slussen.app.ui.components.Chips
import slussen.app.ui.components.FirstUploadMatchingBanner
import slussen.app.ui.components.Muted
import slussen.app.ui.components.NavigationLine
import slussen.app.ui.components.ScreenTitle
import slussen.app.ui.components.SectionTitle
import slussen.app.ui.components.SlussenCard
import slussen.app.ui.Texts
import slussen.app.ui.fileimport.FileImportEntry
import slussen.app.ui.transfers.TransfersTexts
import slussen.app.ui.theme.SlussenColors

/**
 * One Budget's workspace (UC-008 steps 4-8, A2-A4, A6; `docs/mockups/budget.html`): its Sources with Source Health and
 * Freshness apart, its Bank Accounts with the Source Health and Freshness of their last Fetch Result and the Account
 * Balance next to the Budget Account's, every Blocked Reason with its remedy, First Upload Matching while it is open
 * (A8, BR-009, `#recovery-blocked`), and what this build does not show yet (P9-15).
 */
@Composable
fun BudgetScreen(
    ui: BudgetUi,
    onRemedy: (RemedyAction) -> Unit,
    onStartFirstUploadMatching: () -> Unit,
    onReadAgain: () -> Unit = {},
    onBankAccount: (Long) -> Unit = {},
    onTransfers: () -> Unit = {},
    /** UC-006 step 1: Review Upload Plan for this Budget. */
    onUpload: (slussen.app.ui.upload.UploadEntryUi) -> Unit = {},
    /** UC-006 BR-019: the outcome of the last Upload, read back. */
    onLastUpload: () -> Unit = {},
    /** UC-006 BR-019 (`upload-plan.html#leave`): what leaving the plan did; null otherwise. */
    leftNotice: String? = null,
    /** UC-002 step 1 (`budget.html#care-fund`): the control of Import Transaction File on a Transaction File Source. */
    fileImport: @Composable (FileImportEntry) -> Unit = {},
) {
    LazyColumn(modifier = Modifier.padding(horizontal = 12.dp)) {
        item {
            ScreenTitle(ui.title, ui.subtitle)
            // UC-008 BR-009: First Upload Matching is shown as information or a caution, never in an error colour (`budget.html#recovery-blocked`).
            ui.firstUploadMatching?.let { FirstUploadMatchingBanner(it, onStartFirstUploadMatching) }
            // UC-003 BR-016: Until that read of the Budget, its Transaction Statuses stay as the latest Comparison that read it left them, and the Budget shows that a read of the Budget App is owed and why (`budget.html#period-read-owed`).
            ui.periodReadOwed?.let { (title, detail) -> Banner(title, detail) }
            // FR-040, NFR-023 (`budget.html`, the states of Read again): the line of the Budget App, whose Read again answers on it.
            BudgetAppLine(ui.budgetAppLine, onReadAgain, onRemedy)
            Muted(ui.counts)
            // A1 step 2 of UC-003: statuses never shown as current when the read since failed.
            ui.statuses?.let { Muted(it) }
            ui.notComparedYet?.let { Muted(it) }
            ui.readAgainNote?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
            // UC-006 BR-019: a plan left is discarded like Cancel, and the tab says so. (`upload-plan.html#leave`)
            leftNotice?.let { Text(it, color = SlussenColors.Text2, fontSize = 12.sp) }
            // Step 1 of UC-006 (`budget.html`): the single button that leads to the Upload Plan.
            ui.upload?.let { entry -> Button(onClick = { onUpload(entry) }) { Text(entry.text) } }
            ui.lastUpload?.let { SlussenCard { NavigationLine(it, null, onLastUpload) } }
            // For UC-004, UC-005: where the transactions waiting for a decision are decided.
            ui.decide?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
            // Step 1 of UC-005 (`budget.html` → `transfers.html#list`): the entry to the Transfers, whose counts agree with its list (UX-27).
            SlussenCard { NavigationLine(TransfersTexts.OPEN_TRANSFERS, ui.transfers, onTransfers) }
            SectionTitle("Sources")
        }
        items(ui.sources) { source ->
            SlussenCard {
                Text(source.name, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold)
                Muted(source.kind)
                Muted(source.health)
                Muted(source.freshness)
                source.counts?.let { Muted(it) }
                source.blocked.forEach { BlockedReasonLine(it.text, it.action, onRemedy, it.advice) }
                // S-B-34: later files are imported from the Transaction File Source, for one of its Bank Accounts of this Budget.
                source.fileImport?.takeIf { it.bankAccounts.isNotEmpty() }?.let { fileImport(it) }
            }
        }
        item { SectionTitle("Bank Accounts") }
        items(ui.bankAccounts) { account ->
            // Step 5 of UC-008 (`budget.html#household` → `bank-account.html`, S-B-137): the whole card opens the Bank Account, where what waits for its Review Decision is decided.
            SlussenCard(opens = "open this Bank Account", onOpen = { onBankAccount(account.bankAccountId) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(account.name, color = SlussenColors.Text, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    Text("›", color = SlussenColors.Text2, fontSize = 20.sp, modifier = Modifier.padding(start = 8.dp).clearAndSetSemantics {})
                }
                Chips(account.chips)
                Balances(account.balances)
                // A2 of UC-008 (UX-24): an outdated Account Balance names its remedy.
                account.balanceRemedy?.let { Muted(it) }
                // A21 of UC-001 (`bank-account.html#balance-other-currency`): both currencies, nothing converted.
                account.balanceNotice?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
                Muted(account.health)
                Muted(account.freshness)
                account.blocked.forEach { BlockedReasonLine(it.text, it.action, onRemedy, it.advice) }
                // Review B6 F8: its Guessed Transfers are decided in the Transfers (UC-005).
                account.inTransfers?.let { CardLink(it, onTransfers) }
            }
        }
        // UC-008 BR-003: A send counted in this Budget though its Bank Account is mapped elsewhere now stands on a line of its own (`budget.html#sent-before-the-move`).
        items(ui.sentBeforeTheMove) { moved ->
            SlussenCard {
                Text(moved.name, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold)
                Muted("${moved.mapping} · ${moved.counts}")
                Muted(moved.why)
            }
        }
    }
}
