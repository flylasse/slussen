package slussen.app.ui.decisions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.first
import slussen.app.ui.UiServices
import slussen.app.ui.bankaccount.BankAccountViewModel
import slussen.app.ui.bankaccount.TransactionOverlay
import slussen.app.ui.bankaccount.reviewActionsOf
import slussen.app.ui.transfers.TransferOverlay
import slussen.app.ui.transfers.TransfersViewModel
import slussen.app.ui.transfers.transferDecisionActionsOf
import slussen.core.status.TransactionKey

/** What the Operator opened to decide on from a list: a Bank Transaction, or the Transfer of one. */
sealed interface OpenDecision {
    /** UC-004: the Review Decision of the line [key] of the Bank Account [bankAccountId]. */
    data class Review(val key: TransactionKey, val bankAccountId: Long) : OpenDecision

    /** UC-005: the Transfer of the Bank Transaction [leg] in the Budget [budgetId]. */
    data class OfTransfer(val leg: Long, val budgetId: Long) : OpenDecision
}

// UC-004 BR-010: Slussen presents the Review Decision in an overlay over whichever list the Operator is working in and preserves the list's scroll position.
/**
 * The decision on [opened] over the list the Operator is on, whichever that is: the list stays composed underneath.
 * [onDone] ends it, with the answer of a decision stored, or null when it was closed without one.
 */
@Composable
fun DecisionOverlay(opened: OpenDecision, services: UiServices, onInstead: (OpenDecision) -> Unit, onDone: (String?) -> Unit, onAccountMappings: () -> Unit) = when (opened) {
    is OpenDecision.Review -> Review(opened, services, onInstead, onDone)
    is OpenDecision.OfTransfer -> OfTransfer(opened, services, onInstead, onDone, onAccountMappings)
}

@Composable
private fun Review(opened: OpenDecision.Review, services: UiServices, onInstead: (OpenDecision) -> Unit, onDone: (String?) -> Unit) {
    val vm: BankAccountViewModel = viewModel(key = "decide-${opened.bankAccountId}") { BankAccountViewModel(services, opened.bankAccountId) }
    LaunchedEffect(opened) {
        vm.load(opened.key)
        // Stored, no longer listed or not readable: the overlay goes and the list says why.
        val ended = vm.state.first { it.ui?.sheet == null && (it.answer ?: it.failure) != null }
        onDone(ended.answer ?: ended.failure)
    }
    DisposableEffect(opened) { onDispose { vm.close() } }
    val ui = vm.state.collectAsState().value.ui
    ui?.sheet?.let { sheet ->
        TransactionOverlay(
            sheet,
            onClose = { vm.close(); onDone(null) },
            onTransfer = { leg -> vm.budgetId()?.let { onInstead(OpenDecision.OfTransfer(leg, it)) } },
            actions = reviewActionsOf(vm),
        )
    }
}

@Composable
private fun OfTransfer(opened: OpenDecision.OfTransfer, services: UiServices, onInstead: (OpenDecision) -> Unit, onDone: (String?) -> Unit, onAccountMappings: () -> Unit) {
    val vm: TransfersViewModel = viewModel(key = "decide-transfers-${opened.budgetId}") { TransfersViewModel(services, opened.budgetId) }
    LaunchedEffect(opened) {
        vm.load(opened.leg)
        val ended = vm.state.first { it.ui?.sheet == null && (it.ui?.answer ?: it.ui?.notListed ?: it.failure) != null }
        onDone(ended.ui?.answer ?: ended.ui?.notListed ?: ended.failure)
    }
    DisposableEffect(opened) { onDispose { vm.close() } }
    vm.state.collectAsState().value.ui?.sheet?.let { sheet ->
        TransferOverlay(
            sheet,
            onClose = { vm.close(); onDone(null) },
            onOpen = vm::open,
            actions = transferDecisionActionsOf(
                vm,
                onReviewLeg = { leg -> onInstead(OpenDecision.Review(TransactionKey(unreadable = false, id = leg.storedBankTransaction), leg.bankAccountId)) },
                onAccountMappings = onAccountMappings,
            ),
        )
    }
}
