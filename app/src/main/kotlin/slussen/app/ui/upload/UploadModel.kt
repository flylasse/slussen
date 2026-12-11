package slussen.app.ui.upload

import slussen.app.ui.components.FirstUploadMatchingUi
import slussen.core.status.TransactionKey

/**
 * "Review Upload Plan" on a Budget tab or a Bank Account screen (UC-006 step 1, `budget.html`): its words with the count
 * of Eligible Transactions, and the Budget and Bank Account it prepares a plan for.
 */
data class UploadEntryUi(val text: String, val budgetId: Long, val budgetName: String, val bankAccountId: Long? = null)

/** One button of the Upload screens: its text, whether it can be pressed, and whether its action runs now. */
data class UploadButtonUi(val text: String, val enabled: Boolean, val running: Boolean = false)

/** An action an Upload screen offers after an answer (UC-006 A5, A6, A13 to A15; UC-014; UC-003). */
enum class UploadAction(val title: String) {
    /** Ask for an Upload Plan again: a new one is prepared from the current data (BR-019). */
    ReviewAgain("Review Upload Plan again"),

    /** A15: ask again after a read that failed. */
    TryAgain("Try again"),

    /** A14 and a Comparison not finished (ADR-007 §3a): the read of the Budget App and its Comparison, then the plan again. */
    ReadAndCompare("Read and compare"),

    /** A6, A15, UC-014 BR-005: the Blocked Reason "credentials refused" or missing, removed by entering them again. */
    EnterCredentials("Enter credentials"),

    /** A13, UC-008 A9. */
    StartFirstUploadMatching("Start First Upload Matching"),

    /** A5: back to the review of the Budget. */
    ReviewBudget("Review the Budget"),

    /** UC-008 BR-006: a Budget Account no longer listed is removed by moving the Account Mapping (UC-009 A8). */
    AccountMappings("Move the Account Mapping"),

    /** BR-019: the outcome read back from what is stored, when this process could not tell it. */
    ShowOutcome("Show the Upload outcome"),
}

/** One transaction of the plan under its Budget Account header (`upload-plan.html#awaiting`). */
data class PlanLineUi(
    val date: String,
    val payee: String,
    /** The other Budget Account of a linked transfer, a resend, what is shortened; null when there is nothing to add. */
    val detail: String?,
    val amount: String,
    val chip: String,
)

/** One Budget Account of the plan with its transactions (`upload-plan.html#awaiting`). */
data class PlanGroupUi(val name: String, val count: Int, val net: String, val transactions: List<PlanLineUi>)

/** One Transfer Counterpart the plan marks Cleared (`upload-plan.html#counterparts`). */
data class CounterpartLineUi(val text: String, val amount: String?)

/**
 * One Bank Transaction of the plan's scope that waits for the Operator's decision and stays out of the plan; tapping it
 * opens its Review Decision, or its Transfer Decision for a Transfer Leg of a Guessed Transfer (UC-006 A3).
 */
data class WaitingLineUi(
    val key: TransactionKey,
    val bankAccountId: Long,
    val date: String,
    val payee: String,
    val amount: String,
    val status: String,
    /** True for a Transfer Leg of a Guessed Transfer, decided by a Transfer Decision. */
    val transferDecision: Boolean,
)

/** The Upload Plan as the Operator confirms it (UC-006 step 3, BR-002, BR-016; `upload-plan.html#awaiting`). */
data class PlanUi(
    val planId: Long,
    val title: String,
    /** A3: the plan was rebuilt after a changed decision, with its new expiry; null for a plan as first prepared. */
    val rebuilt: String?,
    val inflow: String,
    val outflow: String,
    val net: String,
    /** The counts, each a number with what it counts. */
    val counts: List<Pair<String, String>>,
    /** The Budget and its Budget Accounts, or the Bank Account and its Budget Account. */
    val scope: String,
    /** BR-016: whether the transactions arrive Cleared. */
    val cleared: String,
    val counterparts: String,
    val expiry: String,
    val groups: List<PlanGroupUi>,
    val counterpartLines: List<CounterpartLineUi>,
    val waitingTitle: String?,
    val waiting: List<WaitingLineUi>,
    /** What the Operator should know before confirming: a resend, a shortened text, the approval in the Budget App. */
    val notes: List<String>,
    val footer: String,
)

/** The outcome of one transaction in its Budget Account (UC-006 step 13, A8, A9). */
data class OutcomeItemUi(val text: String, val amount: String, val result: String, val reason: String?)

/**
 * One Budget Account of the outcome: its tallies in words that are true, the net of what was written in it (null when
 * nothing was), and each transaction that was not written or was written otherwise than planned (A10, not stored).
 */
data class OutcomeGroupUi(val name: String, val tallies: List<String>, val items: List<OutcomeItemUi>, val net: String? = null)

/** What the Upload came to (UC-006 step 13; `upload-outcome.html`), in this process or read back from what is stored. */
data class OutcomeUi(
    val title: String,
    /** The read back's "confirmed 14:40" ("prepared" for a plan of clearings alone); null in the process that wrote it. */
    val subtitle: String?,
    val writtenIn: String?,
    val writtenOut: String?,
    val groups: List<OutcomeGroupUi>,
    /** The Transfer Counterparts the plan stated: their tallies and the ones left uncleared. */
    val counterparts: OutcomeGroupUi?,
    val notes: List<String>,
    val actions: List<UploadAction>,
    val readBack: Boolean,
)

/** Where the Upload of one Budget, or of one Bank Account, stands on its screen (UC-006). */
sealed interface UploadStage {
    /** Step 2 (`#reading`): the Budget is read and compared before any plan exists; nothing is paused yet. */
    data class Reading(val steps: List<String>) : UploadStage

    /** A1, A13 to A15 and every other refusal: no Upload Plan, nothing written. */
    data class NoPlan(
        val headline: String,
        val detail: String?,
        val actions: List<UploadAction>,
        /** A13: the explanation of First Upload Matching and the reason line of its cause, in its tone. */
        val firstUploadMatching: FirstUploadMatchingUi? = null,
    ) : UploadStage

    /**
     * Steps 3 and 4: the plan awaits confirmation; [confirm] beside [cancel] confirms the plan with its sums as shown
     * (`upload-plan.html#awaiting`). A second tap is stopped by the writing that the first starts.
     */
    data class Awaiting(
        val plan: PlanUi,
        val confirm: UploadButtonUi,
        val cancel: UploadButtonUi,
        val answer: String?,
    ) : UploadStage

    /** Steps 5 to 12 (`#writing`): the confirmed plan is written; leaving no longer cancels it (BR-019). */
    data class Writing(val steps: List<String>, val note: String) : UploadStage

    /** A2, A4 to A7: the plan ended with nothing written. */
    data class Ended(val headline: String, val detail: String?, val actions: List<UploadAction>) : UploadStage

    /** Step 13. */
    data class Outcome(val outcome: OutcomeUi) : UploadStage
}

/** The Upload screen of the Budget [budgetId], or of its Bank Account [bankAccountId]. */
data class UploadUi(val budgetId: Long, val bankAccountId: Long?, val title: String, val stage: UploadStage)
