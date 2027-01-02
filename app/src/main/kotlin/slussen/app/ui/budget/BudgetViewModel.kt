package slussen.app.ui.budget

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import slussen.app.ui.Formats
import slussen.app.ui.CardChip
import slussen.app.ui.ReadAgain
import slussen.app.ui.DifferenceShown
import slussen.app.ui.Texts
import slussen.app.ui.UiServices
import slussen.app.ui.WaitingEntryUi
import slussen.app.ui.components.BudgetAppLineUi
import slussen.app.ui.components.FetchButtonUi
import slussen.app.ui.upload.UploadEntryUi
import slussen.app.ui.upload.UploadTexts
import slussen.core.operation.RunningOperation
import slussen.app.ui.components.FirstUploadMatchingUi
import slussen.app.ui.fileimport.FileImportEntry
import slussen.app.ui.fileimport.FileImportTexts
import slussen.app.ui.fileimport.ImportPlace
import slussen.app.ui.fileimport.ImportBankAccount
import slussen.core.port.ServiceKey
import slussen.core.status.BankAccountStatus
import slussen.core.status.Blocked
import slussen.core.status.BudgetWorkspace
import slussen.core.status.NotYetUploaded
import slussen.core.status.Remedy
import java.time.Instant

/**
 * The action that removes a Blocked Reason (UC-008 A6). Only [available] actions start their use case; an action whose
 * use case no slice has built yet is shown with [note] instead.
 */
data class RemedyAction(
    val title: String,
    val available: Boolean,
    val service: ServiceKey?,
    val note: String?,
    /** The remedy is taken in Account Mappings (UC-009), not on a service's page. */
    val accountMappings: Boolean = false,
    /** The remedy is taken on the First Upload Matching screen (UC-008 A9). */
    val firstUploadMatching: Boolean = false,
)

/** One Blocked Reason with its action, and the advice it carries (UC-001 A19, A20). */
data class BlockedLine(val text: String, val action: RemedyAction?, val advice: String? = null)

/** One Source of the Budget (UC-008 steps 5-6, BR-003; NFR-025): a healthy one in one line, [healthy]; any other with its [health] and [freshness]. */
data class SourceCard(
    val name: String,
    val kind: String,
    val health: String,
    val freshness: String,
    val blocked: List<BlockedLine>,
    /** UC-002 step 1, S-B-34: a Transaction File Source imports for its Bank Accounts of this Budget; null for a Data Provider. */
    val fileImport: FileImportEntry? = null,
    /** NFR-025 (`budget.html#in-sync`): its Source Health and Freshness in a few words; null while it is not healthy. */
    val healthy: String? = null,
)

/** One Bank Account in the Budget's list (UC-008 step 7, BR-013, A2-A4; `budget.html#household`). */
data class BankAccountListed(
    /** The Bank Account the entry opens (`budget.html` → `bank-account.html`). */
    val bankAccountId: Long,
    val name: String,
    /** Its Account Balance, or that it is not known (A4). */
    val balance: String,
    /** BR-005: the difference from its Budget Account, or why it is hidden. */
    val difference: DifferenceShown? = null,
    /** BR-003: what of it is not yet uploaded or waits for a decision, without a count of none. */
    val chips: List<CardChip> = emptyList(),
    /** What differs from what stands above the list: its Budget Account's name, its own check time, its Source Health. */
    val notes: List<String> = emptyList(),
    val blocked: List<BlockedLine> = emptyList(),
    /** UC-001 A21: the balance its last Fetch reported in another currency, or null. */
    val balanceNotice: String? = null,
)

/** UC-008 BR-003 (`budget.html#sent-before-the-move`): sends counted in this Budget whose Bank Account moved out of it. */
data class SentBeforeTheMoveCard(val bankAccountId: Long, val name: String, val mapping: String, val counts: String, val why: String)

