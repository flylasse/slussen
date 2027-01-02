package slussen.app.ui.decisions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import slussen.app.ui.UiServices
import slussen.app.ui.bankaccount.BankAccountTexts
import slussen.app.ui.bankaccount.TransactionLineUi
import slussen.core.comparison.EligibleTransactions
import slussen.core.port.TransactionStatus
import slussen.core.status.BankAccountTransactionsView
import slussen.core.status.TransactionKey
import slussen.core.status.TransactionLine

/** One Bank Transaction of the list, with the Bank Account it belongs to; [waits] until it is decided. */
data class DecisionLineUi(val line: TransactionLineUi, val bankAccountId: Long, val bankAccountName: String, val waits: Boolean)

/** What waits for the Operator's decision in one Budget (UC-005 BR-017). */
data class DecisionsUi(val subtitle: String, val lines: List<DecisionLineUi>, val nothingWaits: String?)

/** What the screen shows, and a failure to read it (NFR-023). */
data class DecisionsState(val ui: DecisionsUi?, val failure: String?)

// UC-005 BR-017: The Budget's unified "Waiting for your decision" list brings together doubtful Bank Transactions and Guessed Transfers of that Budget.
/**
 * The unified decision list of the Budget [budgetId], from stored data only (UC-008 BR-001), newest first. One decided
 * while the list is open stays where it was with its new Transaction Status (UC-004 step 9, UC-005 step 7) until the
 * list is opened again.
 */
class DecisionsViewModel(private val services: UiServices, private val budgetId: Long) : ViewModel() {
    private val mutableState = MutableStateFlow(DecisionsState(ui = null, failure = null))
    val state: StateFlow<DecisionsState> = mutableState

    /** What has waited since the list was opened. */
    private val listed = mutableSetOf<TransactionKey>()

    init {
        viewModelScope.launch {
            // NFR-023: when an operation ends, whichever screen started it, the stored statuses it changed are shown again.
            services.ended.drop(1).collect { if (mutableState.value.ui != null) reload() }
        }
    }

    /** Opens the list; [returning] with back keeps what was decided on it in its place. */
    fun load(returning: Boolean = false) {
        if (!returning) listed.clear()
        viewModelScope.launch { reload() }
    }

    private suspend fun reload() {
        mutableState.value = try {
            DecisionsState(read(), failure = null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            mutableState.value.copy(failure = NOT_READ)
        }
    }

    private suspend fun read(): DecisionsUi {
        val workspace = services.status.workspace(budgetId)
        // UC-008 BR-003: A Bank Transaction that is Outcome Unknown and waits is counted in the Budget of its Sent Record's Budget Account, also when its Bank Account is mapped elsewhere now.
        val unknown = services.uploads?.unknownSendCounts().orEmpty().filter { it.budgetId == budgetId && !it.eligible }.map { it.storedBankTransaction }.toSet()
        val own = workspace.bankAccounts.map { it.bankAccountId }.toSet()
        val views = (own + workspace.sentBeforeTheMove.map { it.bankAccountId }).map { services.bankAccountTransactions.of(it) }
        fun waits(view: BankAccountTransactionsView, line: TransactionLine): Boolean =
            if (line.status == TransactionStatus.OutcomeUnknown) line.key.id in unknown else view.bankAccountId in own && EligibleTransactions.waitsForDecision(line.status)
        val lines = views.flatMap { view -> view.weeks.flatMap { it.lines }.map { view to it } }
        lines.forEach { (view, line) -> if (waits(view, line)) listed += line.key }
        val formats = services.formats
        val today = formats.today(services.clock.instant())
        val shown = lines.filter { (_, line) -> line.key in listed }
            .sortedWith(compareByDescending<Pair<BankAccountTransactionsView, TransactionLine>> { it.second.bookedDate }.thenBy { it.second.key.id })
            .map { (view, line) ->
                DecisionLineUi(
                    TransactionLineUi(
                        line.key, BankAccountTexts.date(line, formats, today), BankAccountTexts.payee(line), BankAccountTexts.listReason(line, view, formats, today),
                        BankAccountTexts.amount(line.amount, formats), BankAccountTexts.status(line), line.eligible, BankAccountTexts.opensTransfer(line),
                    ),
                    view.bankAccountId, view.name, waits(view, line),
                )
            }
        return DecisionsUi("${workspace.summary.name} · ${shown.count { it.waits }}", shown, NOTHING_WAITS.takeIf { shown.none { it.waits } })
    }

    companion object {
        const val NOT_READ = "What waits for your decision could not be read from this device; nothing was changed. Open the list again to see it."
        const val NOTHING_WAITS = "Nothing waits for your decision."
    }
}
