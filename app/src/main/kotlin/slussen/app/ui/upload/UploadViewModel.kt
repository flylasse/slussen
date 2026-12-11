package slussen.app.ui.upload

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import slussen.app.ui.Formats
import slussen.app.ui.Texts
import slussen.app.ui.UiServices
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredUploadPlan
import slussen.core.port.TransactionStatus
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadWriteKind
import slussen.core.status.BankAccountPlacement
import slussen.core.status.TransactionLine
import slussen.core.upload.ClearingResult
import slussen.core.upload.Confirmation
import slussen.core.upload.ItemResult
import slussen.core.upload.PlanEnd
import slussen.core.upload.Preparation
import slussen.core.upload.PreparationRefusal
import slussen.core.upload.ReadBackOutcome
import slussen.core.upload.UploadOutcome
import slussen.core.upload.UploadScope
import slussen.core.upload.UploadStop
import slussen.pluginapi.value.Amount

/**
 * Upload to the Budget App (UC-006), the Upload Plan and the Upload outcome (`upload-plan.html`, `upload-outcome.html`).
 * One for the process, so that a plan being written keeps its outcome whichever screen the Operator goes to (BR-019).
 * Each action shows its state at its own control before it sends anything and its answer in the same place; a failure
 * is an answer, never a crash (NFR-023).
 */
class UploadViewModel(private val services: UiServices) : ViewModel() {
    private val mutableState = MutableStateFlow<UploadUi?>(null)

    /** The Upload screen, or null while none is shown. */
    val state: StateFlow<UploadUi?> = mutableState

    private val mutableLeftNotice = MutableStateFlow<Pair<Long, String>?>(null)

    /** BR-019 (`upload-plan.html#leave`): what leaving the plan did, on the tab of its Budget; null once seen. */
    val leftNotice: StateFlow<Pair<Long, String>?> = mutableLeftNotice

    private val app = services.budgetAppName
    private val formats: Formats = services.formats

    /** The plan shown, as stored. */
    private var shown: StoredUploadPlan? = null

    /** The plan's transaction-send items and Transfer Counterparts to mark Cleared, for the confirmation's control. */
    private var shownCounts = 0 to 0

    /** BR-019: the Operator left while the Budget App was read; the plan prepared afterwards is discarded at once. */
    private var leftWhileReading = false

    /** An action on the plan runs now: a replacement is followed only after it. */
    private var busy = false

    init {
        viewModelScope.launch {
            // A3 (C5a review) of UC-006: a decision taken while the plan is shown replaces it; the screen follows the new one.
            services.ended.drop(1).collect { follow() }
        }
    }

    /** The Operator saw the notice of a plan left. */
    fun noticeSeen() {
        mutableLeftNotice.value = null
    }

    /**
     * Steps 1 to 3: Review Upload Plan for the Budget [budgetId], or for its Bank Account [bankAccountId]. The read of the
     * Budget App is shown at once (`#reading`); the plan, or why there is none, follows.
     */
    fun open(budgetId: Long, title: String, bankAccountId: Long? = null) {
        val stage = mutableState.value?.stage
        // UC-006 BR-019: a plan being written, or one shown, is never replaced by a second request.
        if (stage is UploadStage.Writing || stage is UploadStage.Reading) return
        if (stage is UploadStage.Awaiting && mutableState.value?.budgetId == budgetId) return
        mutableLeftNotice.value = null
        leftWhileReading = false
        shown = null
        mutableState.value = UploadUi(budgetId, bankAccountId, title, UploadStage.Reading(UploadTexts.reading(app)))
        viewModelScope.launch {
            val scope = if (bankAccountId != null) UploadScope.OneBankAccount(bankAccountId) else UploadScope.WholeBudget(budgetId)
            val preparation = try {
                services.uploads?.prepare(scope) ?: Preparation.Refused(PreparationRefusal.NotByTheOperator)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // NFR-023: a plan the failed preparation may have stored is never left open unseen (BR-019).
                openPlanOf(budgetId)?.let { stray -> end(stray.plan.id, budgetId) { uploads, id -> uploads.leave(id) } }
                Preparation.Refused(PreparationRefusal.StoredDataUnreadable)
            }
            if (leftWhileReading) {
                leftWhileReading = false
                if (preparation is Preparation.Prepared) discard(preparation.plan.id, budgetId, notice = false)
                return@launch
            }
            mutableState.value = UploadUi(budgetId, bankAccountId, title, stageOf(preparation, budgetId, bankAccountId, rebuilt = false))
        }
    }

