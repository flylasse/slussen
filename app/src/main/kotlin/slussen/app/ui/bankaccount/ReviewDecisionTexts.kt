package slussen.app.ui.bankaccount

import slussen.app.ui.Formats
import slussen.app.ui.Texts
import slussen.core.operation.OperationRefusal
import slussen.core.operation.RunningOperation
import slussen.core.port.ReviewChoice
import slussen.core.port.TransactionStatus
import slussen.core.port.TransferDecision
import slussen.core.port.UnreadableTransactionStatus
import slussen.core.review.NoLongerHolds
import slussen.core.review.ResemblingImport
import slussen.core.review.ReviewOutcome
import slussen.core.review.ReviewSheet
import slussen.core.review.TransferOfLeg
import slussen.core.review.Undecidable
import slussen.core.review.UnreadableOutcome
import slussen.core.review.UnreadableSheet

/**
 * The texts of the Review Decision sheet (UC-004; `docs/mockups/review-decision.html`), in Slussen's glossary terms:
 * why a Bank Transaction is doubtful, what each choice of its Transaction Status does, the current decision, the lock,
 * and every answer of the core at the control that asked. Nothing here is uploaded: the decision decides what a later
 * Upload Plan holds.
 */
object ReviewDecisionTexts {
    /** NFR-023: the Review Decision of the opened line could not be read; said in the sheet, never a crash. */
    const val NOT_READ = "The Review Decision stored on this device could not be read; nothing was changed. Close the line and open it again to decide."

    /** NFR-023: why the sheet cannot be left while its decision is on its way. */
    const val STAYS_OPEN = "This stays open until it is stored."

    /** The closing line of the Review Decision part. */
    const val CLOSING = "A Review Decision can be changed until the Bank Transaction is uploaded, and each one is recorded in the Decision Journal."

    /** NFR-023: the answer when the stored data could not be read or written; nothing changed. */
    const val NOT_STORED = "Not stored: Slussen could not use the data stored on this device; nothing was changed · try again"

    /** The words of [choice]: Already Present goes on to a picker only when more than one Import resembles the Bank Transaction. */
    fun choiceTitle(choice: ReviewChoice, sheet: ReviewSheet): String =
        if (choice == ReviewChoice.AlreadyPresent && sheet.resembling.size > 1) "${choice.text}…" else choice.text

    /** UC-004 step 2, A3: Already Present with the single Import that resembles it, which one tap names. */
    private fun onlyOne(sheet: ReviewSheet, formats: Formats): String? = sheet.resembling.singleOrNull()?.let { "The same as ${resembling(it, formats)}." }

    /** UC-005 A1, A9 step 2: splitting its Transfer, beside the choices of the Transfer Leg. */
    const val SPLIT = "Split"
    const val SPLIT_EFFECT = "Each Transfer Leg is then decided and compared as an ordinary Bank Transaction."

