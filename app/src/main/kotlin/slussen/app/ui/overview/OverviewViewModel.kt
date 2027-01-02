package slussen.app.ui.overview

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import slussen.app.ui.ReadAgain
import slussen.app.ui.Texts
import slussen.core.port.ServiceKey
import slussen.app.ui.UiServices
import slussen.app.ui.components.BudgetAppLineUi
import slussen.core.status.StatusesAsOf
import slussen.app.ui.service.FetchWarningUi
import slussen.core.fetch.FetchReport
import slussen.core.fetch.FetchStart
import slussen.core.status.BalancesText
import slussen.core.status.BlockedReason
import slussen.core.status.FirstRunCard
import slussen.core.status.Overview
import slussen.core.operation.OperationKind
import slussen.core.operation.RunningOperation
import slussen.app.ui.components.FetchButtonUi
import slussen.app.ui.components.FetchResultKind
import slussen.app.ui.components.FetchResultUi
import slussen.app.ui.components.FirstUploadMatchingChip
import slussen.app.ui.components.FirstUploadMatchingUi

/** One Budget on the Overview: counts and blocked states only (UC-008 step 1, BR-007). */
data class BudgetLine(
    val budgetId: Long,
    val name: String,
    val currency: String,
    val counts: String,
    val blocked: List<String>,
    /** BR-006, BR-009 (`overview.html#recovery`): "Uploads wait for First Upload Matching" in its tone, or null. */
    val firstUploadMatching: FirstUploadMatchingChip? = null,
    /** UC-003 step 7, A1 step 2 (`overview.html#read-one-failed`): when its statuses were given, where the line below the Budgets does not say it. */
    val statuses: String? = null,
    /** UC-003 A1 step 2: the remedy of statuses that are not current, a read of the Budget App; null while they are. */
    val readAgainNote: String? = null,
    /** Whether something of it waits for the Operator's decision, so that its card stands out. */
    val waits: Boolean = false,
)

/** A notice of the Overview: its [title] and what it means with what comes next, the [detail] (NFR-023). */
data class NoticeUi(val title: String, val detail: String)

/** UC-008 A10, BR-011 (`overview.html#new-installation`, `#first-run-next`): the one card that leads to Settings. */
data class FirstRunUi(val title: String, val next: String, val then: String?)

/** What the Overview shows when Slussen opens (UC-008 steps 1-3, A1, A7, A8, A10). */
data class OverviewUi(
    val heading: String,
    /** FR-040, UC-003 (`overview.html#read-one-failed`): the line of the Budget App with Read again and its answer. */
    val budgetAppLine: BudgetAppLineUi,
    /** A1, BR-012 (`overview.html#damaged`, `#damaged-critical`): one notice for each part that could not be read. */
    val unreadableNotices: List<NoticeUi>,
    /** A8, BR-009: First Upload Matching with its explanation, reason lines and action; null while none is open. */
    val firstUploadMatching: FirstUploadMatchingUi?,
    /** A7, BR-010 (`overview.html#backup-warning`): the backup size warning, or null. */
    val backupWarning: NoticeUi?,
    /** Step 2, UC-008 BR-002: each Bank Consent that expires within the consent warning lead time, with its renew action (UC-007 BR-003). */
    val expiringConsents: List<ExpiringConsentUi>,
    val budgets: List<BudgetLine>,
    val noBankAccountAdded: Boolean,
    val message: String?,
    /** UC-001 A11: the Fetch of all Data Providers is offered. */
    val canFetch: Boolean,
    /** P9-16: the Fetch button, "Fetching <Data Provider>…" with progress and disabled while a Fetch runs. */
    val fetchButton: FetchButtonUi,
    /** UC-001 A11, P9-16: the result of the last tap, one per Data Provider. */
    val fetchResults: List<FetchResultUi>,
    /** UC-001 A16: the warning of a Data Provider the Operator confirms before it is fetched, or null. */
    val fetchWarning: FetchWarningUi?,
    /** A10, BR-011: while no Bank Account is added, the only thing shown; null from the first added Bank Account on. */
    val firstRun: FirstRunUi? = null,
    /** UC-003 step 7: when the statuses of the Budgets were given, once for all that share it; null while none has any. */
    val statuses: String? = null,
    /** UC-015: the answer of Copy balances, in place; null before a tap. */
    val copied: CopiedUi? = null,
    /** UC-001 BR-014: the stored Fetch Schedule; the question about notifications is asked only while it is above 0. */
    val fetchSchedule: Int = 0,
)