    private suspend fun stageOf(preparation: Preparation, budgetId: Long, bankAccountId: Long?, rebuilt: Boolean): UploadStage = when (preparation) {
        is Preparation.Prepared -> awaiting(preparation, rebuilt) ?: UploadStage.Ended(
            "Upload Plan not shown",
            "Its stored data could not be read. ${UploadTexts.NOTHING_WRITTEN}",
            listOf(UploadAction.ReviewAgain),
        ).also { discard(preparation.plan.id, budgetId, notice = false) }
        // A1 of UC-006.
        Preparation.NothingToUpload -> UploadStage.NoPlan("Nothing to upload", UploadTexts.waiting(waitingCount(budgetId, bankAccountId)), emptyList())
        is Preparation.Refused -> refused(preparation.reason, budgetId)
    }

    private suspend fun refused(reason: PreparationRefusal, budgetId: Long): UploadStage.NoPlan {
        val workspace = try {
            services.status.workspace(budgetId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            null
        }
        val now = services.clock.instant()
        val refused = UploadTexts.refused(reason, app, (workspace?.summary?.statusesAsOf as? slussen.core.status.StatusesAsOf.LastRead)?.let { formats.moment(it.readAt, now) })
        // A13 of UC-006: the same explanation and reason line as on the Overview, and the action that starts it.
        return if (reason == PreparationRefusal.FirstUploadMatchingOpen) {
            refused.copy(firstUploadMatching = workspace?.firstUploadMatching?.let { Texts.firstUploadMatching(it, workspace.budgetAppName) })
        } else {
            refused
        }
    }

    private suspend fun waitingCount(budgetId: Long, bankAccountId: Long?): Int = try {
        val workspace = services.status.workspace(budgetId)
        if (bankAccountId == null) {
            workspace.summary.notYetUploaded.waitingForDecision
        } else {
            workspace.bankAccounts.firstOrNull { it.bankAccountId == bankAccountId }?.notYetUploaded?.waitingForDecision ?: 0
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        0
    }

    /** Step 3: the plan as the Operator confirms it; null when what it shows cannot be read. */
    private suspend fun awaiting(prepared: Preparation.Prepared, rebuilt: Boolean): UploadStage.Awaiting? {
        val plan = try {
            planUi(prepared, rebuilt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return null
        }
        shown = prepared.plan
        val items = prepared.items
        shownCounts = items.count { it.kind != UploadWriteKind.ClearCounterpart } to prepared.plan.counterpartCount
        return UploadStage.Awaiting(plan, UploadButtonUi(UploadTexts.CONFIRM, enabled = true), null, UploadButtonUi(UploadTexts.CANCEL, enabled = true), null)
    }

    private suspend fun planUi(prepared: Preparation.Prepared, rebuilt: Boolean): PlanUi {
        val plan = prepared.plan
        val now = services.clock.instant()
        val today = formats.today(now)
        val served = services.connect.servedBudgetAccounts()
        val budget = served.firstOrNull { it.budgetId == plan.budgetId }
        val names = served.flatMap { it.budgetAccounts }.associate { it.budgetAccountId to it.name }
        val workspace = services.status.workspace(plan.budgetId)
        val bankAccountIds = plan.bankAccountId?.let(::listOf) ?: workspace.bankAccounts.map { it.bankAccountId }
        val views = bankAccountIds.map { services.bankAccountTransactions.of(it) }
        val lines = views.flatMap { view -> view.weeks.flatMap { it.lines }.map { view.bankAccountId to it } }
        val byTransaction: Map<Long, TransactionLine> = lines.filter { !it.second.key.unreadable }.associate { it.second.key.id to it.second }

        val sends = prepared.items.filter { it.kind != UploadWriteKind.ClearCounterpart }
        val groups = sends.groupBy { it.budgetAccountId }.map { (budgetAccountId, items) ->
            PlanGroupUi(
                name = names[budgetAccountId] ?: "Budget Account",
                count = items.size,
                net = formats.difference(Amount(items.sumOf { it.amount?.thousandths ?: 0 })),
                transactions = items.map { entry(it, byTransaction[it.storedBankTransaction], names, today) },
            )
        }
        // UC-006 BR-016: the Transfer Counterparts the plan marks Cleared, a clearing item or a linked transfer's clearing intent.
        val counterpartLines = prepared.items.mapNotNull { item ->
            when {
                item.kind == UploadWriteKind.ClearCounterpart -> CounterpartLineUi("${names[item.budgetAccountId] ?: "Budget Account"} · Transfer Counterpart", null)
                item.kind == UploadWriteKind.LinkedTransfer && item.clearCounterpart == true -> CounterpartLineUi(
                    "${names[item.transferBudgetAccountId] ?: "Budget Account"} · counterpart of ${item.payeeSent ?: "the transfer"}",
                    item.amount?.let { formats.amount(Amount(kotlin.math.abs(it.thousandths))) },
                )
                else -> null
            }
        }
        val waiting = lines.filter { (_, line) -> line.status in WAITING }.map { (bankAccountId, line) ->
            WaitingLineUi(
                key = line.key,
                bankAccountId = bankAccountId,
                date = line.bookedDate?.let { formats.day(it, today) } ?: "date unreadable",
                payee = line.payee ?: line.memo ?: "Unreadable Transaction",
                amount = line.amount?.let(formats::difference) ?: "amount unreadable",
                status = line.status!!.text,
                transferDecision = line.status == TransactionStatus.GuessedTransfer,
            )
        }
        val placement = views.singleOrNull()?.placement as? BankAccountPlacement.Mapped
        val oneBankAccount = plan.bankAccountId?.let { id -> workspace.bankAccounts.firstOrNull { it.bankAccountId == id }?.name }
        val budgetName = budget?.name ?: workspace.summary.name
        val inflow = formats.amount(plan.totalInflow).let { if (plan.totalInflow.thousandths > 0) "+$it" else it }
        val outflow = formats.amount(plan.totalOutflow).let { if (plan.totalOutflow.thousandths > 0) "−$it" else it }
        val cleared = sends.any { it.cleared == true }
        val notes = buildList {
            if (sends.isNotEmpty()) add(UploadTexts.approval(app))
            if (sends.any { it.reusedOutcome == SentRecordOutcome.Unknown }) add(UploadTexts.resend(app))
        }
        return PlanUi(
            planId = plan.id,
            title = oneBankAccount ?: budgetName,
            rebuilt = if (rebuilt) UploadTexts.rebuilt(plan.expiresAt, formats) else null,
            inflow = inflow,
            outflow = outflow,
            net = formats.difference(Amount(plan.totalInflow.thousandths - plan.totalOutflow.thousandths)) + (budget?.currency?.code?.let { " $it" } ?: ""),
            counts = listOf(
                (plan.newCount + plan.matchCount).toString() to "Transactions",
                plan.newCount.toString() to "New",
                plan.matchCount.toString() to "Match a Typed Entry",
            ),
            scope = if (oneBankAccount != null) {
                "$budgetName · $oneBankAccount → ${placement?.budgetAccountName ?: groups.joinToString(", ") { it.name }}"
            } else {
                "$budgetName · " + groups.joinToString(", ") { it.name }.ifEmpty { "Transfer Counterparts only" }
            },
            cleared = if (cleared) "Arrive Cleared" else "Arrive uncleared",
            counterparts = "Counterparts Cleared: " + if (plan.counterpartCount == 0) "none" else plan.counterpartCount.toString(),
            expiry = UploadTexts.expiresAt(plan.expiresAt, formats),
            groups = groups,
            counterpartLines = counterpartLines,
            waitingTitle = if (waiting.isEmpty()) null else "Waiting for your decision · ${waiting.size}",
            waiting = waiting,
            notes = notes,
            footer = "In $inflow · Out $outflow",
        )
    }

    /** One entry as it is sent: the payee and memo as shortened (BR-015), its kind, a resend, the other side of a linked transfer. */
    private fun entry(item: UploadPlanItem, line: TransactionLine?, names: Map<Long, String>, today: java.time.LocalDate): PlanLineUi {
        val details = buildList {
            if (item.kind == UploadWriteKind.LinkedTransfer) {
                val other = names[item.transferBudgetAccountId] ?: "Budget Account"
                val arrow = if ((item.amount?.thousandths ?: 0) < 0) "→" else "←"
                add("$arrow $other" + if (item.clearCounterpart == true) " · counterpart Cleared" else "")
            }
            if (item.reusedOutcome == SentRecordOutcome.Unknown) add("Resend")
            if (item.reusedOutcome == SentRecordOutcome.Rejected) add("Sent again after a rejection")
            val payee = line?.payee
            if (payee != null && item.payeeSent != null && payee.length > item.payeeSent!!.length) add(UploadTexts.shortened("payee", item.payeeSent!!.length))
            val memo = line?.memo
            if (memo != null && item.memoSent != null && memo.length > item.memoSent!!.length) add(UploadTexts.shortened("memo", item.memoSent!!.length))
        }
        val chip = when {
            item.reusedOutcome == SentRecordOutcome.Unknown -> "Outcome Unknown"
            item.kind == UploadWriteKind.LinkedTransfer -> "Linked Transfer"
            line?.status == TransactionStatus.MatchForTypedEntry -> TransactionStatus.MatchForTypedEntry.text
            else -> TransactionStatus.New.text
        }
        return PlanLineUi(
            date = item.bookedDate?.let { formats.day(it, today) } ?: "",
            payee = item.payeeSent ?: item.memoSent ?: "(no payee)",
            detail = details.joinToString(" · ").ifEmpty { null },
            amount = item.amount?.let(formats::difference) ?: "",
            chip = chip,
        )
    }

    /** Step 4, first control: arms the confirmation; nothing is written until the second, distinct control is pressed. */
    fun confirm() {
        val current = mutableState.value ?: return
        val stage = current.stage as? UploadStage.Awaiting ?: return
        if (busy || !stage.confirm.enabled) return
        val (transactions, counterparts) = shownCounts
        mutableState.value = current.copy(
            stage = stage.copy(
                confirm = stage.confirm.copy(enabled = false),
                write = UploadButtonUi(UploadTexts.write(app, transactions, counterparts), enabled = true),
                answer = null,
            ),
        )
    }

    /** The Operator does not confirm after all: the plan stays as it is, awaiting confirmation. */
    fun notNow() {
        val current = mutableState.value ?: return
        val stage = current.stage as? UploadStage.Awaiting ?: return
        if (busy) return
        mutableState.value = current.copy(stage = stage.copy(confirm = stage.confirm.copy(enabled = true), write = null))
    }

    /** Steps 4 to 13: the second control confirms; the writing is shown at once, then the outcome or why nothing was written. */
    fun write() {
        val current = mutableState.value ?: return
        val stage = current.stage as? UploadStage.Awaiting ?: return
        val plan = shown ?: return
        if (busy || stage.write?.enabled != true) return
        val uploads = services.uploads ?: return
        busy = true
        mutableState.value = current.copy(stage = UploadStage.Writing(UploadTexts.writingSteps(app, shownCounts.first), UploadTexts.WRITING_NOTE))
        viewModelScope.launch {
            val confirmation = try {
                uploads.confirm(plan.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                null
            }
            busy = false
            val after = when (confirmation) {
                is Confirmation.Written -> UploadStage.Outcome(written(confirmation, current.title))
                is Confirmation.NotWritten -> UploadTexts.notWritten(confirmation.reason, app, formats.time(plan.expiresAt))
                Confirmation.NotOpen -> notOpen(current.budgetId) ?: UploadStage.Ended(
                    "Not written · the Upload Plan had ended",
                    UploadTexts.NOTHING_WRITTEN,
                    listOf(UploadAction.ReviewAgain),
                )
                is Confirmation.Refused -> stage.copy(
                    confirm = stage.confirm.copy(enabled = true),
                    write = null,
                    answer = "Not confirmed: ${Texts.refusal(confirmation.reason)}",
                )
                // NFR-023: what the Upload came to is not known here; it may have written, so it is read back, never said to be not written.
                null -> readBack(current.budgetId, current.title) ?: UploadStage.Ended("Upload outcome not shown", UploadTexts.outcomeNotShown(app), listOf(UploadAction.ShowOutcome))
            }
            mutableState.value = mutableState.value?.copy(stage = after) ?: current.copy(stage = after)
        }
    }

    /** A3 at the confirmation: the plan was replaced; the new one is shown to be confirmed anew. */
    private suspend fun notOpen(budgetId: Long): UploadStage.Awaiting? {
        val open = openPlanOf(budgetId) ?: return null
        return awaiting(open, rebuilt = true)?.copy(answer = "Not confirmed: the plan was rebuilt; review it and confirm again")
    }

    private suspend fun openPlanOf(budgetId: Long): Preparation.Prepared? = try {
        services.uploads?.openPlan()?.takeIf { it.plan.budgetId == budgetId }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        null
    }

    /** A2: Cancel, its state at once at its control, then the answer. */
    fun cancel() {
        val current = mutableState.value ?: return
        val stage = current.stage as? UploadStage.Awaiting ?: return
        val plan = shown ?: return
        if (busy) return
        busy = true
        mutableState.value = current.copy(
            stage = stage.copy(confirm = stage.confirm.copy(enabled = false), write = null, cancel = UploadButtonUi(UploadTexts.CANCELLING, enabled = false, running = true), answer = null),
        )
        viewModelScope.launch {
            val end = end(plan.id, current.budgetId) { uploads, id -> uploads.cancel(id) }
            busy = false
            mutableState.value = current.copy(
                stage = when (end) {
                    is PlanEnd.Ended, PlanEnd.NotOpen, PlanEnd.NotDue ->
                        if (end is PlanEnd.Ended && end.state == slussen.core.port.UploadPlanState.Expired) {
                            UploadStage.Ended(UploadTexts.expired(plan.expiresAt, formats), null, listOf(UploadAction.ReviewAgain))
                        } else {
                            UploadStage.Ended(UploadTexts.CANCELLED, null, listOf(UploadAction.ReviewAgain))
                        }
                    is PlanEnd.Refused -> stage.copy(answer = "Not cancelled: ${Texts.refusal(end.reason)}")
                    PlanEnd.NotStored, null -> stage.copy(answer = notEnded(plan))
                },
            )
        }
    }

    private fun notEnded(plan: StoredUploadPlan) =
        "Not cancelled: it could not be stored. The plan expires at ${formats.time(plan.expiresAt)}; nothing is written unless you confirm it."

    /**
     * Ends [planId], or, when it was replaced meanwhile (A3, the C5a review), the plan of the same Budget that replaced it, so
     * that no plan is left open unseen; null when storage failed.
     */
    private suspend fun end(planId: Long, budgetId: Long, how: suspend (slussen.core.upload.Uploads, Long) -> PlanEnd): PlanEnd? {
        val uploads = services.uploads ?: return PlanEnd.NotOpen
        return try {
            val end = how(uploads, planId)
            if (end != PlanEnd.NotOpen) return end
            val replacing = openPlanOf(budgetId) ?: return PlanEnd.NotOpen
            how(uploads, replacing.plan.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            null
        }
    }

    /**
     * BR-019: the Operator leaves the Upload screen, by Back or to another screen. Before the confirmation this discards the
     * plan as Cancel does; once confirmed it changes nothing, and the Upload's outcome is kept for when the Operator comes back.
     */
    fun left() {
        val current = mutableState.value ?: return
        when (current.stage) {
            is UploadStage.Writing -> return
            is UploadStage.Reading -> {
                leftWhileReading = true
                mutableState.value = null
            }
            is UploadStage.Awaiting -> {
                // UC-006 BR-019: leave is cancel, never after the confirmation: a plan whose confirmation runs is not discarded.
                if (busy) return
                val plan = shown ?: return
                busy = true
                mutableState.value = null
                shown = null
                viewModelScope.launch {
                    discard(plan.id, current.budgetId, notice = true, plan = plan)
                    busy = false
                }
            }
            else -> mutableState.value = null
        }
    }

    private suspend fun discard(planId: Long, budgetId: Long, notice: Boolean, plan: StoredUploadPlan? = null) {
        val end = end(planId, budgetId) { uploads, id -> uploads.leave(id) }
        if (!notice) return
        mutableLeftNotice.value = budgetId to when (end) {
            is PlanEnd.Ended, PlanEnd.NotOpen, PlanEnd.NotDue -> UploadTexts.DISCARDED
            is PlanEnd.Refused, PlanEnd.NotStored, null ->
                "Upload Plan not discarded: it could not be stored. It expires at ${plan?.let { formats.time(it.expiresAt) } ?: "its expiry"}; nothing is written unless you confirm it."
        }
    }

    /** A4: at its expiry the plan shown is discarded; called by the screen's clock, and when an operation ends. */
    fun checkExpiry() {
        val current = mutableState.value ?: return
        if (current.stage !is UploadStage.Awaiting || busy) return
        val plan = shown ?: return
        if (services.clock.instant().isBefore(plan.expiresAt)) return
        busy = true
        viewModelScope.launch {
            val end = try {
                services.uploads?.expireIfDue(plan.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                null
            }
            busy = false
            if (end == PlanEnd.NotDue) return@launch
            if (end is PlanEnd.Refused || end == PlanEnd.NotStored || end == null) {
                // The plan's own timer, or the next start, ends it; confirming it writes nothing (A5).
                val stage = mutableState.value?.stage as? UploadStage.Awaiting ?: return@launch
                mutableState.value = current.copy(stage = stage.copy(confirm = stage.confirm.copy(enabled = false), write = null, answer = "Expired ${formats.time(plan.expiresAt)}: confirming it writes nothing"))
                return@launch
            }
            if (end == PlanEnd.NotOpen) {
                follow()
                return@launch
            }
            shown = null
            mutableState.value = current.copy(stage = UploadStage.Ended(UploadTexts.expired(plan.expiresAt, formats), null, listOf(UploadAction.ReviewAgain)))
        }
    }

    /** A3, A4: after an operation ended, the plan shown is followed to the plan that replaced it, or shown as ended. */
    private suspend fun follow() {
        val current = mutableState.value ?: return
        if (current.stage !is UploadStage.Awaiting || busy) return
        val plan = shown ?: return
        val open = try {
            services.uploads?.openPlan()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return
        }
        if (open != null && open.plan.id == plan.id) return
        if (busy || mutableState.value?.stage !is UploadStage.Awaiting) return
        if (open != null && open.plan.budgetId == current.budgetId) {
            val rebuilt = awaiting(open, rebuilt = true) ?: return
            mutableState.value = current.copy(stage = rebuilt)
            return
        }
        shown = null
        mutableState.value = current.copy(
            stage = if (!services.clock.instant().isBefore(plan.expiresAt)) {
                UploadStage.Ended(UploadTexts.expired(plan.expiresAt, formats), null, listOf(UploadAction.ReviewAgain))
            } else {
                UploadStage.Ended(
                    "Upload Plan cancelled · nothing written",
                    "After the changed decision nothing is left to upload, or the plan could not be prepared again.",
                    listOf(UploadAction.ReviewAgain),
                )
            },
        )
    }

    /** BR-019 (`upload-outcome.html#read-back`): the outcome of the latest confirmed plan of [budgetId], read back from what is stored. */
    fun showOutcome(budgetId: Long, title: String) {
        val stage = mutableState.value?.stage
        if (stage is UploadStage.Writing || stage is UploadStage.Awaiting || stage is UploadStage.Reading) return
        // NFR-023: the screen shows at once that the outcome is read.
        mutableState.value = UploadUi(budgetId, null, title, UploadStage.Ended(UploadTexts.READING_OUTCOME, null, emptyList()))
        viewModelScope.launch {
            val after = readBack(budgetId, title) ?: UploadStage.Ended(UploadTexts.NO_OUTCOME, UploadTexts.OUTCOME_NOT_READ, emptyList())
            mutableState.value = UploadUi(budgetId, null, title, after)
        }
    }

    private suspend fun readBack(budgetId: Long, title: String): UploadStage? = try {
        val outcome = services.uploads?.outcome(budgetId)
        if (outcome == null) {
            UploadStage.Ended(UploadTexts.NO_OUTCOME, UploadTexts.NO_OUTCOME_DETAIL, emptyList())
        } else {
            UploadStage.Outcome(readBackOf(outcome, title))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        null
    }

    private suspend fun budgetAccountNames(): Map<Long, String> = try {
        services.connect.servedBudgetAccounts().flatMap { it.budgetAccounts }.associate { it.budgetAccountId to it.name }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        emptyMap()
    }

    /** One transaction's result in words that are true (UC-006 step 13, A8, A9; S-B-85). */
    private data class Told(val item: UploadPlanItem, val result: String, val reason: String?, val written: Boolean)

    /** Step 13 in the process that wrote it: what the Budget App answered, item by item. */
    private suspend fun written(written: Confirmation.Written, title: String): OutcomeUi {
        val names = budgetAccountNames()
        val told = written.items.map { done ->
            val (result, reason) = when (val result = done.result) {
                ItemResult.Written -> "Written" to null
                ItemResult.AlreadyPresent -> "Already in $app" to null
                is ItemResult.Rejected -> "Not written" to UploadTexts.rejected(app, result.reason)
                is ItemResult.Unknown -> if (result.left) {
                    "Outcome Unknown" to result.reason?.let { UploadTexts.retryRefused(app, it) }
                } else {
                    "Outcome Unknown · not sent" to null
                }
                is ItemResult.NotSent -> "Not sent" to UploadTexts.bounded(result.reason)
            }
            val stored = if (done.stored) reason else listOfNotNull(reason, UploadTexts.notStored(app)).joinToString(" ")
            Told(done.item, result, stored, done.result == ItemResult.Written)
        }
        val unknownLeft = written.items.count { (it.result as? ItemResult.Unknown)?.left == true }
        val notLeft = written.items.count { (it.result as? ItemResult.Unknown)?.left == false }
        val notes = buildList {
            if (unknownLeft > 0) add(UploadTexts.unknown(app, unknownLeft))
            if (notLeft > 0) add(UploadTexts.notLeft(notLeft))
            written.stopped?.let { add(UploadTexts.stopped(app, credentials = it == UploadStop.CredentialsRefused)) }
            if (!written.compared) add(UploadTexts.NOT_COMPARED)
            if (!written.finished) add(UploadTexts.NOT_FINISHED)
        }
        val clearings = written.clearings.map { it.item to (it.result == ClearingResult.Cleared) }
        return outcomeUi(title, null, told, clearings, names, notes, credentialsRefused = written.stopped == UploadStop.CredentialsRefused, readBack = false)
    }

    /** Step 13 read back: from the Sent Records and Transfer Counterparts stored, without the Budget App's reasons (BR-019). */
    private suspend fun readBackOf(outcome: UploadOutcome, title: String): OutcomeUi {
        val names = budgetAccountNames()
        val told = outcome.items.map { (item, result) ->
            when (result) {
                ReadBackOutcome.Written -> Told(item, "Written", null, written = true)
                ReadBackOutcome.AlreadyPresent -> Told(item, "Already in $app", null, written = false)
                ReadBackOutcome.Rejected -> Told(item, "Not written", UploadTexts.rejectedReadBack(app), written = false)
                ReadBackOutcome.Unknown -> Told(item, "Outcome Unknown", null, written = false)
                ReadBackOutcome.BeingWritten -> Told(item, "Being written", UploadTexts.BEING_WRITTEN, written = false)
                ReadBackOutcome.NotSent -> Told(item, "Not sent", UploadTexts.NOT_SENT_READ_BACK, written = false)
                ReadBackOutcome.SettledByTheOperator -> Told(item, "Settled by you", UploadTexts.SETTLED, written = false)
                ReadBackOutcome.SentAgainLater -> Told(item, "Sent again later", UploadTexts.SENT_AGAIN, written = false)
            }
        }
        val notes = buildList {
            if (outcome.items.any { it.second == ReadBackOutcome.Unknown }) add(UploadTexts.unknownReadBack(app))
        }
        val subtitle = UploadTexts.prepared(formats.moment(outcome.plan.preparedAt, services.clock.instant()))
        return outcomeUi(title, subtitle, told, outcome.clearings, names, notes, credentialsRefused = false, readBack = true)
    }

    private fun outcomeUi(
        title: String,
        subtitle: String?,
        told: List<Told>,
        clearings: List<Pair<UploadPlanItem, Boolean>>,
        names: Map<Long, String>,
        notes: List<String>,
        credentialsRefused: Boolean,
        readBack: Boolean,
    ): OutcomeUi {
        val written = told.filter { it.written }.mapNotNull { it.item.amount?.thousandths }
        val groups = told.groupBy { it.item.budgetAccountId }.map { (budgetAccountId, items) ->
            OutcomeGroupUi(
                name = names[budgetAccountId] ?: "Budget Account",
                tallies = items.groupingBy { it.result }.eachCount().entries.sortedBy { rank(it.key) }.map { "${it.key} ${it.value}" },
                // Every transaction that was not written is named with its result; the written ones are counted.
                items = items.filter { !it.written }.map { OutcomeItemUi(it.item.payeeSent ?: it.item.memoSent ?: "(no payee)", it.item.amount?.let(formats::difference) ?: "", it.result, it.reason) },
            )
        }
        val counterparts = if (clearings.isEmpty()) {
            null
        } else {
            OutcomeGroupUi(
                name = "Counterparts",
                tallies = listOfNotNull(
                    clearings.count { it.second }.takeIf { it > 0 }?.let { "Cleared $it" },
                    clearings.count { !it.second }.takeIf { it > 0 }?.let { "Not Cleared $it" },
                ),
                items = clearings.filter { !it.second }.map { (item, _) ->
                    val name = names[if (item.kind == UploadWriteKind.LinkedTransfer) item.transferBudgetAccountId else item.budgetAccountId] ?: "Budget Account"
                    OutcomeItemUi("$name · Transfer Counterpart", item.amount?.let { formats.amount(Amount(kotlin.math.abs(it.thousandths))) } ?: "", "Not Cleared", UploadTexts.NEXT_PLAN)
                },
            )
        }
        return OutcomeUi(
            title = title,
            subtitle = subtitle,
            writtenIn = if (written.isEmpty()) null else formats.difference(Amount(written.filter { it > 0 }.sum())).let { if (it.startsWith("+")) it else "+$it" },
            writtenOut = if (written.isEmpty()) null else formats.amount(Amount(written.filter { it < 0 }.sum())),
            groups = groups,
            counterparts = counterparts,
            notes = notes,
            actions = if (credentialsRefused) listOf(UploadAction.EnterCredentials) else emptyList(),
            readBack = readBack,
        )
    }

    private companion object {
        /** The statuses that wait for the Operator's decision (UC-008 BR-003). */
        val WAITING = setOf(
            TransactionStatus.PossibleImportByOtherPath,
            TransactionStatus.NeedsReview,
            TransactionStatus.DecisionNoLongerHolds,
            TransactionStatus.GuessedTransfer,
        )

        /** The order of the tallies: what was written first, then what was not, Outcome Unknown above what was not sent. */
        fun rank(result: String): Int = when {
            result == "Written" -> 0
            result.startsWith("Already in") -> 1
            result == "Not written" -> 2
            result == "Outcome Unknown" -> 3
            result == "Outcome Unknown · not sent" -> 4
            result == "Not sent" -> 5
            else -> 6
        }
    }
}