    // UC-004 BR-009: On a doubtful Transfer Leg the decision decides its whole Transfer, unless it is split; while the Transfer is held back the decision releases nothing.
    /**
     * What [choice] does, as the sheet says it beside the choice (`#possible-import`, `#needs-review`, `#transfer-leg`,
     * `#outcome-unknown`): from the core's own answer whether the decision decides the whole Transfer and whether the
     * Operator holds that Transfer back (S-B-17); the choices themselves are the core's.
     */
    fun effect(choice: ReviewChoice, sheet: ReviewSheet, budgetAppName: String, formats: Formats): String {
        val whole = sheet.transfer?.decidesWholeTransfer == true
        val held = whole && sheet.transfer?.decision == TransferDecision.Held
        val replaces = sheet.decision != null
        val unknown = sheet.statusWithoutDecision == TransactionStatus.OutcomeUnknown
        val text = when (choice) {
            ReviewChoice.AlreadyPresent -> when {
                held -> "The whole Transfer counts as already in $budgetAppName; it stays held back until you change that Transfer Decision."
                whole -> "The whole Transfer counts as already in $budgetAppName; neither side is proposed for an Upload Plan."
                sheet.decision?.noLongerHolds != null && sheet.resembling.size != 1 -> "Choose another Budget App Transaction; it is then Already In Budget App and never sent."
                sheet.resembling.size == 1 -> "It is then Already In Budget App and never sent."
                else -> "Pick the same Budget App Transaction; it is then Already In Budget App and never sent."
            }
            ReviewChoice.ImportAnyway -> when {
                held -> "This Transfer Leg stays in no Upload Plan while you hold its Transfer back; this decision applies once you change that Transfer Decision."
                whole -> "This Transfer Leg rejoins its Transfer, which is then eligible as one linked transfer."
                // UC-004 BR-008: an unknown outcome is sent again under the same Import Identifier; the Operator checks the Budget App first.
                unknown -> "Sent again in a later Upload Plan under the same Import Identifier; check $budgetAppName first."
                else -> "Eligible for a later Upload Plan as a new transaction."
            }
            ReviewChoice.Defer -> when {
                held -> "Deferred; its Transfer stays held back as well until you change that Transfer Decision."
                whole -> "The whole Transfer is held back until you change it."
                unknown -> "Held back, still Outcome Unknown, until you change it."
                else -> "Held back, Deferred, until you change it."
            }
            ReviewChoice.ReUpload -> reUpload(sheet)
        }
        val what = if (replaces) "Replace the decision: ${text.replaceFirstChar { it.lowercase() }}" else text
        return if (choice == ReviewChoice.AlreadyPresent) listOfNotNull(onlyOne(sheet, formats), what).joinToString(" ") else what
    }

    // UC-004 BR-003: Re-upload is chosen per Bank Transaction, is off by default, and sends it only inside the Upload Window.
    /**
     * What Re-upload does (`#reupload`, `#reupload-merged`, `#no-longer-holds`). On a Transfer Leg that is Decision No
     * Longer Holds it lets the Transfer Leg rejoin its Transfer (UC-005 BR-013); one that is Deleted or Merged In Budget
     * App is sent as a new transaction of its own Budget Account, not as a linked transfer (UC-004 BR-009).
     */
    private fun reUpload(sheet: ReviewSheet): String {
        val leg = sheet.transfer?.decidesWholeTransfer == true
        val deletedOrMerged = sheet.statusWithoutDecision == TransactionStatus.DeletedInBudgetApp || sheet.statusWithoutDecision == TransactionStatus.MergedInBudgetApp
        // UC-003 BR-004: one not found may only have had its date moved outside the read period; a Re-upload would then put it in twice.
        val check = if (sheet.statusWithoutDecision == TransactionStatus.DeletedInBudgetApp) " $CHECK_FIRST" else ""
        return when {
            leg && !deletedOrMerged -> "This Transfer Leg rejoins its Transfer."
            sheet.transfer != null -> "Sent again as a new transaction of its own Budget Account, not as a linked transfer, inside the Upload Window.$check"
            else -> "Sent again as a new transaction under a new Import Identifier, inside the Upload Window.$check"
        }
    }

    /** The warning of a Re-upload of one not found: it may still be there under another date (S-B-105). */
    private const val CHECK_FIRST = "Check the Budget App first: one still there under another date would be there twice."

    // UC-005 BR-007: While its Transfer is held back, a Re-upload decision a Transfer Leg already has does not make it a New transaction.
    /** A Re-upload decision the core offers no switch for now: kept, sending nothing; held back, the Transfer Decision is changed first. */
    fun reUploadKept(sheet: ReviewSheet): String =
        if (sheet.transfer?.decision == TransferDecision.Held) {
            "Kept, but it sends nothing while you hold its Transfer back; change that Transfer Decision first."
        } else {
            "Kept, but its Transaction Status as stored now offers no Re-upload; it sends nothing until it does."
        }

