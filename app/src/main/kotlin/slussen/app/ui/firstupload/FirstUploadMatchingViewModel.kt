package slussen.app.ui.firstupload

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import slussen.app.ui.Formats
import slussen.app.ui.Texts
import slussen.app.ui.UiServices
import slussen.app.ui.components.FirstUploadMatchingUi
import slussen.core.firstupload.BudgetCompared
import slussen.core.firstupload.CompareOutcome
import slussen.core.firstupload.ConfirmOutcome
import slussen.core.firstupload.FirstUploadMatchingStep
import slussen.core.port.FirstUploadMatchingCause

/** A step's button on the First Upload Matching screen: its text, whether it can be pressed, and whether it runs now. */
data class StepButtonUi(val text: String, val enabled: Boolean, val running: Boolean)

/** UC-008 A9 step 2: one served Budget's result, and the Budget it opens for its Transaction Statuses. */
data class BudgetComparedUi(val budgetId: Long, val name: String, val line: String)

/**
 * The First Upload Matching screen (UC-008 A9, `first-upload-matching.html`): [subtitle] names the cause of each open
 * one, [notice] shows the Blocked Reason with the explanation and the reason lines in the tone of BR-009; step 1 is the
 * Comparison ([compareLine], [compareButton]), step 2 the result of each Budget ([budgets]), step 3 the confirmation
 * ([statement], [confirmButton], [confirmLine]). [closed] says that none is open, or that the Operator just confirmed it.
 * [budgetAppName] is the name the Budget App's part declares (C-010).
 */
data class FirstUploadMatchingScreenUi(
    val budgetAppName: String,
    val subtitle: String?,
    val notice: FirstUploadMatchingUi?,
    val compareLine: String?,
    val compareButton: StepButtonUi,
    val budgets: List<BudgetComparedUi>,
    val statement: String?,
    val confirmButton: StepButtonUi,
    val confirmLine: String?,
    val closed: String?,
)

/**
 * UC-008 A9: First Upload Matching, reached from the action "Start First Upload Matching" of the Overview and of every
 * Budget. Each action shows its state at its own control before it sends anything and its answer in the same place; a
 * failure is an answer, never a crash (NFR-023). Cancel leaves the screen and stores nothing (A9 step 3).
 */
class FirstUploadMatchingViewModel(private val services: UiServices) : ViewModel() {
    private val mutableState = MutableStateFlow<FirstUploadMatchingScreenUi?>(null)
    val state: StateFlow<FirstUploadMatchingScreenUi?> = mutableState

    /** NFR-023: why the screen could not be shown, with the next action, while its stored data cannot be read. */
    private val mutableNotOpened = MutableStateFlow<String?>(null)
    val notOpened: StateFlow<String?> = mutableNotOpened

    private val app = services.budgetAppName
    private val formats: Formats = services.formats

    /** Shows where First Upload Matching stands, from stored data only (UC-008 BR-001). */
    fun load() {
        viewModelScope.launch {
            try {
                mutableState.value = shown(step())
                mutableNotOpened.value = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (mutableState.value == null) mutableNotOpened.value = NOT_OPENED
            }
        }
    }

    private suspend fun step(): FirstUploadMatchingStep = services.firstUploadMatching?.step() ?: FirstUploadMatchingStep.NoneOpen

    /** A9 steps 1-2: Compare now, which reads every Budget the Budget App lists; its state at once, then its answer. */
    fun compare() {
        val current = mutableState.value ?: return
        val start = services.firstUploadMatching ?: return
        if (!current.compareButton.enabled) return
        mutableState.value = current.copy(
            compareLine = "Comparing every Budget with $app…",
            compareButton = StepButtonUi(COMPARING, enabled = false, running = true),
            confirmButton = current.confirmButton.copy(enabled = false),
            confirmLine = null,
        )
        viewModelScope.launch {
            val answer: String? = when (val outcome = start.compare()) {
                is CompareOutcome.Compared -> null
                // A9 step 1: when the Budget App cannot be read, First Upload Matching stays open.
                is CompareOutcome.NotEveryBudgetRead ->
                    "$app could not be read for ${outcome.notRead.joinToString(", ").ifEmpty { "every Budget it lists" }} · " +
                        "First Upload Matching stays open · try again later"
                CompareOutcome.CredentialsMissing -> "Not compared: credentials of $app missing · enter them in Settings · First Upload Matching stays open"
                CompareOutcome.CredentialsRefused -> "Not compared: credentials refused · enter them again in Settings · First Upload Matching stays open"
                is CompareOutcome.Unavailable -> "Not compared: ${Texts.refusal(outcome.reason)}"
                CompareOutcome.NotStored -> NOT_COMPARED_STORAGE
            }
            showAgain(compareAnswer = answer)
        }
    }

