package slussen.app.ui.upload

import slussen.app.ui.Formats
import slussen.app.ui.Texts
import slussen.core.upload.NotWrittenReason
import slussen.core.upload.PreparationRefusal
import java.time.Instant

/** The words of the Upload screens (UC-006; `upload-plan.html`, `upload-outcome.html`). */
object UploadTexts {
    const val CONFIRM = "Confirm Upload Plan"
    const val CANCEL = "Cancel"
    const val CANCELLING = "Cancelling…"
    const val NOT_NOW = "Not now"
    const val NOTHING_WRITTEN = "Nothing was written."
    const val CANCELLED = "Cancelled · nothing written"
    const val DISCARDED = "Upload Plan discarded · nothing written"

    /** BR-019: the confirmed Upload goes on whatever the Operator does with the screen (`upload-plan.html#writing`). */
    const val WRITING_NOTE = "You can leave this screen; the Upload finishes and its outcome is shown when you come back."

    /** The bound of a reason the Budget App or its part gave, shown in this process only (UC-006 A9, BR-020; ADR-006 §4). */
    private const val REASON_BOUND = 160

    fun reading(app: String) = listOf("Reading $app", "Compare", "Upload Plan")

    fun writingSteps(app: String, transactions: Int) = listOf("Checked", "Writing ${transactions(transactions)} to $app", "Counterparts Cleared", "Compare")

    fun transactions(count: Int) = if (count == 1) "1 transaction" else "$count transactions"

    /** Step 4: the second, distinct control that confirms what the plan writes. */
    fun write(app: String, transactions: Int, counterparts: Int): String = when {
        transactions > 0 -> "Write ${transactions(transactions)} to $app"
        else -> "Mark ${if (counterparts == 1) "1 Transfer Counterpart" else "$counterparts Transfer Counterparts"} Cleared in $app"
    }

    fun expiresAt(at: Instant, formats: Formats) = "Expiry ${formats.time(at)}"

    fun rebuilt(at: Instant, formats: Formats) = "Rebuilt · expires ${formats.time(at)}"

    fun expired(at: Instant, formats: Formats) = "Expired ${formats.time(at)} · nothing written"

    /** BR-008: what every created transaction is in the Budget App. */
    fun approval(app: String) = "They arrive in $app waiting for your approval."

    /** BR-007: a send whose outcome is not known goes again only as its own retry. */
    fun resend(app: String) =
        "Resend: an earlier send of it has Outcome Unknown. It is sent again under the same Import Identifier, only to the same " +
            "Budget Account, so that $app holds it at most once."

    fun shortened(what: String, length: Int) = "$what shortened to $length characters"

    /** A1 and the plan: what waits for the Operator's decision stays out of every plan. */
    fun waiting(count: Int): String? = when (count) {
        0 -> null
        1 -> "1 transaction waits for your decision; it stays out of every Upload Plan until you decide."
        else -> "$count transactions wait for your decision; they stay out of every Upload Plan until you decide."
    }