    /** UC-004 A6, BR-006: clearing gives the status the Comparison gives without a decision. */
    fun clearEffect(sheet: ReviewSheet): String = "Back to Slussen's status: ${sheet.statusWithoutDecision?.text ?: "the one without a decision"}."

    /** The lines of the Review Decision part, before its choices. */
    /**
     * UC-004 A4 step 1 (W4-12): the Bank Transaction of the same Bank Account already sent that this one differs from only in
     * its payee or memo, or only in its date, shown with what the Source may have changed.
     */
    fun lookalike(sent: slussen.core.review.SentLookalike, formats: Formats): String =
        "It differs only in its text or its date from one Slussen already sent: " +
            listOfNotNull(formats.date(sent.bookedDate), sent.payee, sent.memo, formats.difference(sent.amount)).joinToString(" · ") +
            ". A Source that gives no Stable Reference may have delivered that one again with a changed text or date."

    fun itIsIn(budgetAppName: String) = "It is in $budgetAppName"

    const val IT_IS_NOT = "It is not"
    const val WITHDRAW = "Withdraw the answer"

    /** UC-004 A13: the answers offered for a send that cannot be retried, and the withdrawal, or null when none is. */
    fun unknownOutcome(sheet: ReviewSheet, budgetAppName: String): UnknownOutcomeUi? {
        val ui = UnknownOutcomeUi(
            itIsIn = itIsIn(budgetAppName).takeIf { sheet.itIsInOffered },
            itIsNot = IT_IS_NOT.takeIf { sheet.itIsNotOffered },
            withdraw = WITHDRAW.takeIf { sheet.canWithdraw },
        )
        return ui.takeIf { it.itIsIn != null || it.itIsNot != null || it.withdraw != null }
    }

    fun lines(sheet: ReviewSheet, budgetAppName: String, formats: Formats): List<DetailLine> = buildList {
        sheet.undecidable?.let { add(DetailLine("No Review Decision now", undecidable(it, budgetAppName))) }
        // step 2 of UC-004: the reason it is doubtful, as the Bank Account screen gives it.
        sheet.why?.let { add(DetailLine("Why it is doubtful", BankAccountTexts.doubt(it))) }
        // A13 step 1 of UC-004: the send cannot be retried; the Operator looks in the Budget App before deciding.
        if (sheet.cannotBeRetried) {
            add(
                DetailLine(
                    "Outcome Unknown",
                    "Sent to ${sheet.sentToBudgetAccountName?.let { "Budget Account $it" } ?: "a Budget Account"}; $budgetAppName never confirmed " +
                        "whether it arrived, and Slussen cannot send it there again. Look in $budgetAppName before you decide.",
                ),
            )
        }
        // A4 step 1 (W4-12) of UC-004: it may be one already sent, delivered again with a changed text or date.
        sheet.sentLookalike?.let { add(DetailLine("Already sent?", lookalike(it, formats))) }
        sheet.transfer?.let { transfer ->
            add(DetailLine("Its Transfer", transferText(transfer, formats)))
            add(
                DetailLine(
                    "Decides",
                    if (transfer.decidesWholeTransfer) {
                        "This decision decides the whole Transfer."
                    } else {
                        "Its Transfer is split, so this Bank Transaction is decided as an ordinary one."
                    },
                ),
            )
        }
        sheet.decision?.let { decision ->
            val chosen = decision.chosen?.let { " · names ${listOfNotNull(it.payee, formats.date(it.date), formats.difference(it.amount)).joinToString(" ")} in Budget Account ${it.budgetAccountName}" }.orEmpty()
            add(DetailLine("Current Review Decision", "${decision.choice.text}, made ${formats.dateTime(decision.decidedAt)}$chosen"))
            decision.noLongerHolds?.let { add(DetailLine("No longer holds", noLongerHolds(it, budgetAppName))) }
            // UC-004 BR-006: a rule before the decision gives the status; the decision is kept and followed again later.
            val status = sheet.status
            // UC-003 BR-022: this one does not pass with time, so no later following of the decision is promised.
            if (status == TransactionStatus.CashPositionMove) {
                add(DetailLine("Kept", "It is ${status.text}, which is never uploaded, so your decision has no effect. You can clear it."))
            }
            if (status == TransactionStatus.BeforeStartDate || status == TransactionStatus.TooOld || status == TransactionStatus.InTheFuture) {
                add(
                    DetailLine(
                        "Kept",
                        "It is ${status.text}, a rule that comes before your decision. Slussen keeps the decision and follows it again once that rule no longer applies.",
                    ),
                )
            }
        }
        // UC-004 BR-004: A Review Decision is locked while its Bank Transaction is Already In Budget App because Slussen sent it; the sheet says so, with what can be done instead.
        if (sheet.locked) {
            add(
                DetailLine(
                    "Locked",
                    "Locked: $budgetAppName holds this Bank Transaction under its own Import Identifier, so its Review Decision can no longer " +
                        "be changed or cleared. If it should not be there, change or delete it in $budgetAppName; once it is deleted there, it can be re-uploaded here.",
                ),
            )
        }
    }