    /** A9 steps 3-4: the Operator confirms; its state at once, then the answer, or First Upload Matching closed. */
    fun confirm() {
        val current = mutableState.value ?: return
        val start = services.firstUploadMatching ?: return
        if (!current.confirmButton.enabled) return
        mutableState.value = current.copy(
            confirmButton = StepButtonUi(CONFIRMING, enabled = false, running = true),
            compareButton = current.compareButton.copy(enabled = false),
            confirmLine = null,
        )
        viewModelScope.launch {
            val answer: String? = when (val outcome = start.confirm()) {
                is ConfirmOutcome.Confirmed -> {
                    mutableState.value = closed(CONFIRMED)
                    return@launch
                }
                ConfirmOutcome.NoneOpen -> {
                    mutableState.value = closed(NONE_OPEN)
                    return@launch
                }
                ConfirmOutcome.NotCompared -> "Not confirmed: compare with $app first · First Upload Matching stays open"
                is ConfirmOutcome.Unavailable -> "Not confirmed: ${Texts.refusal(outcome.reason)}"
                ConfirmOutcome.NotStored -> "Not confirmed: the confirmation could not be stored; First Upload Matching stays open. Try again."
            }
            showAgain(confirmAnswer = answer)
        }
    }

    /** The stored state again after an action, with [compareAnswer] or [confirmAnswer] at its control. */
    private suspend fun showAgain(compareAnswer: String? = null, confirmAnswer: String? = null) {
        val step = try {
            step()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            null
        }
        val shown = step?.let(::shown) ?: mutableState.value?.copy(
            compareButton = StepButtonUi(COMPARE_NOW, enabled = true, running = false),
            confirmButton = StepButtonUi(CONFIRM, enabled = false, running = false),
        ) ?: return
        mutableState.value = shown.copy(
            compareLine = if (step == null) NOT_COMPARED_STORAGE else compareAnswer ?: shown.compareLine,
            confirmLine = confirmAnswer ?: shown.confirmLine,
        )
    }

    private fun shown(step: FirstUploadMatchingStep): FirstUploadMatchingScreenUi = when (step) {
        FirstUploadMatchingStep.NoneOpen -> closed(NONE_OPEN)
        is FirstUploadMatchingStep.AwaitsComparison -> FirstUploadMatchingScreenUi(
            budgetAppName = app,
            subtitle = subtitle(step.notice.causes),
            notice = Texts.firstUploadMatching(step.notice, app),
            compareLine = "Not done since First Upload Matching started.",
            compareButton = StepButtonUi(COMPARE_NOW, enabled = true, running = false),
            budgets = emptyList(),
            statement = null,
            confirmButton = StepButtonUi(CONFIRM, enabled = false, running = false),
            confirmLine = "Available after step 1.",
            closed = null,
        )
        // A9 of UC-008: Slussen shows the result, the Transaction Statuses of every Budget with every Bank Transaction the Budget App already holds marked, and asks the Operator to confirm that they have looked at it and checked the Budget App.
        is FirstUploadMatchingStep.ToConfirm -> FirstUploadMatchingScreenUi(
            budgetAppName = app,
            subtitle = subtitle(step.notice.causes),
            notice = Texts.firstUploadMatching(step.notice, app),
            compareLine = "Compared with every Budget $app lists at ${formats.time(step.comparedAt)}.",
            compareButton = StepButtonUi(COMPARE_AGAIN, enabled = true, running = false),
            budgets = step.budgets.map(::line),
            statement = "I have looked at the result and checked $app.",
            confirmButton = StepButtonUi(CONFIRM, enabled = true, running = false),
            confirmLine = null,
            closed = null,
        )
    }

    private fun line(budget: BudgetCompared) = BudgetComparedUi(
        budget.budgetId,
        budget.name,
        (budget.readAt?.let { "Read ${formats.time(it)}" } ?: "Not read") +
            " · already in $app ${budget.alreadyInBudgetApp} · Eligible ${budget.eligible} · waiting for a decision ${budget.waitingForDecision}",
    )

    private fun closed(text: String) = FirstUploadMatchingScreenUi(
        budgetAppName = app,
        subtitle = null,
        notice = null,
        compareLine = null,
        compareButton = StepButtonUi(COMPARE_NOW, enabled = false, running = false),
        budgets = emptyList(),
        statement = null,
        confirmButton = StepButtonUi(CONFIRM, enabled = false, running = false),
        confirmLine = null,
        closed = text,
    )

    /** `first-upload-matching.html`: the screen's subtitle names what Slussen started from, each cause once. */
    private fun subtitle(causes: List<FirstUploadMatchingCause>): String = causes.joinToString(" · ") { cause ->
        when (cause) {
            FirstUploadMatchingCause.NewInstallation -> "New installation"
            FirstUploadMatchingCause.RestoredBackup -> "Restored from a backup"
            FirstUploadMatchingCause.LastGoodCopy -> "Started from the last good copy"
        }
    }

    private companion object {
        const val COMPARE_NOW = "Compare now"
        const val COMPARE_AGAIN = "Compare again"
        const val COMPARING = "Comparing…"
        const val CONFIRM = "Confirm First Upload Matching"
        const val CONFIRMING = "Confirming…"
        const val CONFIRMED = "First Upload Matching confirmed · Uploads available again"
        const val NONE_OPEN = "No First Upload Matching is open · Uploads do not wait for it"
        const val NOT_COMPARED_STORAGE =
            "Not compared: Slussen could not use the data stored on this device; First Upload Matching stays open. Try again."
        const val NOT_OPENED =
            "First Upload Matching could not be shown: the data stored on this device could not be read, and nothing was changed. Tap Try again."
    }
}