/** One Budget's workspace (UC-008 steps 4-8, BR-007). */
data class BudgetUi(
    val title: String,
    val subtitle: String,
    val sources: List<SourceCard>,
    /** BR-013: the shared times above the list of Bank Accounts. */
    val listTimes: String = "Bank Accounts",
    val bankAccounts: List<BankAccountListed>,
    /** UC-008 BR-003: beside the [bankAccounts], so that the counts of the Budget equal the sum of the lines. */
    val sentBeforeTheMove: List<SentBeforeTheMoveCard> = emptyList(),
    /** UC-006 step 1, BR-002: the Upload action, only while there is something to upload. */
    val upload: slussen.app.ui.upload.UploadEntryUi? = null,
    /** UC-006 BR-002: the quiet words in place of the Upload action; null while it is offered or Uploads wait. */
    val nothingToUpload: String? = null,
    /** UC-006 BR-019: the latest Upload holds a rejected or Outcome Unknown item: the banner that leads to its outcome; null otherwise. */
    val uploadProblem: String? = null,
    /** UC-006 BR-019: the quiet link to the outcome of the latest confirmed Upload Plan; null while none is stored. */
    val lastUpload: String? = null,
    /** UC-008 A8, BR-006, BR-009 (`budget.html#recovery-blocked`): Uploads wait for First Upload Matching; null while none is open. */
    val firstUploadMatching: FirstUploadMatchingUi? = null,
    /** FR-040, UC-003 (`budget.html`, the states of Read again): the line of the Budget App with Read again and its answer. */
    val budgetAppLine: BudgetAppLineUi = BudgetAppLineUi("", FetchButtonUi("", enabled = false, running = false)),
    /** UC-003 step 7, A1 step 2: that this Budget's statuses were never given, or that a read failed since; null while the read above says it all. */
    val statuses: String? = null,
    /** UC-003 A1 step 2, S-T-08 (`budget.html#first-read-failed`): its Bank Transactions not compared yet; null when none is. */
    val notComparedYet: String? = null,
    /** UC-003 A1 step 2: the remedy of statuses that are not current, a read of the Budget App; null while they are. */
    val readAgainNote: String? = null,
    /** UC-003 BR-016 (`budget.html#period-read-owed`): a read of the read period is owed, with why and the next action; null otherwise. */
    val periodReadOwed: Pair<String, String>? = null,
    /** UC-008 BR-013, UC-005 BR-017: the one entry to what waits for a decision; null while nothing does. */
    val waiting: WaitingEntryUi? = null,
)

/** A Budget tab (UC-008 steps 4-8), from stored data only. */
class BudgetViewModel(private val services: UiServices, private val budgetId: Long) : ViewModel() {
    private val mutableState = MutableStateFlow<BudgetUi?>(null)
    val state: StateFlow<BudgetUi?> = mutableState

    /** NFR-023: the stored status of the Budget could not be read; said on the tab, never a crash; null otherwise. */
    private val mutableFailure = MutableStateFlow<String?>(null)
    val failure: StateFlow<String?> = mutableFailure

    companion object {
        /** NFR-023: the stored status of the Budget could not be read. */
        const val NOT_READ = "The stored status of this Budget could not be read; nothing was changed. Open the Budget again to see it."
    }

    /** ADR-007 §1: the operation that runs now. */
    private var running: RunningOperation? = services.running.value

    /** FR-040: Read the Budget App again, at the line of the Budget App of this tab. */
    private val reading = ReadAgain(services)

    /** The line of the Budget App as the stored status gives it, and the Budget App's name. */
    private var budgetAppStatus = ""
    private var budgetAppName = ""

    init {
        viewModelScope.launch {
            services.running.collect { now ->
                running = now
                mutableState.value = mutableState.value?.copy(budgetAppLine = budgetAppLine())
            }
        }
        viewModelScope.launch {
            // NFR-023: when an operation ends, whichever screen started it, the stored status it changed is shown again.
            services.ended.drop(1).collect { if (!reading.pending && mutableState.value != null) reload() }
        }
    }

    /** Shows the stored status again; a storage that cannot be read leaves the tab as it is, never a crash (NFR-023). */
    private suspend fun reload() {
        try {
            show()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Unit
        }
    }

    private fun budgetAppLine() = reading.line(budgetAppStatus, running, budgetAppName)

