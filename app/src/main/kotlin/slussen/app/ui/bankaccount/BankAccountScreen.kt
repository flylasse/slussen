package slussen.app.ui.bankaccount

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import slussen.app.ui.DifferenceTone
import slussen.app.ui.budget.RemedyAction
import slussen.app.ui.components.AnswerStrip
import slussen.app.ui.components.BlockedReasonLine
import slussen.app.ui.components.ChoiceView
import slussen.app.ui.components.InlineAction
import slussen.app.ui.components.Muted
import slussen.app.ui.components.OverlaySheet
import slussen.app.ui.components.ScreenTitle
import slussen.app.ui.components.SectionTitle
import slussen.app.ui.components.SlussenCard
import slussen.app.ui.theme.SlussenColors
import slussen.core.port.ReviewChoice
import slussen.core.status.TransactionKey

/** What the Operator does in the Review Decision part of a line's overlay (UC-004). */
class ReviewActions(
    val onChoose: (ReviewChoice) -> Unit = {},
    val onChooseTransaction: (String) -> Unit = {},
    val onCancelChoosing: () -> Unit = {},
    val onClear: () -> Unit = {},
    /** UC-005 A9 step 2: splits the Transfer that waits for this Review Decision. */
    val onSplit: () -> Unit = {},
    /** UC-004 A13 step 2: true for "It is in the Budget App", false for "It is not". */
    val onUnknownOutcome: (Boolean) -> Unit = {},
    /** UC-004 A13 step 3. */
    val onWithdraw: () -> Unit = {},
)

/** The Review Decision actions of [viewModel], as the screen calls them. */
fun reviewActionsOf(viewModel: BankAccountViewModel) = ReviewActions(
    onChoose = viewModel::choose,
    onChooseTransaction = viewModel::chooseTransaction,
    onCancelChoosing = viewModel::cancelChoosing,
    onClear = viewModel::clearDecision,
    onSplit = viewModel::splitTransfer,
    onUnknownOutcome = viewModel::answerUnknownOutcome,
    onWithdraw = viewModel::withdrawUnknownOutcome,
)

/**
 * One Bank Account (UC-008 steps 5-8, BR-014; `docs/mockups/bank-account.html`): a compact header with its Account Mapping
 * and balance comparison, every Blocked Reason with its remedy, and its Bank Transactions newest first under week
 * headings, one line each. A tap opens a line with its Review Decision (UC-004, `docs/mockups/review-decision.html`), or
 * its Transfer (UC-005 BR-017), in an overlay over the list, which stays where it is; "Details" opens what the Bank
 * Account is and what the statuses mean.
 */
@Composable
fun BankAccountScreen(
    state: BankAccountState,
    onBack: () -> Unit,
    onOpen: (TransactionKey) -> Unit,
    onStatuses: () -> Unit,
    onClose: () -> Unit,
    onRemedy: (RemedyAction) -> Unit = {},
    onTransfer: (Long) -> Unit = {},
    review: ReviewActions = ReviewActions(),
    onDismissAnswer: () -> Unit = {},
) {
    val ui = state.ui
    if (ui == null) {
        Column(Modifier.padding(horizontal = 12.dp)) {
            ScreenTitle("Bank Account", onBack = onBack)
            state.failure?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.padding(horizontal = 12.dp), contentPadding = PaddingValues(bottom = if (state.answer == null) 8.dp else 72.dp)) {
            item {
                ScreenTitle(ui.title, ui.placement, onBack = onBack)
                // NFR-023: a read that failed is said here; the screen keeps what it showed.
                state.failure?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
                Header(ui, onStatuses, onRemedy)
                ui.nothingStored?.let { SlussenCard { Text(it, color = SlussenColors.Text2, fontSize = 12.sp) } }
            }
            ui.weeks.forEach { week ->
                item(key = "heading-${week.heading}") { SectionTitle(week.heading) }
                items(week.lines, key = { "${it.key.unreadable}-${it.key.id}" }) { line ->
                    TransactionLineView(line) { if (line.opensTransfer) onTransfer(line.key.id) else onOpen(line.key) }
                }
            }
        }
        state.answer?.let { AnswerStrip(it, onDismissAnswer, Modifier.align(Alignment.BottomCenter)) }
    }
    ui.sheet?.let { TransactionOverlay(it, onClose, onTransfer, review) }
    ui.statusesSheet?.let { InfoOverlay(it, onClose) }
}

