package slussen.app.ui.transfers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.components.AnswerStrip
import slussen.app.ui.components.ChoiceView
import slussen.app.ui.components.Muted
import slussen.app.ui.components.OverlaySheet
import slussen.app.ui.components.ScreenTitle
import slussen.app.ui.components.SectionTitle
import slussen.app.ui.components.SlussenCard
import slussen.app.ui.theme.SlussenColors

/** What the Operator does with the Transfer Decisions of a selected Transfer (UC-005 steps 4-6, A1-A4, A8-A10). */
class TransferDecisionActions(
    val onDecide: (TransferAction) -> Unit = {},
    val onOpenChooser: () -> Unit = {},
    /** A3 step 2: a tap on a Budget Account stores it. */
    val onSelect: (Long) -> Unit = {},
    val onKeep: (Boolean) -> Unit = {},
    val onCancelChooser: () -> Unit = {},
    /** A9 step 2: to the Review Decision of the Transfer Leg that waits for it, over the same list. */
    val onReviewLeg: (ReviewLegUi) -> Unit = {},
    /** A8 step 1: to Account Mappings, where a Funded By that no longer applies is changed or cleared (UC-009 A9). */
    val onAccountMappings: () -> Unit = {},
)

/** The Transfer Decision actions of [viewModel]; the two ways out of the overlay are given by the navigation. */
fun transferDecisionActionsOf(viewModel: TransfersViewModel, onReviewLeg: (ReviewLegUi) -> Unit, onAccountMappings: () -> Unit) = TransferDecisionActions(
    onDecide = viewModel::decide,
    onOpenChooser = viewModel::openChooser,
    onSelect = viewModel::selectBudgetAccount,
    onKeep = viewModel::setKeep,
    onCancelChooser = viewModel::cancelChooser,
    onReviewLeg = onReviewLeg,
    onAccountMappings = onAccountMappings,
)

/**
 * The Transfers of one Budget (UC-005; `docs/mockups/transfers.html`, `transfer-budget-account.html`): each Transfer with
 * its two Budget Accounts, amount and sides, Guessed Transfers flagged and counted; a tap opens one Transfer in an
 * overlay over the list with its Transfer Decisions, which Close and system back close again (BR-017).
 */