    /**
     * FR-040, UC-003 trigger: the Operator reads the Budget App again from this tab; every Budget is read and no Bank is
     * contacted. Its line shows at once that it reads, or what it waits for, then its answer (NFR-023, UX-12).
     */
    fun readAgain() {
        val current = mutableState.value ?: return
        if (!current.budgetAppLine.button.enabled || !reading.begin()) return
        mutableState.value = current.copy(budgetAppLine = budgetAppLine())
        viewModelScope.launch {
            reading.run(budgetAppName)
            try {
                show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // NFR-023: the stored status could not be read again; said at the line, never a crash.
                reading.statusNotRead()
                mutableState.value = mutableState.value?.copy(budgetAppLine = budgetAppLine())
            }
        }
    }

    /** Opens the tab; a storage that cannot be read is said on the tab, never a crash (NFR-023). */
    fun load() {
        viewModelScope.launch {
            try {
                show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableFailure.value = NOT_READ
            }
        }
    }

    private suspend fun show() {
        run {
            val formats = services.formats
            val now = services.clock.instant()
            val workspace = services.status.workspace(budgetId)
            budgetAppName = workspace.budgetAppName
            budgetAppStatus = Texts.budgetAppReadOf(workspace.summary.statusesAsOf, workspace.budgetAppName, formats, now)
            val serviceByName = services.settingsOverview.entries().entries
                .mapNotNull { entry -> entry.service?.let { entry.name to it } }.toMap()
            // NFR-023 (review 4a): every read that suspends comes before the state is built, so that a line that changed meanwhile, such as Read again, is not overwritten.
            val guessed = guessedTransfers()
            val notListed = quietly(emptySet()) { services.bankAccountsNotListed() }
            val lastUpload = quietly(null) { services.uploads?.outcome(budgetId) }
            val toClear = quietly(0) { services.uploads?.counterpartsToClear(budgetId) ?: 0 }
            fun lines(blocked: List<Blocked>, dataProvider: ServiceKey?) =
                blocked.map { BlockedLine(Texts.blocked(it, formats), remedyAction(it, serviceByName[it.subject] ?: dataProvider), Texts.advice(it, formats)) }
            mutableFailure.value = null
            mutableState.value = BudgetUi(
                title = workspace.summary.name,
                subtitle = "Budget · ${workspace.summary.currency.code}",
                listTimes = Texts.listTimes(workspace.checkedAt, workspace.summary.statusesAsOf, workspace.budgetAppName, formats, now),
                sources = workspace.sources.map { source ->
                    SourceCard(
                        name = source.name,
                        kind = when {
                            source.isFileFormat -> "Transaction Files"
                            source.balanceOnly -> "Data Provider · Account Balance only"
                            else -> "Data Provider"
                        },
                        health = if (source.isFileFormat) Texts.fileHealth(source.health, formats) else Texts.health(source.health, formats),
                        freshness = if (source.isFileFormat) FileImportTexts.freshness(source.freshness, formats) else freshness(source.freshness, formats),
                        // UC-008 BR-003: On a Budget tab, each healthy Source shows its Source Health and Freshness concisely in one summary block.
                        healthy = Texts.healthyInShort(source.health, formats, now)?.takeIf { source.blocked.isEmpty() }?.let { health ->
                            listOfNotNull(health, source.freshness?.let { "data as of ${formats.moment(it, now)}" }, "Account Balance only".takeIf { source.balanceOnly }).joinToString(" · ")
                        },
                        blocked = lines(source.blocked, dataProvider = null),
                        // S-B-34: later files are imported from the Bank Account's Transaction File Source on its Budget's tab.
                        fileImport = source.fileFormatId?.let { fileFormatId ->
                            FileImportEntry(
                                ImportPlace.Source(budgetId, fileFormatId),
                                workspace.bankAccounts.filter { it.fileFormatId == fileFormatId }.map { ImportBankAccount(it.bankAccountId, it.name) },
                            )
                        },
                    )
                },
                bankAccounts = workspace.bankAccounts.map { account ->
                    BankAccountListed(
                        bankAccountId = account.bankAccountId,
                        name = account.name,
                        balance = Texts.listBalance(account.accountBalance, formats),
                        difference = Texts.differenceShown(account.balance, account.accountBalance, formats),
                        // UX-27 (review B6 F8): of what waits, the Transfer Legs of Guessed Transfers are counted apart.
                        chips = Texts.listChips(account.notYetUploaded, account.notComparedYet, guessed?.legsByBankAccount?.get(account.bankAccountId) ?: 0),
                        notes = notes(account, workspace, formats, now),
                        blocked = lines(account.blocked, account.dataProviderId?.let(ServiceKey::dataProvider)) +
                            notListedLine(account.bankAccountId in notListed, account.name, workspace.budgetAppName),
                        balanceNotice = account.balanceInOtherCurrency?.let { Texts.balanceInOtherCurrencyNotice(it, formats) },
                    )
                },
                // UC-008 BR-003: What is counted here though its Bank Account moved on, so that the counts equal the sum of the lines.
                sentBeforeTheMove = workspace.sentBeforeTheMove.map {
                    SentBeforeTheMoveCard(it.bankAccountId, it.name, Texts.mappedInto(it.mappedInto), counts(it.notYetUploaded), Texts.countedHere(workspace.summary.name))
                },
                // UC-006 BR-002: The Upload action is a primary action only while the Budget has at least one Eligible Transaction or a Transfer Counterpart to mark Cleared; while 0 exist, the tab shows quiet words instead.
                upload = UploadTexts.entry(workspace.summary.notYetUploaded.eligible, toClear)
                    ?.takeIf { workspace.firstUploadMatching == null }
                    ?.let { UploadEntryUi(it, budgetId, workspace.summary.name) },
                nothingToUpload = UploadTexts.NOTHING_TO_UPLOAD
                    .takeIf { workspace.firstUploadMatching == null && UploadTexts.entry(workspace.summary.notYetUploaded.eligible, toClear) == null },
                // UC-006 BR-019: A prominent banner leads to the outcome while it holds any rejected or Outcome Unknown item; an all-confirmed outcome has only a quiet link at the bottom of the tab.
                uploadProblem = lastUpload?.let(UploadTexts::problem),
                lastUpload = lastUpload?.let { UploadTexts.lastUpload(it, formats) },
                // UC-008 BR-009: The Budget shows that its Uploads wait for First Upload Matching, as information, never as an error.
                firstUploadMatching = workspace.firstUploadMatching?.let { Texts.firstUploadMatching(it, workspace.budgetAppName) },
                budgetAppLine = budgetAppLine(),
                statuses = Texts.statusesAsOf(workspace.summary.statusesAsOf, workspace.budgetAppName, formats, now)
                    .takeIf { Texts.statusesNeedANote(workspace.summary.statusesAsOf) },
                notComparedYet = Texts.notComparedYet(workspace.summary.notComparedYet, workspace.budgetAppName),
                readAgainNote = Texts.readAgainNote(workspace.summary, workspace.budgetAppName),
                periodReadOwed = Texts.periodReadOwed(workspace.summary, workspace.budgetAppName, formats, now),
                waiting = Texts.waitingEntry(workspace.summary.notYetUploaded.waitingForDecision, guessed?.transfers),
            )
        }
    }