    private fun transferText(transfer: TransferOfLeg, formats: Formats): String {
        val head = "${transfer.type.text} ${transfer.outflowBudgetAccountName ?: "?"} → ${transfer.inflowBudgetAccountName}, ${formats.amount(transfer.amount)}."
        val other = transfer.otherLeg?.let { " Other Transfer Leg: ${it.bankAccountName}, ${formats.date(it.bookedDate)}, ${formats.difference(it.amount)}." }
            ?: " Its other side has not arrived."
        return head + other
    }

    private fun noLongerHolds(why: NoLongerHolds, budgetAppName: String): String = when (why) {
        NoLongerHolds.NoLongerThere -> "The chosen Budget App Transaction is no longer in $budgetAppName: it was deleted, merged into another one or is not read any more."
        NoLongerHolds.InAnotherBudgetAccount -> "The chosen Budget App Transaction is in another Budget Account now than when you chose it."
        NoLongerHolds.AnotherAmount -> "The chosen Budget App Transaction has another amount now than when you chose it."
        NoLongerHolds.ReasonSinceTheDecision ->
            "This decision was made before Slussen started from data that may lack what it recorded, and $budgetAppName now holds something that may be this transaction. Decide again."
    }

    private fun undecidable(reason: Undecidable, budgetAppName: String): String = when (reason) {
        Undecidable.NotComparedYet -> "It has no Transaction Status yet. Read $budgetAppName again to compare it; then it can be decided."
        Undecidable.BankAccountNotCompared ->
            "Its Bank Account is not mapped into a Budget Slussen serves, or is a Retired Account, so it is not compared. Map or restore it in Account Mappings."
        Undecidable.PeriodReadOwed ->
            "Its Budget owes a read of $budgetAppName: Slussen's copy of $budgetAppName does not cover the whole read period. Read " +
                "$budgetAppName again on the Budget's tab or the Overview; then it can be decided."
        Undecidable.FirstUploadMatchingNotCompared ->
            "First Upload Matching has not compared with $budgetAppName yet, so the reasons to decide on are not shown yet. Read " +
                "$budgetAppName again; then it can be decided."
    }

    /** One resembling Import, as the list of step 4 shows it (BR-002): payee, amount, date, Budget Account. */
    fun resembling(resembling: ResemblingImport, formats: Formats): String =
        listOfNotNull(resembling.payee, formats.amount(resembling.amount)).joinToString(" · ") +
            " · ${formats.date(resembling.date)} · Budget Account ${resembling.budgetAccountName} · Other Import Path"