@Composable
fun TransfersScreen(
    state: TransfersState,
    onBack: () -> Unit,
    onOpen: (Long) -> Unit,
    onClose: () -> Unit,
    decisions: TransferDecisionActions = TransferDecisionActions(),
    onDismissAnswer: () -> Unit = {},
) {
    val ui = state.ui
    if (ui == null) {
        Column(Modifier.padding(horizontal = 12.dp)) {
            ScreenTitle("Transfers", onBack = onBack)
            state.failure?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.padding(horizontal = 12.dp), contentPadding = PaddingValues(bottom = if (ui.answer == null) 8.dp else 72.dp)) {
            item {
                ScreenTitle(ui.title, ui.statuses, onBack = onBack)
                // NFR-023: a read that failed is said here; the screen keeps what it showed.
                state.failure?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
                ui.notListed?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
                ui.readAgainNote?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
                ui.notComparedYet?.let { Muted(it) }
                SlussenCard {
                    // Step 1 of UC-005: the number of Guessed Transfers of the Budget, with the counting unit of each count (UX-27).
                    Text(ui.counts, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    ui.countsNote?.let { Muted(it) }
                    Muted(ui.note)
                }
                ui.empty?.let { SlussenCard { Text(it, color = SlussenColors.Text2, fontSize = 12.sp) } }
            }
            items(ui.transfers, key = { "transfer-${it.key}" }) { card -> TransferCard(card, onOpen) }
            if (ui.noLongerTransfers.isNotEmpty()) {
                item { SectionTitle("No longer Transfers") }
                items(ui.noLongerTransfers) { line ->
                    SlussenCard {
                        Row(verticalAlignment = Alignment.Top) {
                            Text(line.title, color = SlussenColors.Text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                            Text(line.amount, color = SlussenColors.Text, fontSize = 13.sp)
                        }
                        Muted(line.reason)
                    }
                }
            }
        }
        ui.answer?.let { AnswerStrip(it, onDismissAnswer, Modifier.align(Alignment.BottomCenter)) }
    }
    ui.sheet?.let { TransferOverlay(it, onClose, onOpen, decisions) }
}

/** One Transfer of the list; a tap opens it. */
@Composable
private fun TransferCard(card: TransferCardUi, onOpen: (Long) -> Unit) {
    SlussenCard(
        modifier = Modifier.clickable { onOpen(card.key) },
        border = if (card.guessed) SlussenColors.Amber else SlussenColors.Line,
    ) {
        Text(card.chips.joinToString(" · "), color = if (card.guessed) SlussenColors.Amber else SlussenColors.Text3, fontSize = 11.sp)
        Row(verticalAlignment = Alignment.Top) {
            Text(card.budgetAccounts, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(card.amount, color = SlussenColors.Text)
        }
        card.sides.forEach { Text(it, color = SlussenColors.Text2, fontSize = 12.sp) }
        Text(card.state, color = SlussenColors.Text3, fontSize = 11.sp)
    }
}

/** UC-005 BR-017: one Transfer over its list, its Transfer Decisions first, then its details. */
@Composable
fun TransferOverlay(sheet: TransferSheetUi, onClose: () -> Unit, onOpen: (Long) -> Unit, actions: TransferDecisionActions) {
    val reviewLeg = sheet.decision?.reviewLeg
    if (reviewLeg != null) {
        // A9 step 1 of UC-005: the choices of the Transfer Leg that waits are offered directly in place, beside Split, over the same list.
        LaunchedEffect(reviewLeg) { actions.onReviewLeg(reviewLeg) }
        return
    }
    OverlaySheet(onClose, sheet.canLeave) {
        Text(sheet.title, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Muted(sheet.subtitle)
        // NFR-023: Transfer Decisions that could not be read are said here.
        sheet.decisionNotRead?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
        sheet.decision?.let { DecisionPart(it, onOpen, actions) }
        HorizontalDivider(color = SlussenColors.Line, modifier = Modifier.padding(vertical = 6.dp))
        sheet.details.forEach { detail ->
            Text(detail.name, color = SlussenColors.Text3, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
            Text(detail.text, color = SlussenColors.Text, fontSize = 12.sp)
        }
        Muted(sheet.closing)
        TextButton(onClick = onClose, enabled = sheet.canLeave) { Text("Close") }
    }
}

/**
 * UC-005 steps 3-6, A1-A4, A7, A8, A10: the Transfer Decision or the lock, each decision with what it does, stored with
 * one tap, choosing another Budget Account with its refusal, and at the control what it is doing and why it was refused
 * (NFR-023). While a decision is on its way no control takes a second tap.
 */
@Composable
private fun DecisionPart(decision: TransferDecisionUi, onOpen: (Long) -> Unit, actions: TransferDecisionActions) {
    decision.lines.forEach { line ->
        Text(line.name, color = SlussenColors.Text3, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        Text(line.text, color = if (line.name == "Locked") SlussenColors.Amber else SlussenColors.Text, fontSize = 12.sp)
    }
    val chooser = decision.chooser
    if (chooser != null) {
        Chooser(chooser, decision.enabled, onOpen, actions)
    } else {
        decision.actions.forEach { action -> ChoiceView(action.title, action.effect, decision.enabled) { action.action?.let(actions.onDecide) } }
        decision.choose?.let { ChoiceView(it.title, it.effect, decision.enabled, actions.onOpenChooser) }
        decision.changeFundedBy?.let { ChoiceView(it, "In Account Mappings.", decision.enabled, actions.onAccountMappings) }
    }
    // NFR-023: the state of the control before anything is stored, and its answer, in the same place.
    decision.pending?.let { Text(it, color = SlussenColors.Text2, fontSize = 12.sp) }
    decision.answer?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
}

/** UC-005 A3, A8, A10 (`transfer-budget-account.html`): the toggle, the Budget Accounts, each stored with one tap, and the refusal. */
@Composable
private fun Chooser(chooser: TransferChooserUi, enabled: Boolean, onOpen: (Long) -> Unit, actions: TransferDecisionActions) {
    Text(chooser.question, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
    Muted(chooser.subtitle)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().toggleable(value = chooser.keep, enabled = enabled, role = Role.Switch, onValueChange = actions.onKeep),
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(chooser.keepTitle, color = SlussenColors.Text, fontSize = 13.sp)
            Muted(chooser.keepEffect)
        }
        Switch(checked = chooser.keep, onCheckedChange = null, enabled = enabled)
    }
    chooser.options.forEach { option -> ChoiceView(option.name, option.detail, enabled) { actions.onSelect(option.budgetAccountId) } }
    chooser.refused?.let { refused ->
        Text(refused.title, color = SlussenColors.Amber, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        Text(refused.text, color = SlussenColors.Text, fontSize = 12.sp)
        refused.showTransferLeg?.let { leg -> TextButton(onClick = { onOpen(leg) }, enabled = enabled) { Text("Show that Transfer") } }
    }
    TextButton(onClick = actions.onCancelChooser, enabled = enabled) { Text("Back to the choices") }
}