    // UC-008 BR-003: On the Budget's list, a healthy Bank Account whose Source Health and Freshness match its Source omits them; full Source Health and Freshness are in the Bank Account's detail view.
    /** What of [account] differs from what its Source and the shared times above the list say already (BR-013, NFR-025). */
    private fun notes(account: BankAccountStatus, workspace: BudgetWorkspace, formats: Formats, now: Instant): List<String> = buildList {
        if (!account.budgetAccountName.equals(account.name, ignoreCase = true)) add("→ ${account.budgetAccountName}")
        val balance = account.accountBalance
        if (balance?.outdated == true) add("as of ${balance.reportedOn?.let { formats.day(it, formats.today(now)) } ?: formats.moment(balance.reportedAt, now)}")
        // UC-008 BR-013: A Bank Account whose Account Balance came with another Fetch shows the start of that Fetch on its own entry when the shown times differ.
        account.checkedAt?.let { formats.moment(it, now) }?.takeIf { own -> own != workspace.checkedAt?.let { formats.moment(it, now) } }?.let { add("checked $it") }
        val source = workspace.sources.firstOrNull {
            if (account.fileFormatId != null) it.fileFormatId == account.fileFormatId else it.dataProviderId != null && it.dataProviderId == account.dataProviderId
        }
        val own = Texts.healthyInShort(account.health, formats, now)
        // A Blocked Reason of the Bank Account, or of its Source, says what is wrong; here only what neither says.
        if (account.blocked.isEmpty() && source?.blocked.isNullOrEmpty() && own != source?.let { Texts.healthyInShort(it.health, formats, now) }) {
            add(own ?: if (account.fileFormatId != null) Texts.fileHealth(account.health, formats) else Texts.health(account.health, formats))
        }
    }