/** UC-015 steps 2-3, A4: what Copy balances came to; [done] false when nothing was copied. */
data class CopiedUi(val text: String, val done: Boolean)

/** Step 2: an expiring Bank Consent with its renew action, which opens the sheet of its Bank on its Data Provider's page (UC-007 BR-003). */
data class ExpiringConsentUi(val text: String, val action: String, val service: ServiceKey, val bankId: Long)

/** UC-001 BR-014 (`overview.html#notification-ask`): when the Overview asks the device's one question about notifications. Pure. */
object NotificationQuestion {
    // UC-001 BR-014: Slussen asks once, when the Overview opens while the Fetch Schedule is above 0, Slussen's notifications are not allowed and the device has no answer of the Operator to that question yet; it keeps nothing of its own about the question.
    /**
     * Whether to ask, with the stored [fetchSchedule], whether notifications are [allowed], whether the device asks the
     * Operator before an app shows notifications ([deviceAsks], Android 13 and later), and whether it has the Operator's
     * answer already ([deviceHasAnswer]).
     */
    fun ask(fetchSchedule: Int, allowed: Boolean, deviceAsks: Boolean, deviceHasAnswer: Boolean): Boolean =
        fetchSchedule > 0 && !allowed && deviceAsks && !deviceHasAnswer
}

/** The Overview tab (UC-008), from stored data only. */
class OverviewViewModel(private val services: UiServices) : ViewModel() {
    private val mutableState = MutableStateFlow<OverviewUi?>(null)
    val state: StateFlow<OverviewUi?> = mutableState

    /** NFR-023 (review 6): why the screen could not be shown, with the next action, while its stored data cannot be read. */
    private val mutableNotOpened = MutableStateFlow<String?>(null)
    val notOpened: StateFlow<String?> = mutableNotOpened

    private var opened = false

    /** UC-001 A11, P9-16: the result of the last tap, one per Data Provider. */
    private var fetchResults: List<FetchResultUi> = emptyList()

    /** P9-16: the taps of this screen, so that every result is shown as new. */
    private var taps = 0

    /** UC-015: the answer of the last Copy balances, until the Overview is opened again. */
    private var copied: CopiedUi? = null

    /** True while the text is put together, so that a second tap copies nothing twice. */
    private var copying = false

    /** UC-001 A16: the Data Providers that warned and wait for the Operator's confirmation, first one shown. */
    private var pendingWarnings: List<FetchWarningUi> = emptyList()

    /** P9-16, ADR-007 §1: the operation that runs now. */
    private var running: RunningOperation? = services.running.value

    /** FR-040: Read the Budget App again, at the line of the Budget App. */
    private val reading = ReadAgain(services)

    /** The line of the Budget App as the stored status gives it, and the Budget App's name. */
    private var budgetAppStatus = ""
    private var budgetAppName = ""

    init {
        viewModelScope.launch {
            services.running.collect { now ->
                running = now
                mutableState.value = mutableState.value?.let {
                    it.copy(fetchButton = fetchButton(it.canFetch), budgetAppLine = budgetAppLine())
                }
            }
        }
        viewModelScope.launch {
            // NFR-023: when an operation ends, whichever screen started it, the stored status it changed is shown again.
            services.ended.drop(1).collect { if (!reading.pending && mutableState.value != null) reload() }
        }
    }

    /** Shows the stored status again; a storage that cannot be read leaves the screen as it is, never a crash (NFR-023). */
    private suspend fun reload() {
        try {
            show(services.status.overview())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Unit
        }
    }

    private fun budgetAppLine() = reading.line(budgetAppStatus, running, budgetAppName)

    /**
     * FR-040, UC-003 trigger: the Operator reads the Budget App again; no Bank is contacted. Its line shows at once that
     * it reads, or what it waits for, then its answer; the stored status is shown again afterwards (NFR-023, UX-12).
     */
    fun readAgain() {
        val current = mutableState.value ?: return
        if (current.firstRun != null || !current.budgetAppLine.button.enabled || !reading.begin()) return
        mutableState.value = current.copy(budgetAppLine = budgetAppLine())
        viewModelScope.launch {
            reading.run(budgetAppName)
            try {
                show(services.status.overview())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // NFR-023: the stored status could not be read again; said at the line, never a crash.
                reading.statusNotRead()
                mutableState.value = mutableState.value?.copy(budgetAppLine = budgetAppLine())
            }
        }
    }