/** UC-008 BR-014: the Account Mapping stands in the title; here the balance comparison, the counts and what is wrong. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Header(ui: BankAccountUi, onDetails: () -> Unit, onRemedy: (RemedyAction) -> Unit) {
    SlussenCard {
        ui.balance?.let { balance ->
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(balance, color = SlussenColors.Text, fontSize = 12.sp)
                ui.difference?.let {
                    val colour = when (it.tone) {
                        DifferenceTone.Differs -> SlussenColors.Amber
                        DifferenceTone.Match -> SlussenColors.Green
                        DifferenceTone.Hidden -> SlussenColors.Text2
                    }
                    Text(it.text, color = colour, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Muted(ui.counts ?: ui.kind) }
            InlineAction(BankAccountTexts.DETAILS, onDetails)
        }
        ui.placementNote?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
        // A21 of UC-001 (`#balance-other-currency`): both currencies, nothing converted.
        ui.balanceNotice?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
        ui.balanceRemedy?.let { Muted(it) }
        ui.blocked.forEach { BlockedReasonLine(it.text, it.action, onRemedy, it.advice) }
        ui.statuses?.let { Muted(it) }
        ui.notComparedYet?.let { Muted(it) }
        ui.readAgainNote?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
    }
}

// UC-008 BR-014: Each Bank Transaction line keeps date, payee, amount and Transaction Status on one compact line.
/** One line of a list of Bank Transactions; a tap opens it over the list. Used by the Bank Account and by what waits for a decision. */
@Composable
fun TransactionLineView(line: TransactionLineUi, where: String? = null, onOpen: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onOpen).heightIn(min = 36.dp).padding(vertical = 5.dp), verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(line.date, color = SlussenColors.Text3, fontSize = 11.sp, maxLines = 1, modifier = Modifier.widthIn(min = DATE_WIDTH), style = TextStyle(fontFeatureSettings = "tnum"))
            Text(line.payee, color = SlussenColors.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(line.amount, color = SlussenColors.Text, fontSize = 13.sp, maxLines = 1, style = TextStyle(fontFeatureSettings = "tnum"))
            Text(
                line.status, color = if (line.eligible) SlussenColors.Teal else SlussenColors.Text2, fontSize = 10.sp, lineHeight = 12.sp,
                textAlign = TextAlign.End, modifier = Modifier.widthIn(max = 108.dp),
            )
        }
        listOfNotNull(where, line.reason).joinToString(" · ").ifEmpty { null }?.let {
            Text(it, color = SlussenColors.Text2, fontSize = 11.sp, lineHeight = 14.sp, modifier = Modifier.padding(start = DATE_WIDTH + 8.dp))
        }
    }
}

/** The room a day takes ("10-14"), so that payees and explanations stand in one column. */
private val DATE_WIDTH = 32.dp