    /** UC-008 BR-003, UX-27: the Guessed Transfers of the Budget, and their Transfer Legs by Bank Account; null when they cannot be read (NFR-023). */
    private class Guessed(val transfers: Int, val legsByBankAccount: Map<Long, Int>)

    private suspend fun guessedTransfers(): Guessed? = quietly(null) {
        val view = services.transfers.of(budgetId)
        Guessed(
            view.guessedTransfers,
            view.transfers.flatMap { it.legs }.filter { it.status == slussen.core.port.TransactionStatus.GuessedTransfer }.groupingBy { it.bankAccountId }.eachCount(),
        )
    }

    private fun counts(counts: NotYetUploaded) = Texts.counts(counts, notComparedYet = 0)

    /** NFR-023: a read for a line of the tab that fails leaves that line out, never the tab. */
    private suspend fun <T> quietly(otherwise: T, read: suspend () -> T): T = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        otherwise
    }

    private fun freshness(at: Instant?, formats: Formats) =
        at?.let { "Freshness: data as of ${formats.dateTime(it)}" } ?: "Freshness: no data yet"
}

/**
 * UC-008 A6: the remedy of a Blocked Reason starts its use case; of those, this build has Manage Service Credentials
 * Fetch Transactions and Grant Bank Consent, all on the service's page in Settings ([service]: the service the Blocked Reason names,
 * or the Data Provider of the Bank Account it names). A remedy this build does not have says so plainly (P9-13).
 */
fun remedyAction(blocked: Blocked, service: ServiceKey?): RemedyAction? {
    val title = Texts.remedy(blocked.remedy) ?: return null
    return when (blocked.remedy) {
        Remedy.EnterCredentials -> RemedyAction(title, available = true, service = service, note = null)
        // UC-008 BR-006: A failed Fetch, a Bank Account not delivered and the Bank's sign-in (after signing in) are removed by fetching again.
        Remedy.FetchAgain, Remedy.SignInAtDataProvider -> RemedyAction(title, available = service != null, service = service, note = null)
        // UC-007 BR-003: a missing or expired Bank Consent is granted or renewed on its Data Provider's page (UC-008 A6).
        Remedy.GrantBankConsent -> RemedyAction(title, available = service != null, service = service, note = null)
        // steps 2-7, A8 of UC-009: identifying a Bank Account and moving its Account Mapping are done in Account Mappings.
        Remedy.IdentifyBankAccount, Remedy.MoveAccountMapping ->
            RemedyAction(title, available = true, service = null, note = "in Account Mappings", accountMappings = true)
        // A9 of UC-008: Start First Upload Matching opens the screen that compares with the Budget App and confirms.
        Remedy.StartFirstUploadMatching -> RemedyAction(title, available = true, service = null, note = null, firstUploadMatching = true)
        Remedy.WaitUntilItEnds -> null
        // UC-008 BR-006: Start Over is in Settings (UC-010 A12).
        Remedy.StartOver -> RemedyAction(title, available = false, service = null, note = "in Settings")
    }
}

/** UC-008 BR-006 (G-45): the Blocked Reason of a Bank Account whose Budget Account the Budget App no longer lists, with its remedy. */
fun notListedLine(notListed: Boolean, bankAccountName: String, budgetAppName: String): List<BlockedLine> =
    if (!notListed) {
        emptyList()
    } else {
        listOf(
            BlockedLine(
                Texts.budgetAccountNotListed(bankAccountName, budgetAppName),
                RemedyAction(Texts.remedy(Remedy.MoveAccountMapping)!!, available = true, service = null, note = "in Account Mappings", accountMappings = true),
            ),
        )
    }