    /** A1, A13 to A15 and the conditions of ADR-007 §3: why no plan was prepared, and the next action. */
    fun refused(reason: PreparationRefusal, app: String, statusesAsOf: String?): UploadStage.NoPlan = when (reason) {
        // A15 of UC-006: no plan, nothing written, the statuses as the last read left them.
        is PreparationRefusal.BudgetAppNotRead -> UploadStage.NoPlan(
            "No Upload Plan · $app could not be read",
            (statusesAsOf?.let { "Statuses as of $it. " } ?: "") + NOTHING_WRITTEN,
            listOf(UploadAction.TryAgain),
        )
        // UC-014 BR-005: the Blocked Reason "credentials refused", removed by entering them again.
        PreparationRefusal.CredentialsRefused ->
            UploadStage.NoPlan("No Upload Plan · credentials refused", "$NOTHING_WRITTEN Enter the credentials of $app again.", listOf(UploadAction.EnterCredentials))
        PreparationRefusal.CredentialsMissing ->
            UploadStage.NoPlan("No Upload Plan · credentials of $app missing", "$NOTHING_WRITTEN Enter the credentials of $app.", listOf(UploadAction.EnterCredentials))
        PreparationRefusal.FirstUploadMatchingOpen ->
            UploadStage.NoPlan("No Upload Plan · Uploads wait for First Upload Matching", null, listOf(UploadAction.StartFirstUploadMatching))
        PreparationRefusal.PeriodReadOwed -> UploadStage.NoPlan(
            "No Upload Plan · a read of the read period is owed",
            "$NOTHING_WRITTEN Read $app again on the Budget tab; then review the Upload Plan again.",
            listOf(UploadAction.TryAgain),
        )
        PreparationRefusal.ComparisonPending -> UploadStage.NoPlan(
            "No Upload Plan · a Comparison is not finished",
            "$NOTHING_WRITTEN Read $app again on the Budget tab; then review the Upload Plan again.",
            listOf(UploadAction.TryAgain),
        )
        PreparationRefusal.ConsentRequestUnanswered -> UploadStage.NoPlan(
            "No Upload Plan · a Bank Consent request waits for its answer",
            "$NOTHING_WRITTEN Finish or cancel the Bank Consent request first.",
            listOf(UploadAction.TryAgain),
        )
        is PreparationRefusal.Paused -> UploadStage.NoPlan("No Upload Plan", Texts.refusal(reason.reason), listOf(UploadAction.TryAgain))
        PreparationRefusal.StoredDataUnreadable ->
            UploadStage.NoPlan("No Upload Plan · stored data could not be read", NOTHING_WRITTEN, listOf(UploadAction.TryAgain))
        is PreparationRefusal.BudgetAppPartUnfit ->
            UploadStage.NoPlan("No Upload Plan · the part of $app cannot write this Budget", NOTHING_WRITTEN, emptyList())
        PreparationRefusal.BudgetNotServed ->
            UploadStage.NoPlan("No Upload Plan · this Budget is not served", NOTHING_WRITTEN, emptyList())
        PreparationRefusal.NoSuchScope ->
            UploadStage.NoPlan("No Upload Plan · nothing here is mapped into a served Budget", NOTHING_WRITTEN, emptyList())
        PreparationRefusal.NotByTheOperator ->
            UploadStage.NoPlan("No Upload Plan", NOTHING_WRITTEN, listOf(UploadAction.TryAgain))
    }

    /** A5 to A7: the confirmation wrote nothing; the plan is discarded and the pause ended. */
    fun notWritten(reason: NotWrittenReason, app: String, expiresAt: String): UploadStage.Ended = when (reason) {
        NotWrittenReason.Expired -> UploadStage.Ended("Not written · expired $expiresAt", NOTHING_WRITTEN, listOf(UploadAction.ReviewAgain))
        // A5 of UC-006: back to the review of the Budget.
        NotWrittenReason.ChangedBeforeWriting -> UploadStage.Ended(
            "Not written · changed since the plan was prepared",
            "$NOTHING_WRITTEN Look at the Budget again; a new Upload Plan starts from what changed.",
            listOf(UploadAction.ReviewBudget),
        )
        is NotWrittenReason.BudgetAppNotRead ->
            UploadStage.Ended("Not written · $app unreachable", "$NOTHING_WRITTEN Try again later.", listOf(UploadAction.ReviewAgain))
        NotWrittenReason.CredentialsRefused -> UploadStage.Ended(
            "Not written · credentials refused",
            "$NOTHING_WRITTEN Enter the credentials of $app again, then review the Upload Plan again.",
            listOf(UploadAction.EnterCredentials),
        )
        NotWrittenReason.CredentialsMissing -> UploadStage.Ended(
            "Not written · credentials of $app missing",
            "$NOTHING_WRITTEN Enter the credentials of $app, then review the Upload Plan again.",
            listOf(UploadAction.EnterCredentials),
        )
        // A7 of UC-006.
        NotWrittenReason.SentRecordNotStored -> UploadStage.Ended(
            "Not started · Sent Record not stored",
            "Nothing was sent: Slussen could not store the record it keeps before each send.",
            listOf(UploadAction.ReviewAgain),
        )
        NotWrittenReason.StoredDataUnreadable ->
            UploadStage.Ended("Not written · stored data could not be read", NOTHING_WRITTEN, listOf(UploadAction.ReviewAgain))
        NotWrittenReason.Cancelled ->
            UploadStage.Ended("Not written · Slussen stopped before anything was sent", NOTHING_WRITTEN, listOf(UploadAction.ReviewAgain))
    }