/** One line over its list (`review-decision.html#possible-import`): what it is, its Review Decision, then its details. */
@Composable
fun TransactionOverlay(sheet: TransactionSheetUi, onClose: () -> Unit, onTransfer: (Long) -> Unit, actions: ReviewActions) = OverlaySheet(onClose, sheet.canLeave) {
    Text(sheet.title, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    Muted(sheet.subtitle)
    // NFR-023: a Review Decision that could not be read is said here.
    sheet.reviewNotRead?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
    sheet.review?.let {
        ReviewPart(it, actions)
        HorizontalDivider(color = SlussenColors.Line, modifier = Modifier.padding(vertical = 6.dp))
    }
    sheet.details.forEach { detail ->
        Text(detail.name, color = SlussenColors.Text3, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        Text(detail.text, color = SlussenColors.Text, fontSize = 12.sp)
    }
    // Step 1 of UC-005: from a Transfer Leg to its Transfer, with both sides.
    sheet.transferLeg?.let { leg -> InlineAction(slussen.app.ui.transfers.TransfersTexts.OPEN_ITS_TRANSFER, { onTransfer(leg) }, enabled = sheet.canLeave) }
    Muted(sheet.review?.closing ?: sheet.closing)
    TextButton(onClick = onClose, enabled = sheet.canLeave) { Text("Close") }
}

/**
 * UC-004 (`review-decision.html`): why it is doubtful, its Transfer, the current decision or the lock, and the choices
 * with what each does, each stored with one tap (BR-010); the Budget App Transactions Already Present can name; and at the
 * control what it is doing and why it was refused (NFR-023). While a decision is on its way no control takes a second tap.
 */
@Composable
private fun ReviewPart(review: ReviewUi, actions: ReviewActions) {
    review.lines.forEach { line ->
        Text(line.name, color = SlussenColors.Text3, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        Text(line.text, color = if (line.name == "Locked") SlussenColors.Amber else SlussenColors.Text, fontSize = 12.sp)
    }
    val chooser = review.chooser
    if (chooser != null) {
        Text(chooser.question, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
        // UC-004 BR-010: Selecting a chosen Budget App Transaction in the picker stores the decision immediately.
        chooser.options.forEach { option -> ChoiceView(option.text, null, review.enabled) { actions.onChooseTransaction(option.reference) } }
        TextButton(onClick = actions.onCancelChoosing, enabled = review.enabled) { Text("Back to the choices") }
    } else {
        review.choices.forEach { choice -> ChoiceView(choice.title, choice.effect, review.enabled) { choice.choice?.let(actions.onChoose) } }
        review.split?.let { ChoiceView(it.title, it.effect, review.enabled, actions.onSplit) }
        // A13 of UC-004: the answers for a send that cannot be retried, and withdrawing one, each only where offered.
        review.unknownOutcome?.let { unknown ->
            unknown.itIsIn?.let { ChoiceView(it, null, review.enabled) { actions.onUnknownOutcome(true) } }
            unknown.itIsNot?.let { ChoiceView(it, null, review.enabled) { actions.onUnknownOutcome(false) } }
            unknown.withdraw?.let { ChoiceView(it, null, review.enabled, actions.onWithdraw) }
        }
        review.clear?.let { ChoiceView(it.title, it.effect, review.enabled, actions.onClear) }
    }
    // NFR-023: the state of the control before anything is stored, and its answer, in the same place.
    review.pending?.let { Text(it, color = SlussenColors.Text2, fontSize = 12.sp) }
    review.answer?.let { Text(it, color = SlussenColors.Amber, fontSize = 12.sp) }
}

/** UC-008 BR-014: what the Bank Account is, and "What the statuses mean", over the list. */
@Composable
private fun InfoOverlay(sheet: StatusesSheetUi, onClose: () -> Unit) = OverlaySheet(onClose) {
    sheet.about.forEach { Text(it, color = SlussenColors.Text, fontSize = 12.sp) }
    Text(BankAccountTexts.WHAT_THE_STATUSES_MEAN, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.padding(top = 10.dp))
    Muted(sheet.subtitle)
    Muted(sheet.intro)
    sheet.statuses.forEach { status ->
        Text(status.status, color = SlussenColors.Text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        Text(status.meaning, color = SlussenColors.Text2, fontSize = 12.sp)
        Text("Now: ${status.now}", color = SlussenColors.Text3, fontSize = 11.sp)
    }
    Muted(sheet.closing)
    TextButton(onClick = onClose) { Text("Close") }
}
