package slussen.app.ui.budget

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.DifferenceTone
import slussen.app.ui.WaitingEntryUi
import slussen.app.ui.components.Banner
import slussen.app.ui.components.BlockedReasonLine
import slussen.app.ui.components.BudgetAppLine
import slussen.app.ui.components.Chips
import slussen.app.ui.components.FirstUploadMatchingBanner
import slussen.app.ui.components.InlineAction
import slussen.app.ui.components.Muted
import slussen.app.ui.components.ScreenTitle
import slussen.app.ui.components.SlussenCard
import slussen.app.ui.fileimport.FileImportEntry
import slussen.app.ui.theme.SlussenColors
import slussen.app.ui.transfers.TransfersTexts

/**
 * One Budget's workspace (UC-008 steps 4-8, A2-A4, A6, BR-013; `docs/mockups/budget.html`), dense and without a line that
 * says only that all is well (NFR-025): the Upload action while there is something to upload, the one entry to what waits
 * for a decision while something does, its Sources, and one list of its Bank Accounts with each Account Balance, its
 * difference and every Blocked Reason with its remedy, under the shared times; the Transfers and the last Upload are
 * quiet links below it.
 */
@Composable
fun BudgetScreen(
    ui: BudgetUi,
    onRemedy: (RemedyAction) -> Unit,
    onStartFirstUploadMatching: () -> Unit,
    onReadAgain: () -> Unit = {},
    onBankAccount: (Long) -> Unit = {},
    onTransfers: () -> Unit = {},
    /** UC-005 BR-017: the Budget's list of what waits for a decision. */
    onWaiting: () -> Unit = {},
    /** UC-006 step 1: the Upload of this Budget. */
    onUpload: (slussen.app.ui.upload.UploadEntryUi) -> Unit = {},
    /** UC-006 BR-019: the outcome of the last Upload, read back. */
    onLastUpload: () -> Unit = {},
    /** UC-006 BR-019 (`upload-plan.html#leave`): what leaving the plan did; null otherwise. */
    leftNotice: String? = null,
    /** UC-006 BR-019: the banner above every screen leads to an outcome not seen yet, so this tab does not lead to it a second time. */
    outcomeUnseen: Boolean = false,
    /** UC-002 step 1 (`budget.html#care-fund`): the control of Import Transaction File on a Transaction File Source. */
    fileImport: @Composable (FileImportEntry) -> Unit = {},
) {
    LazyColumn(modifier = Modifier.padding(horizontal = 12.dp)) {
        item {
            ScreenTitle(ui.title, ui.subtitle)
            // FR-040, NFR-023 (`budget.html`, the states of Read again): the line of the Budget App, whose Read again answers on it.
            BudgetAppLine(ui.budgetAppLine, onReadAgain, onRemedy)
            // UC-008 BR-009: First Upload Matching is shown as information or a caution, never in an error colour (`budget.html#recovery-blocked`).
            ui.firstUploadMatching?.let { FirstUploadMatchingBanner(it, onStartFirstUploadMatching) }
            // UC-003 BR-016: Until that read of the Budget, its Transaction Statuses stay as the latest Comparison that read it left them, and the Budget shows that a read of the Budget App is owed and why (`budget.html#period-read-owed`).
            ui.periodReadOwed?.let { (title, detail) -> Banner(title, detail) }
            // A1 step 2 of UC-003: statuses never shown as current when the read since failed.
            ui.statuses?.let { Muted(it) }
            ui.notComparedYet?.let { Muted(it) }
            ui.readAgainNote?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
            // UC-006 BR-019: A prominent top banner leads to the outcome while it holds any rejected or Outcome Unknown item.
            ui.uploadProblem?.takeIf { !outcomeUnseen }?.let { Box(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onLastUpload)) { Banner(it, null) } }
            // UC-006 BR-019: a plan left is discarded like Cancel, and the tab says so. (`upload-plan.html#leave`)
            leftNotice?.let { Text(it, color = SlussenColors.Text2, fontSize = 12.sp) }
            // Step 1 of UC-006 (`budget.html`): the single button that leads to the Upload Plan.
            ui.upload?.let { entry -> Button(onClick = { onUpload(entry) }, modifier = Modifier.fillMaxWidth()) { Text(entry.text) } }
            ui.nothingToUpload?.let { Muted(it) }
            ui.waiting?.let { WaitingEntry(it, onWaiting) }
        }
        items(ui.sources) { SourceView(it, onRemedy, fileImport) }
        item {
            Text(ui.listTimes, color = SlussenColors.Text3, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
        }
        itemsIndexed(ui.bankAccounts, key = { _, account -> account.bankAccountId }) { index, account ->
            val last = index == ui.bankAccounts.lastIndex
            val shape = RoundedCornerShape(
                topStart = if (index == 0) 10.dp else 0.dp, topEnd = if (index == 0) 10.dp else 0.dp,
                bottomStart = if (last) 10.dp else 0.dp, bottomEnd = if (last) 10.dp else 0.dp,
            )
            Column(Modifier.fillMaxWidth().clip(shape).background(SlussenColors.Surface)) {
                BankAccountEntry(account, onBankAccount, onRemedy)
                if (!last) HorizontalDivider(color = SlussenColors.Line, modifier = Modifier.padding(horizontal = 12.dp))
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
        // UC-005 BR-017: The full Transfers view remains reachable from the Budget tab's quiet secondary link. The last Upload's outcome stands beside it (UC-006 BR-019).
        item {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                InlineAction(TransfersTexts.OPEN_TRANSFERS, onTransfers)
                ui.lastUpload?.takeIf { ui.uploadProblem == null && !outcomeUnseen }?.let { InlineAction(it, onLastUpload) }
            }
        }
    }
}

/** UC-008 BR-013 (`budget.html#household`): the one entry to the doubtful Bank Transactions and Guessed Transfers of the Budget. */
@Composable
private fun WaitingEntry(entry: WaitingEntryUi, onOpen: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(SlussenColors.AmberBackground)
            .clickable(onClickLabel = "open what waits for your decision", role = Role.Button, onClick = onOpen)
            .heightIn(min = 44.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(entry.title, color = SlussenColors.Amber, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            entry.detail?.let { Muted(it) }
        }
        Text("›", color = SlussenColors.Text2, fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics {})
    }
}

/** UC-008 BR-003: one Source; a healthy one on one line, any other with its Source Health, its Freshness and every Blocked Reason. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceView(source: SourceCard, onRemedy: (RemedyAction) -> Unit, fileImport: @Composable (FileImportEntry) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp)).background(SlussenColors.Surface).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(8.dp).background(if (source.healthy != null) SlussenColors.Green else SlussenColors.Amber, CircleShape))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Text(source.name, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Muted(source.healthy ?: source.kind)
            }
        }
        if (source.healthy == null) {
            Muted(source.health)
            Muted(source.freshness)
        }
        source.blocked.forEach { BlockedReasonLine(it.text, it.action, onRemedy, it.advice) }
        // S-B-34: later files are imported from the Transaction File Source, for one of its Bank Accounts of this Budget.
        source.fileImport?.takeIf { it.bankAccounts.isNotEmpty() }?.let { fileImport(it) }
    }
}

// UC-008 BR-013: Tapping an entry opens that Bank Account's detail view.
/** One Bank Account of the list: its name and what waits at the left, its Account Balance and difference at the right; a remedy keeps its own tap. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BankAccountEntry(account: BankAccountListed, onBankAccount: (Long) -> Unit, onRemedy: (RemedyAction) -> Unit) {
    val matches = account.difference?.tone == DifferenceTone.Match
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "open this Bank Account", role = Role.Button) { onBankAccount(account.bankAccountId) }
            .heightIn(min = 44.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(account.name, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                if (account.chips.isNotEmpty() || account.notes.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                        account.notes.forEach { Text(it, color = SlussenColors.Text2, fontSize = 11.sp, lineHeight = 14.sp) }
                        if (account.chips.isNotEmpty()) Chips(account.chips)
                    }
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(account.balance, color = SlussenColors.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp, style = TextStyle(fontFeatureSettings = "tnum"))
                account.difference?.let {
                    Text(
                        it.text,
                        color = when (it.tone) {
                            DifferenceTone.Differs -> SlussenColors.Amber
                            DifferenceTone.Match -> SlussenColors.Green
                            DifferenceTone.Hidden -> SlussenColors.Text2
                        },
                        fontSize = if (matches) 11.sp else 12.sp, lineHeight = 15.sp, textAlign = TextAlign.End, style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                }
            }
        }
        // A21 of UC-001 (`bank-account.html#balance-other-currency`): both currencies, nothing converted.
        account.balanceNotice?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
        account.blocked.forEach { BlockedReasonLine(it.text, it.action, onRemedy, it.advice) }
    }
}