    // UC-006 BR-020: the Budget App's reason is shown only by this process, bounded, and never stored. (A9)
    /** A reason the Budget App or its part gave, on one line and bounded. */
    fun bounded(reason: String): String {
        val line = reason.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        return if (line.length <= REASON_BOUND) line else line.take(REASON_BOUND).trimEnd() + "…"
    }

    fun rejected(app: String, reason: String) = "$app: \"${bounded(reason)}\""

    fun rejectedReadBack(app: String) = "$app refused it; its reason was shown right after the Upload only."

    /** A8 in this process: every unknown send left for the Budget App. */
    fun unknown(app: String, count: Int) =
        "Not confirmed: whether ${if (count == 1) "it" else "each"} reached $app is not known. ${afterUnknown(app)}"

    /** A8 read back: a send that left and one the Upload stopped before are no longer told apart (S-B-74). */
    fun unknownReadBack(app: String) = "Not confirmed: whether each reached $app is not known, or it was not sent. ${afterUnknown(app)}"

    private fun afterUnknown(app: String) =
        "Slussen checks at its next read of $app, resends it only to the same Budget Account, and sends it nowhere else before."

    /** UC-014 BR-005, S-B-85: the Upload stopped before a request left for these; never told as ones that may have arrived. */
    fun notLeft(count: Int) =
        "Not sent: the Upload stopped before ${if (count == 1) "this one was" else "these were"} sent. Each stays Outcome Unknown until " +
            "the next read, and is sent again only to the same Budget Account."

    fun retryRefused(app: String, reason: String) = "$app refused the resend: \"${bounded(reason)}\". The earlier send may have arrived."

    fun notStored(app: String) = "Its outcome could not be stored; it counts as Outcome Unknown until the next read of $app."

    fun stopped(app: String, credentials: Boolean) =
        if (credentials) "$app refused Slussen's credentials; nothing more was sent. Enter them again." else "The Upload stopped before it finished; nothing more was sent."

    const val NOT_COMPARED = "Statuses update at the next Comparison"
    const val NOT_FINISHED = "The end of this Upload could not be stored; Slussen ends it at its next start."
    const val NEXT_PLAN = "Next plan"
    const val NOT_SENT_READ_BACK = "It was in no request; it is available for Upload again."
    const val SETTLED = "You settled its Outcome Unknown since."
    const val SENT_AGAIN = "A later Upload Plan sent it again."
    const val BEING_WRITTEN = "Still being written; its outcome is shown once the Upload ends."

    /** When the outcome cannot be told here: the writing may have happened, so nothing is said to be not written. */
    fun outcomeNotShown(app: String) =
        "Slussen could not show what the Upload came to. Nothing is sent again before Slussen's next read of $app; open the Upload outcome to read it back."

    const val NO_OUTCOME = "No Upload outcome to show"
    const val READING_OUTCOME = "Reading the outcome of the last Upload…"
    const val NO_OUTCOME_DETAIL = "No confirmed Upload Plan of this Budget is stored since its last plan was prepared."
    const val OUTCOME_NOT_READ = "The Upload outcome could not be read from storage. Open it again to see it."

    fun prepared(at: String) = "Upload Plan prepared $at"

    /** UC-006 step 1 (`budget.html`): the entry of a Budget tab. */
    fun entry(eligible: Int, firstUploadMatching: Boolean): String = when {
        firstUploadMatching -> "Review Upload Plan · Uploads wait for First Upload Matching"
        else -> "Review Upload Plan · Eligible $eligible"
    }

    /** UC-006 BR-002: the entry of a Bank Account screen, for a plan of that Bank Account only. */
    fun bankAccountEntry(eligible: Int) = "Review Upload Plan for this Bank Account · Eligible $eligible"

    /** BR-019: the outcome of the latest confirmed plan of the Budget, read back. */
    const val LAST_OUTCOME = "Outcome of the last Upload ›"

    /** UC-006 BR-005: shown on every other screen while the Upload is being written. */
    fun writingBanner(app: String) = "An Upload is being written to $app · setup is paused until the Upload is written"
}