    // UC-015 BR-003: Slussen changes nothing in the Budget App here; it only puts together what it last stored (BR-002).
    /** UC-015: the Operator copies the Account Balances of every Budget as text; the answer stands at the action (step 3, A4, NFR-023). */
    fun copyBalances() {
        if (copying || mutableState.value == null) return
        copying = true
        viewModelScope.launch {
            copied = try {
                val text = BalancesText.of(services.status.balances(), services.clock.instant(), services.formats.zone)
                when {
                    text == null -> CopiedUi(Texts.NOTHING_TO_COPY, done = false)
                    services.copyText(text.text) -> CopiedUi(Texts.balancesCopied(text), done = true)
                    else -> CopiedUi(Texts.BALANCES_NOT_COPIED, done = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                CopiedUi(Texts.BALANCES_NOT_COPIED, done = false)
            } finally {
                copying = false
            }
            mutableState.value = mutableState.value?.copy(copied = copied)
        }
    }

    /** UC-008 steps 1-3: the first load of a session records its start; later loads only read the stored status again. */
    fun load() {
        copied = null
        viewModelScope.launch {
            try {
                show(if (opened) services.status.overview() else services.status.open().also { opened = true })
                mutableNotOpened.value = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // NFR-023 (review 6): an Overview never shown says why, with the next action; one shown keeps what it shows.
                if (mutableState.value == null) mutableNotOpened.value = NOT_OPENED
            }
        }
    }

    /** P9-16 (`budget.html#fetch-states`): "Fetching <Data Provider>…", disabled, while a Fetch runs. */
    private fun fetchButton(canFetch: Boolean): FetchButtonUi {
        val now = running
        return if (now != null && now.kind == OperationKind.Fetch) {
            FetchButtonUi(Texts.fetching(now), enabled = false, running = true)
        } else {
            FetchButtonUi(FETCH_ALL, enabled = canFetch, running = false)
        }
    }

    /**
     * UC-008 BR-006 (G-45): for each Budget, the names of its Bank Accounts mapped into a Budget Account the Budget App's
     * latest list lacked, known in this process only; none when that cannot be read, as on the Budget tab.
     */
    private suspend fun notListedByBudget(overview: Overview): Map<Long, List<String>> = try {
        val notListed = services.bankAccountsNotListed()
        if (notListed.isEmpty()) {
            emptyMap()
        } else {
            overview.budgets.associate { budget ->
                budget.budgetId to services.status.workspace(budget.budgetId).bankAccounts.filter { it.bankAccountId in notListed }.map { it.name }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        emptyMap()
    }

    private suspend fun show(overview: Overview) {
        val firstRun = overview.firstRun
        if (firstRun != null) {
            showFirstRun(overview, firstRun)
            return
        }
        // NFR-023: every read that suspends comes before the state is built.
        val notListed = notListedByBudget(overview)
        val formats = services.formats
        val firstUploadMatching = overview.firstUploadMatching
        val now = services.clock.instant()
        budgetAppName = overview.budgetAppName
        // A1 step 2 of UC-003: the line names the Budgets whose read failed since their last successful read.
        budgetAppStatus = Texts.budgetAppRead(
            overview.budgetAppRead,
            overview.budgets.count { it.statusesAsOf != StatusesAsOf.NothingToCompare },
            overview.budgetAppName,
            formats,
            now,
        )
        // UC-008 BR-007: The overview presents the time of the read once, and a Budget's own only where it differs (NFR-025).
        val statuses = overview.budgets.filter { it.statusesAsOf is StatusesAsOf.LastRead && !Texts.statusesNeedANote(it.statusesAsOf) }
            .maxByOrNull { (it.statusesAsOf as StatusesAsOf.LastRead).readAt }
            ?.let { Texts.statusesAsOf(it.statusesAsOf, overview.budgetAppName, formats, now) }
        mutableState.value = OverviewUi(
            heading = "Overview · ${formats.dateTime(now)} · device time",
            budgetAppLine = budgetAppLine(),
            statuses = statuses,
            copied = copied,
            unreadableNotices = overview.unreadable.map { Texts.unreadableNotice(it, firstUploadMatchingShown = firstUploadMatching != null) },
            // UC-008 BR-009: Every opening shows that Uploads wait for First Upload Matching, as information, never as an error.
            firstUploadMatching = firstUploadMatching?.let { Texts.firstUploadMatching(it, overview.budgetAppName) },
            backupWarning = overview.backupWarning?.let {
                NoticeUi(
                    "Backed-up data nears Android's backup limit",
                    "${formats.megabytes(it.backedUpBytes)} of ${formats.megabytes(it.limitBytes)}, Android's limit · above it " +
                        "Android backs up nothing · ${Texts.NO_BACKUP_ACTION}",
                )
            },
            // UC-008 BR-002: each expiring Bank Consent with its expiry date and the renew action (UC-007 BR-003).
            expiringConsents = overview.expiringBankConsents.map {
                ExpiringConsentUi(
                    "Bank Consent of ${it.bankName} through ${it.dataProviderName} expires ${formats.date(it.expiresAt)}",
                    "Renew",
                    ServiceKey.dataProvider(it.dataProviderId),
                    it.bankId,
                )
            },
            budgets = overview.budgets.map { budget ->
                BudgetLine(
                    budgetId = budget.budgetId,
                    name = budget.name,
                    currency = budget.currency.code,
                    // A1 of UC-003 (S-T-08): a Bank Transaction not compared yet is counted neither as Eligible nor as waiting.
                    counts = Texts.counts(budget.notYetUploaded, budget.notComparedYet),
                    blocked = (
                        budget.blocked.filterNot { it.reason == BlockedReason.UploadsWaitForFirstUploadMatching }
                            .map { blocked -> "Blocked: ${blocked.subject}, ${Texts.blockedReason(blocked)}" } +
                            // UC-008 BR-006: a Bank Account whose Budget Account the Budget App no longer lists is blocked too.
                            notListed[budget.budgetId].orEmpty().map { Texts.budgetAccountNotListedOnOverview(it, overview.budgetAppName) }
                        ).distinct(),
                    // UC-008 BR-006: The Blocked Reason "Uploads wait for First Upload Matching", in the tone of BR-009.
                    firstUploadMatching = firstUploadMatching?.takeIf {
                        budget.blocked.any { it.reason == BlockedReason.UploadsWaitForFirstUploadMatching }
                    }?.let { FirstUploadMatchingChip(Texts.UPLOADS_WAIT_FOR_FIRST_UPLOAD_MATCHING, it.tone) },
                    statuses = Texts.statusesAsOf(budget.statusesAsOf, overview.budgetAppName, formats, now)?.takeIf { it != statuses },
                    waits = budget.notYetUploaded.waitingForDecision > 0,
                    readAgainNote = Texts.readAgainNote(budget, overview.budgetAppName),
                )
            },
            noBankAccountAdded = overview.noBankAccountAdded,
            message = null,
            canFetch = true,
            fetchButton = fetchButton(canFetch = true),
            fetchResults = fetchResults,
            fetchWarning = pendingWarnings.firstOrNull(),
            fetchSchedule = overview.fetchSchedule,
        )
    }

    // UC-008 BR-011: While no Bank Account is added, the Overview shows nothing but the notices of stored data that could not be read and below them the card that leads to Settings and names the next thing, not even First Upload Matching.
    private fun showFirstRun(overview: Overview, card: FirstRunCard) {
        val (next, then) = card.next?.let(Texts::next) ?: ("Next: open Settings" to null)
        mutableState.value = OverviewUi(
            heading = "Overview · ${services.formats.dateTime(services.clock.instant())} · device time",
            budgetAppLine = BudgetAppLineUi("", FetchButtonUi(Texts.readAgain(overview.budgetAppName), enabled = false, running = false)),
            unreadableNotices = overview.unreadable.map { Texts.unreadableNotice(it, firstUploadMatchingShown = false) },
            firstUploadMatching = null,
            backupWarning = null,
            expiringConsents = emptyList(),
            budgets = emptyList(),
            noBankAccountAdded = overview.noBankAccountAdded,
            message = null,
            canFetch = false,
            fetchButton = fetchButton(canFetch = false),
            fetchResults = emptyList(),
            fetchWarning = null,
            firstRun = FirstRunUi("Set up Slussen in Settings", next, then),
            fetchSchedule = overview.fetchSchedule,
        )
    }

    /** UC-001 A11: the Operator starts a Fetch of all Data Providers; the stored status is shown again afterwards. */
    fun fetchAll() {
        if (mutableState.value?.fetchButton?.enabled != true) return
        val tap = ++taps
        // P9-16: the result of the earlier tap goes while this one runs.
        fetchResults = emptyList()
        mutableState.value = mutableState.value?.copy(fetchResults = fetchResults, message = null)
        viewModelScope.launch {
            when (val start = stoppedOr { services.fetch.fetchAll() }) {
                null -> fetchResults = listOf(stopped(tap))
                is FetchStart.Unavailable ->
                    fetchResults = listOf(FetchResultUi(Texts.refusal(start.reason), null, FetchResultKind.NotFetched, tap))
                is FetchStart.Ran -> {
                    fetchResults = start.reports.filterNot { it.asksFirst() }.map { onOverview(it, tap) }
                    pendingWarnings = start.reports.mapNotNull { question(it) }
                }
            }
            reload()
            mutableState.value = mutableState.value?.copy(fetchResults = fetchResults, fetchWarning = pendingWarnings.firstOrNull())
        }
    }

    /** NFR-023: the outcome of [fetch], or null when it stopped because the stored data could not be used. */
    private suspend fun stoppedOr(fetch: suspend () -> FetchStart): FetchStart? =
        try {
            fetch()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            null
        }

    /** NFR-023: a Fetch that stopped may have stored part of what it read, so the answer says only that it stopped. */
    private fun stopped(tap: Int) = FetchResultUi(
        "The Fetch stopped: Slussen could not use the data stored on this device",
        "Fetch again; Recent Fetches shows what was stored.",
        FetchResultKind.Failed,
        tap,
    )

    /** UC-001 A11 (P9-16), UC-008 BR-007: on the Overview each result names its Data Provider and is concise; its page says all of it. */
    private fun onOverview(report: FetchReport, tap: Int): FetchResultUi =
        Texts.fetchResultInShort(report, services.formats, tap)

    /** UC-001 A16: the Operator confirms the Fetch of the Data Provider that warned. */
    fun confirmFetch() {
        val warning = pendingWarnings.firstOrNull() ?: return
        pendingWarnings = pendingWarnings.drop(1)
        val tap = ++taps
        viewModelScope.launch {
            val start = stoppedOr {
                services.fetch.fetch(warning.service, confirmedDespiteWarning = warning.confirmsWarning, confirmedUnattended = warning.confirmsUnattended)
            }
            when (start) {
                null -> fetchResults = fetchResults + stopped(tap)
                is FetchStart.Unavailable ->
                    fetchResults = fetchResults + FetchResultUi(Texts.refusal(start.reason), null, FetchResultKind.NotFetched, tap)
                is FetchStart.Ran -> {
                    fetchResults = fetchResults + start.reports.filterNot { it.asksFirst() }.map { onOverview(it, tap) }
                    // A22 after A16: a Fetch confirmed despite the warning can still ask whether to read a Bank that counts it as unattended.
                    pendingWarnings = start.reports.mapNotNull { question(it) } + pendingWarnings
                }
            }
            reload()
            mutableState.value = mutableState.value?.copy(fetchResults = fetchResults, fetchWarning = pendingWarnings.firstOrNull())
        }
    }

    /** UC-001 A16, A22 step 1: a report that asks the Operator before anything is sent. */
    private fun FetchReport.asksFirst(): Boolean = this is FetchReport.WarningToConfirm || this is FetchReport.UnattendedToConfirm

    private fun question(report: FetchReport): FetchWarningUi? = when (report) {
        is FetchReport.WarningToConfirm -> Texts.fetchWarning(report, services.formats)
        is FetchReport.UnattendedToConfirm -> Texts.fetchWarning(report)
        else -> null
    }

    /** UC-001 A16, A22: the Operator cancels; that Data Provider is not fetched. */
    fun cancelFetch() {
        pendingWarnings = pendingWarnings.drop(1)
        mutableState.value = mutableState.value?.copy(fetchWarning = pendingWarnings.firstOrNull())
    }

    private companion object {
        const val FETCH_ALL = "Fetch all Data Providers"
        const val NOT_OPENED =
            "The Overview could not be shown: the status stored on this device could not be read, and nothing was changed. Tap Try again."
    }
}