    /** NFR-023: what the control shows from the tap on, before anything is stored: that it stores, or what it waits for. */
    fun pending(what: String, running: RunningOperation?): String =
        running?.let { "$what · waits for: ${Texts.operation(it)}" } ?: "$what · storing…"

    fun refusal(reason: OperationRefusal): String = when (reason) {
        OperationRefusal.UploadPlanAwaitingConfirmation -> "Not stored: unavailable while an Upload Plan awaits confirmation. Confirm or cancel it first."
        OperationRefusal.UploadBeingWritten -> "Not stored: unavailable while an Upload is being written; setup is paused until the Upload is written."
        OperationRefusal.StartNotFinished -> "Not stored: Slussen could not finish its start. Close Slussen and open it again."
    }

    /** The answer at the control, for every outcome of a Review Decision (UC-004 steps 6-8, A1-A7, A11). */
    fun answer(outcome: ReviewOutcome, budgetAppName: String): String = when (outcome) {
        is ReviewOutcome.Stored -> outcome.decision?.let { "Review Decision stored: ${it.text} · Transaction Status now ${outcome.status.text}" }
            ?: "Review Decision cleared · Transaction Status now ${outcome.status.text}"
        is ReviewOutcome.ChooseTransaction -> "Not stored yet: choose which Budget App Transaction is the same."
        is ReviewOutcome.NotOffered -> "Not stored: its Transaction Status, as stored now, does not offer that choice; the choices it offers are shown."
        ReviewOutcome.Locked -> "Not stored: the Review Decision is locked, because $budgetAppName holds this Bank Transaction under its own Import Identifier."
        ReviewOutcome.NothingToClear -> "Nothing to clear: it has no Review Decision now."
        is ReviewOutcome.NotDecidable -> "Not stored: ${undecidable(outcome.reason, budgetAppName).replaceFirstChar { it.lowercase() }}"
        ReviewOutcome.NotFound -> "Not stored: this Bank Transaction is no longer stored on this device."
        is ReviewOutcome.Unavailable -> refusal(outcome.reason)
        ReviewOutcome.NotStored -> NOT_STORED
    }

    /**
     * UC-004 A13 step 3: the answer to a withdrawal; a stored one says that a Review Decision the answer replaced is not
     * restored, every other outcome is answered as any decision's.
     */
    fun withdrawn(outcome: ReviewOutcome, budgetAppName: String): String = when (outcome) {
        // UC-004 BR-008: Withdrawn (A13 step 3), a Review Decision that the Re-upload replaced is not restored, and Slussen says so.
        is ReviewOutcome.Stored -> "Answer withdrawn · Transaction Status now ${outcome.status.text} · a Review Decision your answer replaced is not restored"
        else -> answer(outcome, budgetAppName)
    }

    // ---- An Unreadable Transaction (UC-004 A9, BR-007) ---------------------------------------------------------------

    fun unreadableLines(sheet: UnreadableSheet, budgetAppName: String): List<DetailLine> = listOf(
        DetailLine("Uploaded", "Never uploaded: Slussen could not read what to send. If you want it in $budgetAppName, type it in there."),
    )

    fun unreadableEffect(): String = "Takes it out of the transactions waiting for a decision; it is never uploaded."

    fun unreadableClearEffect(): String = "Back to Needs Review, among the transactions waiting for a decision."

    fun unreadableAnswer(outcome: UnreadableOutcome): String = when (outcome) {
        is UnreadableOutcome.Stored -> if (outcome.status == UnreadableTransactionStatus.Deferred) {
            "Review Decision stored: Defer · now Deferred"
        } else {
            "Review Decision cleared · now Needs Review"
        }
        is UnreadableOutcome.Unchanged -> "It is ${outcome.status.text} already; nothing was stored."
        UnreadableOutcome.NotFound -> "Not stored: this Unreadable Transaction is no longer stored on this device."
        is UnreadableOutcome.Unavailable -> refusal(outcome.reason)
        UnreadableOutcome.NotStored -> NOT_STORED
    }
}
