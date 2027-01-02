package slussen.app.ui

import slussen.core.connection.PairOutcome
import slussen.core.credential.CredentialOutcome
import slussen.core.credential.CredentialStatus
import slussen.core.fetch.BalanceInOtherCurrency
import slussen.core.fetch.FetchReport
import slussen.app.ui.service.FetchWarningUi
import slussen.core.operation.OperationRefusal
import slussen.core.port.FetchOutcome
import slussen.core.port.FetchResultOutcome
import slussen.core.firstupload.FirstUploadMatchingNotice
import slussen.app.ui.components.FirstUploadMatchingUi
import slussen.app.ui.components.FetchResultKind
import slussen.app.ui.components.FetchResultUi
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.StartedBy
import slussen.core.port.StoredPart
import slussen.core.port.TransactionFileOutcome
import slussen.core.settings.NextThing
import slussen.core.settings.ServiceStatus
import slussen.core.status.Blocked
import slussen.core.fetch.AccessLimitHeld
import slussen.core.request.UNATTENDED_ACCESS_LIMIT
import slussen.core.status.BlockedReason
import slussen.core.status.Remedy
import slussen.core.status.SourceHealth
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.request.RefusalReason
import slussen.app.ui.budget.RemedyAction
import slussen.core.comparison.BudgetReadOutcome
import slussen.core.comparison.ComparisonReport
import slussen.core.comparison.ComparisonStart
import slussen.core.operation.OperationKind
import slussen.core.operation.RunningOperation
import slussen.core.port.ServiceKey
import slussen.core.status.AccountBalanceShown
import slussen.core.status.BalanceComparison
import slussen.core.status.BalancesCopy
import slussen.core.status.BankAccountStatus
import slussen.core.status.BudgetAppRead
import slussen.core.status.BudgetSummary
import slussen.core.status.NotYetUploaded
import slussen.core.status.StatusesAsOf
import slussen.core.status.UnreadableNotice
import slussen.app.ui.overview.NoticeUi
import slussen.pluginapi.value.Amount
import java.time.Instant
import java.time.LocalDate

/** The texts the screens show for the core's results, in Slussen's glossary terms. */
object Texts {
    // UC-008 BR-013: While at least one Bank Transaction or Guessed Transfer of the Budget waits for a decision, the Budget tab shows one entry combining both counts; when 0 wait, none.
    /** The one entry to what waits for the Operator's decision in a Budget, with the [guessedTransfers] among it; null while nothing waits. */
    fun waitingEntry(waiting: Int, guessedTransfers: Int?): WaitingEntryUi? = if (waiting == 0) {
        null
    } else {
        WaitingEntryUi("Waiting for your decision · $waiting", guessedTransfers?.takeIf { it > 0 }?.let { "including Guessed Transfers: $it" })
    }

    // UC-008 BR-003: A healthy Bank Account displays only non-zero counts of Eligible Transactions and of Bank Transactions waiting for a decision, those in Guessed Transfers apart.
    /** The chips of a Bank Account's entry in its Budget's list (`budget.html#household`, NFR-025): no count of none. */
    fun listChips(counts: NotYetUploaded, notComparedYet: Int, guessedLegs: Int): List<CardChip> {
        val waiting = (counts.waitingForDecision - guessedLegs).coerceAtLeast(0)
        return listOfNotNull(
            CardChip("Eligible ${counts.eligible}", ChipTone.Good).takeIf { counts.eligible > 0 },
            CardChip("Waiting $waiting", ChipTone.Attention).takeIf { waiting > 0 },
            CardChip("Guessed Transfer $guessedLegs", ChipTone.Attention).takeIf { guessedLegs > 0 },
            CardChip("Not compared yet $notComparedYet", ChipTone.Plain).takeIf { notComparedYet > 0 },
        )
    }

    // UC-008 BR-013: Each entry shows its Account Balance, a debt as a negative amount; one that is outdated, in another currency or not known says so and is never shown as 0.
    /** The Account Balance of a Bank Account's entry, in the Bank Account's own currency when that differs from its Budget's (A3). */
    fun listBalance(balance: AccountBalanceShown?, formats: Formats): String = when {
        balance == null -> NOT_KNOWN
        balance.currencyMismatch -> "${formats.amount(balance.amount)} ${balance.currency.code}"
        else -> formats.amount(balance.amount)
    }

    // UC-008 BR-005: A non-zero difference is visually highlighted for reconciling; a zero difference is shown subtly on the line.
    /** What stands by the Account Balance of an entry: the difference, or why there is none (A2, A4); null where the line says it otherwise (A3) or the Account Balance is not known. */
    fun differenceShown(balance: BalanceComparison, accountBalance: AccountBalanceShown?, formats: Formats): DifferenceShown? = when {
        accountBalance == null -> null
        accountBalance.outdated -> DifferenceShown("outdated", DifferenceTone.Hidden)
        balance is BalanceComparison.Compared && balance.difference.thousandths == 0L -> DifferenceShown("✓ 0.00", DifferenceTone.Match)
        balance is BalanceComparison.Compared -> DifferenceShown(formats.difference(balance.difference), DifferenceTone.Differs)
        balance is BalanceComparison.NotKnown -> DifferenceShown("Budget Account balance $NOT_KNOWN", DifferenceTone.Hidden)
        else -> null
    }

    /** UC-008 step 7, BR-013: the shared times above the list of Bank Accounts. */
    fun listTimes(checkedAt: Instant?, asOf: StatusesAsOf, budgetAppName: String, formats: Formats, now: Instant): String = listOfNotNull(
        "Bank Accounts",
        checkedAt?.let { "checked ${formats.moment(it, now)}" },
        (asOf as? StatusesAsOf.LastRead)?.let { "$budgetAppName read ${formats.moment(it.readAt, now)}" },
    ).joinToString(" · ")

    /** NFR-025: whether a Budget's statuses need a word beside the time of the read: they were never given, or the read since failed. */
    fun statusesNeedANote(asOf: StatusesAsOf): Boolean = when (asOf) {
        StatusesAsOf.NothingToCompare -> false
        is StatusesAsOf.NotReadYet -> true
        is StatusesAsOf.LastRead -> asOf.failedRead != null
    }

    /** UC-008 BR-003 (`budget.html#in-sync`): a healthy Source in a few words, or null when its Source Health is not good or not known. */
    fun healthyInShort(health: SourceHealth, formats: Formats, now: Instant): String? = when (health) {
        is SourceHealth.FetchHealth -> "Fetched ${formats.moment(health.at, now)}".takeIf { health.outcome == FetchOutcome.Fetched }
        is SourceHealth.BankAccountFetchHealth -> "Fetched ${formats.moment(health.at, now)}".takeIf { health.outcome == FetchResultOutcome.Fetched }
        is SourceHealth.FileImportHealth -> "Imported ${formats.moment(health.at, now)}".takeIf { health.outcome == TransactionFileOutcome.Imported }
        SourceHealth.NoneYet -> null
    }

    // ---- UC-015: the answers of Copy balances --------------------------------------------------------------------------

    const val COPY_BALANCES = "Copy balances"

    /** UC-015 step 3: that the balances are copied, of how many Bank Accounts, and how many of them have none that is known and current. */
    fun balancesCopied(copied: BalancesCopy): String =
        "Balances copied: ${count(copied.bankAccounts, "Bank Account", "Bank Accounts")}" +
            if (copied.notKnownOrOutdated == 0) "" else " · ${copied.notKnownOrOutdated} not known or outdated"

    const val NOTHING_TO_COPY = "Nothing copied: no Bank Account is mapped into a Budget yet"

    /** UC-015 A4, NFR-023: the device did not take the text, or the stored balances could not be read. */
    const val BALANCES_NOT_COPIED = "Nothing was copied · try again"

    /** UC-008 BR-006, BR-009: the Blocked Reason of First Upload Matching. */
    const val UPLOADS_WAIT_FOR_FIRST_UPLOAD_MATCHING = "Uploads wait for First Upload Matching"

    /** UC-008 BR-006, BR-009, A9: the action of First Upload Matching. */
    const val START_FIRST_UPLOAD_MATCHING = "Start First Upload Matching"

    /** UC-008 A8, BR-009: the banner of the open First Upload Matchings, with the Budget App's name. */
    fun firstUploadMatching(notice: FirstUploadMatchingNotice, budgetAppName: String): FirstUploadMatchingUi = FirstUploadMatchingUi(
        title = UPLOADS_WAIT_FOR_FIRST_UPLOAD_MATCHING,
        explanation = firstUploadMatchingExplanation(budgetAppName),
        reasons = notice.causes.map { reason(it, budgetAppName) },
        tone = notice.tone,
        action = START_FIRST_UPLOAD_MATCHING,
    )

    // UC-008 BR-009: The explanation is the same in every case, with the Budget App's name; its last sentence says what UC-006 BR-017 allows.
    /** UC-008 BR-009: the explanation, the same in every case, with the Budget App's name. */
    fun firstUploadMatchingExplanation(budgetAppName: String): String =
        "Before Slussen uploads anything, it compares the transactions it fetched with what is already in $budgetAppName " +
            "and marks every match, so that what is already there is not uploaded again; a transaction that resembles one " +
            "typed there waits for your review. You look at the result and confirm; until then nothing is uploaded. Fetching " +
            "works as usual. A transaction you deleted in $budgetAppName after Slussen had uploaded it may come back there " +
            "once, waiting for your approval; delete it again."

    /** UC-008 BR-009: the reason line of each cause, without a date (ADR-002 §6). */
    fun reason(cause: FirstUploadMatchingCause, budgetAppName: String): String = when (cause) {
        FirstUploadMatchingCause.NewInstallation ->
            "This is a new installation. Your earlier importer, $budgetAppName's own bank import or you by hand may already " +
                "have added some of these transactions to $budgetAppName."
        FirstUploadMatchingCause.RestoredBackup ->
            "Slussen was restored from a backup. It may have uploaded transactions after the backup was made that its " +
                "records no longer show."
        FirstUploadMatchingCause.LastGoodCopy ->
            "Slussen's records could not be read, so it started from its last good copy, or from empty records when it had " +
                "none. Anything uploaded after that copy was made is not in its records."
        // UC-008 BR-009: the days a longer read period adds may hold earlier Uploads Slussen's records do not show.
        FirstUploadMatchingCause.ReadPeriodLengthened ->
            "The period Slussen reads from $budgetAppName became longer. The days added may hold transactions uploaded before " +
                "that Slussen's records do not show."
    }

    /** P9-16 (`budget.html#fetch-states`): the text of the Fetch button while a Fetch of [subject] runs. */
    fun fetching(subject: String?): String = if (subject == null) "Fetching…" else "Fetching $subject…"

    /** P9-16, ADR-007 §1: the Fetch button while [running], a Fetch, runs; a Scheduled Fetch says that the Fetch Schedule started it (NFR-023). */
    fun fetching(running: RunningOperation): String =
        fetching(running.subject) + if (running.startedBy == StartedBy.Schedule) " · a Scheduled Fetch, started by the Fetch Schedule" else ""

    /** P9-16: the short message for the result of one tap of a Fetch of one Data Provider. */
    fun fetchResult(report: FetchReport, formats: Formats, tap: Int): FetchResultUi = when (report) {
        is FetchReport.Fetched -> FetchResultUi("Fetched ${formats.time(report.fetchedAt)}", fetchedDetail(report, formats), FetchResultKind.Fetched, tap)
        // A2 of UC-001: the data comes from the last Fetch, and when a new Fetch contacts the Data Provider again.
        is FetchReport.ServedFromFetchCooldown -> when (val read = report.read) {
            null -> FetchResultUi(
                "Not fetched again: the Fetch of ${formats.time(report.lastFetchAt)} is still fresh until " +
                    "${formats.time(report.contactsAgainAt)} (Fetch Cooldown)",
                report.requestLimitFreesUpAt?.let {
                    "Bank Accounts added since not read · Request Limit reached · frees up from ${formats.dateTime(it)}"
                },
                FetchResultKind.Cooldown,
                tap,
            )
            else -> FetchResultUi(
                "Fetched ${formats.time(read.fetchedAt)} the Bank Accounts added since the Fetch of " +
                    "${formats.time(report.lastFetchAt)}, which is still fresh until ${formats.time(report.contactsAgainAt)} (Fetch Cooldown)",
                "read: " + read.identified.joinToString(", ").ifEmpty { "none delivered" },
                FetchResultKind.Fetched,
                tap,
            )
        }
        // A1 of UC-001: "waiting for the provider" with the time the Back-off ends.
        is FetchReport.WaitingForProvider ->
            FetchResultUi("Not fetched: waiting for the provider until ${formats.dateTime(report.until)}", null, FetchResultKind.NotFetched, tap)
        // A3 of UC-001: "Request Limit reached" with the time the oldest counted Provider Request leaves the 24-hour window.
        is FetchReport.RequestLimitReached ->
            FetchResultUi("Not fetched: Request Limit reached · frees up from ${formats.dateTime(report.freesUpAt)}", null, FetchResultKind.NotFetched, tap)
        // A6 of UC-001: the failure with its time; stored data unchanged, no Back-off.
        is FetchReport.Failed -> FetchResultUi(
            "Failed ${formats.time(report.failedAt)}: ${failure(report.kind)}",
            "Stored data unchanged · you can fetch again at any time",
            FetchResultKind.Failed,
            tap,
        )
        // A7 of UC-001: "credentials refused" with the action that enters them again (UC-014).
        is FetchReport.CredentialsRefused ->
            FetchResultUi("Not fetched: credentials refused · enter them again", null, FetchResultKind.Failed, tap)
        is FetchReport.CredentialsMissing -> FetchResultUi("Not fetched: credentials missing · enter them", null, FetchResultKind.NotFetched, tap)
        // A4, A10, A1 for one Bank of UC-001: no Bank is contacted without a valid Bank Consent that covers the Bank Account (BR-008).
        is FetchReport.NothingToRead -> nothingToRead(report, formats, tap)
        is FetchReport.WarningToConfirm -> FetchResultUi(fetchWarning(report, formats).title, null, FetchResultKind.NotFetched, tap)
        is FetchReport.UnattendedToConfirm -> FetchResultUi(fetchWarning(report).title, null, FetchResultKind.NotFetched, tap)
        is FetchReport.NotSent -> FetchResultUi("Not fetched: ${gateRefusal(report.reason)}", null, FetchResultKind.NotFetched, tap)
    }

    // UC-008 BR-007: The overview keeps Fetch feedback concise.
    /** The result of [report] on the Overview: its Data Provider, what it came to in few words, and only the details that still ask for attention. */
    fun fetchResultInShort(report: FetchReport, formats: Formats, tap: Int): FetchResultUi {
        val full = fetchResult(report, formats, tap)
        val short = when {
            report is FetchReport.Fetched -> full.copy(detail = fetchedDetail(report, formats, routine = false).ifEmpty { null })
            report is FetchReport.ServedFromFetchCooldown && report.read == null ->
                full.copy(text = "Served from the Fetch of ${formats.time(report.lastFetchAt)} · next ${formats.time(report.contactsAgainAt)}")
            else -> full
        }
        return short.copy(text = "${report.dataProviderName} · ${short.text}")
    }

    /** A4, A10, A1 for one Bank of UC-001: nothing was sent, each Bank Account left out with its reason and action. */
    private fun nothingToRead(report: FetchReport.NothingToRead, formats: Formats, tap: Int): FetchResultUi {
        val reasons = consentDetails(report.missingConsent, report.notRecognised, emptyList(), report.banksWaiting, formats)
        return if (reasons.isEmpty() && report.bankConsentGranted) {
            if (report.toMap > 0) {
                // S-B-140: the Bank Accounts are imported; what is missing is their Account Mapping (UC-009).
                FetchResultUi(
                    if (report.toMap == 1) "Not fetched: 1 Bank Account is imported, but not mapped yet"
                    else "Not fetched: ${report.toMap} Bank Accounts are imported, but not mapped yet",
                    "Map in Account Mappings, then fetch · nothing was sent",
                    FetchResultKind.NotFetched,
                    tap,
                    leadsToMappings = true,
                )
            } else {
                // S-B-55: the Bank Consent is there; what is missing is the import of its Bank Accounts (UC-013).
                FetchResultUi(
                    "Not fetched: a Bank Consent is granted, but no Bank Account is mapped or waits to be mapped",
                    "Import them under Offered Bank Accounts on the page of ${report.dataProviderName} · nothing was sent",
                    FetchResultKind.NotFetched,
                    tap,
                )
            }
        } else if (reasons.isEmpty()) {
            FetchResultUi(
                "Not fetched: no Bank Account to read through ${report.dataProviderName} yet",
                "Grant a Bank Consent on its page, then add its Bank Accounts · nothing was sent",
                FetchResultKind.NotFetched,
                tap,
            )
        } else {
            FetchResultUi("Not fetched: nothing was sent", reasons.joinToString(" · "), FetchResultKind.NotFetched, tap)
        }
    }

    /** UC-001 A4, A9, A10, A1 and A5 for one Bank, each with its Blocked Reason and the action that removes it (UC-008 BR-006). */
    private fun consentDetails(
        missingConsent: List<String>,
        notRecognised: List<String>,
        consentRefused: List<String>,
        banksWaiting: List<slussen.core.fetch.BankWaiting>,
        formats: Formats,
    ): List<String> = listOfNotNull(
        missingConsent.takeIf { it.isNotEmpty() }?.let { "missing consent: ${it.joinToString(", ")}, not read · grant a Bank Consent" },
        consentRefused.takeIf { it.isNotEmpty() }?.let {
            "the Bank refused its Bank Consent: ${it.joinToString(", ")} · expired from now on, stored data unchanged · renew it"
        },
        notRecognised.takeIf { it.isNotEmpty() }?.let { "unrecognised Bank Account: ${it.joinToString(", ")}, not read · identify it" },
    ) + banksWaiting.map { "waiting for the provider: ${it.bankName} until ${formats.dateTime(it.until)}, stored data unchanged" }

    /** A8 of UC-001: a failure of one Bank Account with its reason, and a remedy only where one can work (S-B-55). */
    private fun failedDetail(report: FetchReport.Fetched): String? {
        if (report.failed.isEmpty()) return null
        if (report.failedWith.isEmpty()) return "failed: ${report.failed.joinToString(", ")}, stored data unchanged"
        return "failed: " + report.failed.joinToString(", ") { name ->
            when (val kind = report.failedWith[name]) {
                null -> name
                else -> "$name (${failure(kind)})"
            }
        } + ", stored data unchanged"
    }

    /** What a Fetch that read the Data Provider came to besides its time (UC-001 steps 6, 11, A5, A8, A15, A18); without [routine], only what still asks for attention. */
    private fun fetchedDetail(report: FetchReport.Fetched, formats: Formats, routine: Boolean = true): String = listOfNotNull(
        "Bank Accounts offered: ${report.offered}".takeIf { routine },
        report.identified.size.takeIf { it > 0 && routine }?.let { "added and identified: $it" },
        report.notAdded.takeIf { it > 0 && routine }?.let { "not added: $it" },
        report.sharedReference.takeIf { it > 0 }?.let { "not used, ${report.dataProviderName} gave them the same identifier: $it" },
        failedDetail(report),
        // A19 of UC-001: the Bank Accounts the answer did not contain, with the advice to check them at the Data Provider.
        report.notDelivered.takeIf { it.isNotEmpty() }?.let {
            "not delivered by ${report.dataProviderName}: ${it.joinToString(", ")}, stored data unchanged · check at " +
                "${report.dataProviderName} that ${if (it.size == 1) "it is" else "they are"} still connected there, then fetch again"
        },
        // A20 of UC-001: in Slussen's own words, never the Data Provider's text (NFR-012).
        report.signInNeeded.takeIf { it.isNotEmpty() }?.let {
            "the Bank's sign-in at ${report.dataProviderName} needs you: ${it.joinToString(", ")}, stored data unchanged · " +
                "sign in to the Bank again at ${report.dataProviderName}, then fetch again"
        },
        // A21 of UC-001: both currencies named; nothing converted.
        report.balancesInOtherCurrency.takeIf { it.isNotEmpty() }?.let { notices ->
            notices.joinToString(" · ") { "${it.bankAccountName}: ${balanceInOtherCurrency(it)}, not stored" }
        },
        report.waitingUntil?.let { "Blocked: waiting for the provider · until ${formats.dateTime(it)}" },
        // UC-001 BR-007: the gate stopped the rest after part was read; the rest keeps its stored data.
        report.stoppedByGate?.let { reason ->
            "${gateRefusal(reason)}: the other Bank Accounts were not read, stored data unchanged" +
                (report.requestLimitFreesUpAt?.let { " · frees up from ${formats.dateTime(it)}" } ?: "")
        },
        report.warning?.let {
            "${report.dataProviderName} warned that Slussen is near its Request Limit · Scheduled Fetches leave it alone " +
                "until ${formats.dateTime(it.endsAt)} · further requests can get Slussen's access to " +
                "${report.dataProviderName} disabled"
        },
    ).plus(consentDetails(report.missingConsent, report.notRecognised, report.consentRefused, report.banksWaiting, formats)).joinToString(" · ")

    fun refusal(reason: OperationRefusal): String = when (reason) {
        OperationRefusal.UploadPlanAwaitingConfirmation ->
            "Unavailable while an Upload Plan awaits confirmation. Confirm or cancel it first."
        // UC-006 BR-005: while its Upload is being written, Slussen shows that setup is paused until the Upload is written.
        OperationRefusal.UploadBeingWritten -> "Unavailable while an Upload is being written: setup is paused until the Upload is written."
        OperationRefusal.StartNotFinished -> "Unavailable: Slussen could not finish its start. Close Slussen and open it again."
    }

    fun failure(kind: FailureKind?): String = when (kind) {
        FailureKind.Timeout -> "no answer within the request timeout, an Operator Setting"
        FailureKind.ConnectionLost -> "the connection was lost"
        FailureKind.ServiceUnavailable -> "the service is unavailable"
        FailureKind.UnreadableAnswer -> "its answer could not be read"
        FailureKind.Incomplete -> "the answer was incomplete"
        // A8 of UC-001 (S-B-55): the Bank's own limit of the history it gives, with the two remedies that can work.
        FailureKind.PeriodNotGiven ->
            "the Bank does not give the fetch period asked for · set a shorter fetch period in Settings, or fetch soon after renewing the Bank Consent"
        // A8 of UC-001 (S-B-55): no remedy is offered, since renewing gives the same again.
        FailureKind.NotHeldByBankSession -> "this Bank has more Bank Accounts than Slussen keeps for one Bank Consent, so this one cannot be read"
        // S-B-79: a refusal of the service for a reason of its own, not of the credentials, told with that reason.
        FailureKind.RefusedSubscriptionLapsed -> "the service refused: the subscription of its account has lapsed"
        FailureKind.RefusedTrialEnded -> "the service refused: the trial of its account has ended"
        FailureKind.RefusedDataLimitReached -> "the service refused: the request would exceed one of its data limits"
        FailureKind.RefusedAddressUnconfirmed -> "the service refused: the email address of its account is not confirmed"
        FailureKind.RefusedOtherReason -> "the service refused the request for a reason of its own"
        null -> "it did not answer"
    }

    fun credentialStatus(status: CredentialStatus, formats: Formats): String = when (status) {
        is CredentialStatus.Accepted -> "Accepted ${formats.date(status.acceptedAt)}"
        CredentialStatus.Refused -> "Credentials refused"
        CredentialStatus.Missing -> "Not entered"
    }

    fun outcome(service: String, outcome: CredentialOutcome, formats: Formats): String = when (outcome) {
        is CredentialOutcome.Accepted -> "Accepted by $service"
        is CredentialOutcome.Refused -> "Refused by $service · nothing stored"
        is CredentialOutcome.NotReached -> "$service could not be reached: ${failure(outcome.kind)} · nothing stored"
        is CredentialOutcome.RequestLimitReached ->
            "Blocked: Request Limit reached · not checked · frees up from ${formats.dateTime(outcome.freesUpAt)} · " +
                "nothing stored, the earlier credentials stay unchanged"
        is CredentialOutcome.WaitingForProvider ->
            "Blocked: waiting for the provider · not checked · until ${formats.dateTime(outcome.until)} · " +
                "nothing stored, the earlier credentials stay unchanged"
        is CredentialOutcome.NotSent -> "Not checked: ${gateRefusal(outcome.reason)} · nothing stored, the earlier credentials stay unchanged"
        is CredentialOutcome.Unavailable -> refusal(outcome.reason)
    }

    fun gateRefusal(reason: RefusalReason): String = when (reason) {
        RefusalReason.RequestLimitReached -> "Request Limit reached"
        RefusalReason.BackOff -> "waiting for the provider"
        RefusalReason.UnattendedAccessLimitReached -> "access limit reached"
        RefusalReason.OperationEnded -> "the operation ended"
    }

    fun serviceStatus(status: ServiceStatus, formats: Formats): String = when (status) {
        ServiceStatus.NotSetUp -> "Not set up"
        is ServiceStatus.Connected -> when {
            status.budgetsInUse != null -> "Connected · ${status.budgetsInUse} Budgets in use"
            status.lastFetchAt != null -> "Connected · last Fetch ${formats.dateTime(status.lastFetchAt!!)}"
            else -> "Connected · no Fetch yet"
        }
        is ServiceStatus.BankConsentExpires -> if (status.refusedByBank) {
            "Connected · Bank Consent expired: the Bank refused it ${formats.date(status.expiresAt)}"
        } else {
            "Connected · Bank Consent expires ${formats.date(status.expiresAt)}"
        }
        ServiceStatus.CredentialsRefused -> "Credentials refused"
        ServiceStatus.CredentialsMissing -> "Credentials missing"
    }

    /**
     * UC-001 A21 step 2 (`bank-account.html#balance-other-currency`): the balance reported in another currency, naming
     * both currencies; nothing is converted.
     */
    fun balanceInOtherCurrency(notice: BalanceInOtherCurrency): String =
        "balance reported in ${notice.reported.code}, expected ${notice.expected.code}"

    /** UC-001 A21 step 2: what the Bank Account says, and that nothing is needed now. */
    fun balanceInOtherCurrencyNotice(notice: BalanceInOtherCurrency, formats: Formats): String =
        "${balanceInOtherCurrency(notice).replaceFirstChar { it.uppercase() }} · at the Fetch of ${formats.dateTime(notice.fetchedAt)} " +
            "${notice.dataProviderName} reported it in ${notice.reported.code}; it was not stored and no amount was converted. " +
            "Nothing is needed now. If it happens again, check at ${notice.dataProviderName} which currency it shows for " +
            "${notice.bankAccountName}."

    /** A Blocked Reason in words; an expired Bank Consent the Bank refused says so (UC-008 BR-006, UC-001 A9 step 3). */
    fun blockedReason(blocked: Blocked): String =
        if (blocked.reason == BlockedReason.ExpiredBankConsent && blocked.refusedByBank) {
            "Bank Consent expired: the Bank refused it"
        } else {
            blockedReason(blocked.reason, blocked.dataProviderName)
        }

    fun blockedReason(reason: BlockedReason, dataProviderName: String? = null): String = when (reason) {
        BlockedReason.MissingBankConsent -> "missing Bank Consent"
        BlockedReason.ExpiredBankConsent -> "Bank Consent expired"
        BlockedReason.UnrecognisedBankAccount -> "unrecognised Bank Account"
        BlockedReason.WaitingForProvider -> "waiting for the provider"
        BlockedReason.FailedFetch -> "Fetch failed"
        BlockedReason.RequestLimitReached -> "Request Limit reached"
        BlockedReason.AccessLimitReached -> "access limit reached"
        BlockedReason.CredentialsRefused -> "credentials refused"
        BlockedReason.CredentialsMissing -> "credentials missing"
        BlockedReason.CurrencyMismatch -> "currency mismatch"
        BlockedReason.UploadsWaitForFirstUploadMatching -> UPLOADS_WAIT_FOR_FIRST_UPLOAD_MATCHING
        // A19 of UC-001.
        BlockedReason.NotDelivered -> "not delivered by ${dataProviderName ?: "the Data Provider"}"
        // A20 of UC-001: Slussen's own words, naming the Data Provider.
        BlockedReason.SignInNeeded -> "the Bank's sign-in at ${dataProviderName ?: "the Data Provider"} needs you"
        // UC-008 BR-006: A Budget no longer in the Budget App, in generic words until the screens of Uploads word it (S-B-88).
        BlockedReason.BudgetNoLongerInBudgetApp -> "Budget no longer in the Budget App"
        // UC-008 BR-006: A Bank Account without an identifier key, in generic words until the screens of Uploads word it (S-B-100).
        BlockedReason.NoImportIdentifierKey -> "Import Identifiers of an earlier version; nothing of it is uploaded"
    }

    /**
     * The advice a Blocked Reason carries beside its action (UC-008 BR-006): for not delivered, to check the Bank Account
     * at the Data Provider (UC-001 A19); for the Bank's sign-in, to sign in there again (UC-001 A20). Both keep the stored
     * data unchanged.
     */
    fun advice(blocked: Blocked, formats: Formats): String? {
        val provider = blocked.dataProviderName ?: "the Data Provider"
        return when (blocked.reason) {
            BlockedReason.NotDelivered ->
                "$provider answered without this Bank Account; its Bank Transactions and Account Balance are kept unchanged. " +
                    "Check at $provider that ${blocked.subject} is still connected there, then fetch again."
            BlockedReason.SignInNeeded ->
                "$provider cannot read this Bank until you sign in to it again there; its Bank Transactions and Account " +
                    "Balance are kept unchanged. Sign in to the Bank of ${blocked.subject} again at $provider, then fetch " +
                    "again. Your $provider credentials in Slussen stay as they are."
            // UC-001 BR-012: A Fetch the Operator starts is never refused by this count; only Scheduled Fetches are held back by it.
            BlockedReason.AccessLimitReached -> blocked.accessLimit?.let { accessLimitAdvice(it, formats) }
            else -> null
        }
    }

    /**
     * UC-001 A13, BR-012 (E6 review item 2): which read waits for Scheduled Fetches, its transactions, its Account Balance
     * or both, until when each is free again, and that a Fetch the Operator starts reads it.
     */
    private fun accessLimitAdvice(held: AccessLimitHeld, formats: Formats): String {
        val transactions = held.transactionsFreeAt
        val balance = held.balanceFreeAt
        val limit = UNATTENDED_ACCESS_LIMIT
        return when {
            transactions != null && balance != null ->
                "Scheduled Fetches wait until ${formats.dateTime(transactions)} to read its transactions and until " +
                    "${formats.dateTime(balance)} to read its Account Balance: PSD2 allows $limit reads of each in 24 hours " +
                    "without you present. A Fetch you start reads both; the Bank may still refuse it."
            transactions != null ->
                "Scheduled Fetches wait until ${formats.dateTime(transactions)} to read its transactions: PSD2 allows $limit " +
                    "reads of a Bank Account's transactions in 24 hours without you present. A Fetch you start reads them; " +
                    "the Bank may still refuse it."
            else ->
                "Scheduled Fetches wait until ${formats.dateTime(balance!!)} to read its Account Balance: PSD2 allows $limit " +
                    "reads of a Bank Account's balance in 24 hours without you present. A Fetch you start reads it; the Bank " +
                    "may still refuse it."
        }
    }

    fun blocked(blocked: Blocked, formats: Formats): String {
        val at = blocked.at?.let {
            when (blocked.remedy) {
                Remedy.WaitUntilItEnds -> " · until ${formats.dateTime(it)}"
                else -> " · ${formats.dateTime(it)}"
            }
        }.orEmpty()
        return "Blocked: ${blocked.subject}, ${blockedReason(blocked)}$at"
    }

    // UC-008 BR-006: Nothing is planned or sent into a Budget Account the Budget App no longer lists until the Operator moves the Account Mapping (UC-009 A8).
    /** G-45 (the C5a review): the Blocked Reason of a Bank Account mapped into a Budget Account the Budget App's latest list lacked. */
    fun budgetAccountNotListed(bankAccountName: String, budgetAppName: String) =
        "Blocked: $bankAccountName, Budget Account no longer in $budgetAppName · nothing of it is uploaded until you move its Account Mapping"

    /** UC-008 step 1, BR-006 (G-45): the same Blocked Reason on the Overview, whose lines name only what is blocked. */
    fun budgetAccountNotListedOnOverview(bankAccountName: String, budgetAppName: String) =
        "Blocked: $bankAccountName, Budget Account no longer in $budgetAppName"

    fun remedy(remedy: Remedy): String? = when (remedy) {
        Remedy.GrantBankConsent -> "Grant Bank Consent"
        Remedy.IdentifyBankAccount -> "Confirm the Bank Account"
        Remedy.WaitUntilItEnds -> null
        Remedy.FetchAgain -> "Fetch again"
        Remedy.EnterCredentials -> "Enter credentials"
        Remedy.MoveAccountMapping -> "Move the Account Mapping"
        Remedy.StartFirstUploadMatching -> START_FIRST_UPLOAD_MATCHING
        // A20 of UC-001: the sign-in happens at the Data Provider; the action here is the Fetch after it.
        Remedy.SignInAtDataProvider -> "Fetch again"
        Remedy.StartOver -> "Start Over"
    }

    // UC-008 BR-010: The backup size warning says honestly what a lost or replaced phone then loses since Android's last backup, that First Upload Matching only prevents duplicates, and that Slussen has no action that makes the data smaller (S-B-114, proposed).
    const val NO_BACKUP_ACTION =
        "Slussen goes on working, but a lost phone then loses everything changed since the last backup: Account Mappings, " +
            "Operator Settings and decisions; First Upload Matching only prevents duplicates · Slussen has no action that makes it smaller"

    /**
     * UC-008 A1 (`overview.html#damaged`, `#damaged-critical`): the notice of a part that could not be read, which points to
     * First Upload Matching only while one is open and shown with it ([firstUploadMatchingShown]).
     */
    fun unreadableNotice(notice: UnreadableNotice, firstUploadMatchingShown: Boolean): NoticeUi {
        val kept = "the unreadable original is kept on this device"
        val below = if (firstUploadMatchingShown) ", and see First Upload Matching below" else ""
        val detail = when (notice.part) {
            // UC-008 BR-012: Started from its last good copy, the notice says the Operator Settings and decisions went back to that copy too (S-B-115, proposed), and names checking the Budgets, Bank Accounts and Account Mappings in Settings, and the First Upload Matching shown with it.
            StoredPart.TransactionsDecisionsAndSettings -> if (notice.startedFromLastGoodCopy) {
                "Started from its last good copy, made at an earlier start · $kept · your Operator Settings and decisions went " +
                    "back to that copy too · check in Settings that your Budgets, Bank " +
                    "Accounts and Account Mappings are as you left them$below"
            } else {
                // UC-008 BR-012: Started from empty records, no Bank Account is added, so the notice stands above the card of BR-011 and names setting Slussen up again with it.
                "Started from empty records with every default, as there was no last good copy · $kept · what was set up before " +
                    "is not in these records: set Slussen up again with the card below$below"
            }
            // UC-008 BR-012: The service credentials and Bank Consents have no last good copy and start empty; the next actions are to enter the credentials of each service again and to grant each Bank Consent again.
            StoredPart.CredentialsConsentsAndOfferedBankAccounts ->
                "Started empty: this part has no last good copy · $kept · enter the credentials of each service again in " +
                    "Settings and grant each Bank Consent again; the Offered Bank Accounts come back with the next Fetch or Bank Consent"
            // UC-008 BR-012: The Decision Journal has no last good copy, starts empty, is never said to start from one, and needs no action.
            StoredPart.DecisionJournal ->
                "Started empty: the Decision Journal has no last good copy · $kept · nothing else is affected, no action is needed"
        }
        return NoticeUi("Stored data could not be read: ${part(notice.part)}", detail)
    }

    fun part(part: StoredPart): String = when (part) {
        StoredPart.TransactionsDecisionsAndSettings -> "stored transactions, decisions and settings"
        StoredPart.CredentialsConsentsAndOfferedBankAccounts -> "service credentials, Bank Consents and Offered Bank Accounts"
        StoredPart.DecisionJournal -> "Decision Journal"
    }

    fun startedBy(startedBy: StartedBy): String = when (startedBy) {
        StartedBy.Operator -> "started by you"
        StartedBy.Schedule -> "Fetch Schedule"
    }

    fun health(health: SourceHealth, formats: Formats): String = when (health) {
        is SourceHealth.FetchHealth ->
            "Source Health: ${fetch(health.outcome)} ${formats.dateTime(health.at)} · ${startedBy(health.startedBy)}"
        is SourceHealth.BankAccountFetchHealth ->
            "Source Health: ${fetchResult(health.outcome)} ${formats.dateTime(health.at)} · ${startedBy(health.startedBy)}"
        // UC-002 BR-006: The Source Health of a file-imported Bank Account is the outcome of the last Transaction File import, imported or rejected with its reason, with its time.
        is SourceHealth.FileImportHealth -> when (health.outcome) {
            TransactionFileOutcome.Imported -> "Source Health: Imported ${formats.dateTime(health.at)} · delivered: ${health.delivered}"
            TransactionFileOutcome.Rejected -> "Source Health: Rejected ${formats.dateTime(health.at)}" + (health.rejectionReason?.let { " · $it" } ?: "")
        }
        SourceHealth.NoneYet -> "Source Health: no Fetch yet"
    }

    /** UC-002 BR-006: the Source Health of a Bank Account or Source whose transactions come from Transaction Files. */
    fun fileHealth(health: SourceHealth, formats: Formats): String =
        if (health == SourceHealth.NoneYet) "Source Health: no Transaction File imported yet" else health(health, formats)

    fun fetch(outcome: FetchOutcome): String = outcome.text

    /** UC-001 A16 step 1 (`budget.html#request-limit-warning`): the warning, its end and the risk. */
    fun fetchWarning(report: FetchReport.WarningToConfirm, formats: Formats): FetchWarningUi {
        val name = report.dataProviderName
        val shown = formats
        return FetchWarningUi(
            service = report.service,
            title = "Fetch $name despite its warning?",
            text = "$name warned at ${shown.time(report.warning.warnedAt)} that Slussen is near its Request Limit. " +
                "Scheduled Fetches leave it alone until ${shown.dateTime(report.warning.endsAt)} " +
                "(the Request Limit warning pause, an Operator Setting).",
            risk = "Further requests can get Slussen's access to $name disabled.",
        )
    }

    /**
     * UC-001 A22 step 1, by the pattern of A16: the Bank counts the Fetch as unattended, with how many of the 4
     * Unattended Accesses PSD2 allows (C-006) each of its Bank Accounts has used of its transactions and of its balance
     * in the preceding 24 hours, and that the Bank may refuse, which is then a request to wait (A5).
     */
    fun fetchWarning(report: FetchReport.UnattendedToConfirm): FetchWarningUi {
        val banks = report.banks
        val names = banks.joinToString(" and ") { it.bankName }
        val used = banks.flatMap { bank ->
            bank.bankAccounts.map { "${it.bankAccountName}: transactions ${it.transactionsUsed} of ${bank.limit}, balance ${it.balanceUsed} of ${bank.limit}" }
        }
        return FetchWarningUi(
            service = report.service,
            title = "Fetch ${report.dataProviderName} at a Bank that counts it as unattended?",
            text = "Slussen cannot show $names that you are present, so ${if (banks.size == 1) "it counts" else "they count"} " +
                "each read as unattended. Used in the last 24 hours of the ${banks.first().limit} Unattended Accesses PSD2 allows: " +
                used.joinToString("; ") + ".",
            risk = "The Bank may refuse; Slussen then waits before asking it again.",
            confirmsWarning = report.warningConfirmed,
            confirmsUnattended = true,
        )
    }

    fun fetchResult(outcome: FetchResultOutcome): String = outcome.text

    /**
     * UC-013 BR-008, UC-008 BR-011: the next thing to do in setting up Slussen, as the first-run card names it, and what
     * follows it (`overview.html#new-installation`, `#first-run-next`).
     */
    fun next(next: NextThing): Pair<String, String?> = when (next) {
        is NextThing.EnterBudgetAppCredentials ->
            "Next: enter the ${next.budgetAppName} credentials" to "Then choose the Budgets, connect a Data Provider and map its Bank Accounts."
        is NextThing.ChooseBudgets ->
            "Next: choose the Budgets in ${next.budgetAppName}" to "Then connect a Data Provider and map its Bank Accounts."
        NextThing.EnterDataProviderCredentials ->
            "Next: enter the credentials of a Data Provider" to "Then fetch it and map its Bank Accounts."
        // UC-013 BR-008: fetching a Data Provider or granting a Bank Consent of one that needs it, on its page in Settings (UC-007).
        is NextThing.FetchOrGrantBankConsent -> {
            val waiting = next.toGrant.takeIf { it.isNotEmpty() && next.toFetch.isNotEmpty() }
                ?.let { " ${it.joinToString(" and ")} ${if (it.size == 1) "needs" else "need"} a Bank Consent: grant it on its page in Settings." }
                .orEmpty()
            val title = if (next.toFetch.isEmpty()) {
                "Next: grant a Bank Consent on the page of ${next.toGrant.joinToString(" or ")}"
            } else {
                "Next: fetch ${next.toFetch.joinToString(" or ")}"
            }
            title to "Its Bank Accounts are then imported and mapped in Account Mappings.$waiting"
        }
        is NextThing.MapBankAccounts ->
            "Next: map the ${next.count} imported Bank ${if (next.count == 1) "Account" else "Accounts"} in Account Mappings" to null
    }

    /** "1 Budget", "3 Bank Accounts": a count with its noun. */
    fun count(count: Int, one: String, many: String): String = "$count ${if (count == 1) one else many}"

    /** A Start Date as the Operator enters it: empty, or a date like 2026-09-01 (UC-013 BR-005). */
    fun startDate(text: String): Result<java.time.LocalDate?> = try {
        Result.success(text.trim().takeIf { it.isNotEmpty() }?.let(java.time.LocalDate::parse))
    } catch (e: java.time.format.DateTimeParseException) {
        Result.failure(e)
    }

    /** An ISO 4217 currency code: three capital letters (UC-013 BR-010). */
    fun isCurrencyCode(text: String): Boolean = text.length == 3 && text.all { it in 'A'..'Z' }

    /** Why a Bank Account was not added (UC-013 A5, BR-009, BR-010). */
    fun pairRefusal(outcome: PairOutcome): String = when (outcome) {
        is PairOutcome.BudgetAccountAlreadyMapped -> "${outcome.budgetAccountName} already receives ${outcome.bankAccountName} · not added"
        is PairOutcome.CurrencyDiffers ->
            "${outcome.budgetAccountName} is in ${outcome.budgetCurrency.code}, ${outcome.bankAccountName} in ${outcome.bankAccountCurrency.code} · not added"
        PairOutcome.CurrencyNotStated -> "State the currency of the Bank Account · not added"
        PairOutcome.NotOffered -> "Not offered for pairing"
        PairOutcome.NameNotValid -> "A name is needed, at most 100 characters · not added"
        PairOutcome.TypeNotChosen -> "Choose the Bank Account type · not added"
        PairOutcome.BankNotChosen -> "Choose a Bank or name a new one · not added"
        is PairOutcome.Unavailable -> refusal(outcome.reason)
        is PairOutcome.Proposed, is PairOutcome.Added -> ""
    }

    // ---- The line of the Budget App (UC-003 trigger, FR-040, A1, A2; `budget.html`, the states of Read again) -----------------

    /** FR-040: the action on the line of the Budget App, on the Overview and on every Budget tab. */
    fun readAgain(budgetAppName: String): String = "Read $budgetAppName again"

    /** NFR-023: shown from the tap on, before the first request is sent; no Data Provider or Bank is contacted. */
    fun reading(budgetAppName: String): String = "Reading $budgetAppName · no Bank Fetch"

    /** NFR-023, ADR-007 §1: pressed while another operation runs, the action waits for it and says so. */
    fun readWaits(budgetAppName: String, running: RunningOperation): String = "${readAgain(budgetAppName)} · waits for: ${operation(running)}"

    /**
     * ADR-007 §1: the operation that runs now, as the screens name it; one the Fetch Schedule started says so, so that an
     * action waiting behind a Scheduled Fetch says why (NFR-023).
     */
    fun operation(running: RunningOperation): String =
        operationOnly(running) + if (running.startedBy == StartedBy.Schedule) ", a Scheduled Fetch started by the Fetch Schedule" else ""

    private fun operationOnly(running: RunningOperation): String = when (running.kind) {
        OperationKind.Fetch -> "Fetching ${running.subject ?: "a Data Provider"}"
        OperationKind.Comparison -> "Reading ${running.subject ?: "the Budget App"}"
        OperationKind.FileImport -> "Importing a Transaction File for ${running.subject ?: "a Bank Account"}"
        OperationKind.ServiceCredentialChange -> "a change of service credentials"
        OperationKind.BudgetAndBankAccountChange -> "a change of Budgets and Bank Accounts"
        OperationKind.FirstUploadMatchingConfirmation -> "the confirmation of First Upload Matching"
        OperationKind.OperatorSettingChange -> "a change of an Operator Setting"
        OperationKind.AccountMappingChange -> "a change of an Account Mapping"
        OperationKind.ReviewDecision -> "a Review Decision"
        OperationKind.TransferDecision -> "a Transfer Decision"
        OperationKind.JournalExport -> "Reading ${running.subject ?: "the Budget App"} for the Journal Export"
        OperationKind.BankConsent -> "Asking ${running.subject ?: "a Data Provider"} about a Bank Consent"
        OperationKind.StartOver -> "Starting Slussen over"
        OperationKind.UploadPreparation -> "Reading ${running.subject ?: "the Budget App"} to prepare an Upload Plan"
        OperationKind.UploadPlanCommand -> "Ending an Upload Plan"
    }

    /** UC-003 A1: what the Budget App did when the read of a Budget failed; null when the read was not completed. */
    fun readFailure(kind: FailureKind?): String = if (kind == null) "the read was not completed" else failure(kind)

    /** UC-003 A1 step 2: the remedy of statuses that are not current, a read of the Budget App, nothing else. */
    fun readAgainNote(budgetAppName: String): String = "Read $budgetAppName again to bring them up to date; nothing else is needed."

    /**
     * The line of the Budget App on the Overview (FR-040, `overview.html#read-one-failed`): the latest successful read,
     * and the Budgets not read since, or that the read failed when no Budget was read.
     */
    fun budgetAppRead(read: BudgetAppRead, comparedBudgets: Int, budgetAppName: String, formats: Formats, now: Instant): String {
        val last = read.lastReadAt
        val failedAt = read.failedAt
        return when {
            failedAt == null -> if (last == null) "$budgetAppName · not read yet" else "$budgetAppName · read ${formats.moment(last, now)}"
            last == null -> "$budgetAppName · read failed ${formats.moment(failedAt, now)}"
            read.notRead.size >= comparedBudgets ->
                "$budgetAppName · last read ${formats.moment(last, now)} · read failed ${formats.moment(failedAt, now)}"
            else -> "$budgetAppName · read ${formats.moment(last, now)} · ${read.notRead.joinToString(", ")} not read"
        }
    }

    /** The line of the Budget App on a Budget tab (`budget.html#budget-app-read`, `#budget-app-unreadable`, `#first-read-failed`). */
    fun budgetAppReadOf(asOf: StatusesAsOf, budgetAppName: String, formats: Formats, now: Instant): String = when (asOf) {
        StatusesAsOf.NothingToCompare -> "$budgetAppName · nothing to read: no Bank Account of this Budget is compared"
        is StatusesAsOf.NotReadYet -> asOf.failedRead?.let {
            "$budgetAppName · read failed ${formats.moment(it.failedAt, now)} · ${readFailure(it.kind)}"
        } ?: "$budgetAppName · not read yet"
        is StatusesAsOf.LastRead -> asOf.failedRead?.let {
            "$budgetAppName · last read ${formats.moment(asOf.readAt, now)} · read failed ${formats.moment(it.failedAt, now)}"
        } ?: "$budgetAppName · read ${formats.moment(asOf.readAt, now)}"
    }

    /**
     * UC-003 BR-016, UC-006 A14 (`budget.html#period-read-owed`): the Budget owes a read of its read period, so its
     * statuses stay as the latest Comparison that read it left them; the title and why, with the next action. Null while
     * it owes none.
     */
    fun periodReadOwed(summary: BudgetSummary, budgetAppName: String, formats: Formats, now: Instant): Pair<String, String>? {
        if (!summary.periodReadOwed) return null
        val asOf = (summary.statusesAsOf as? StatusesAsOf.LastRead)?.let { " as of ${formats.moment(it.readAt, now)}" }.orEmpty()
        return "$budgetAppName must be read first" to
            "The read period is now longer than the days Slussen's copy of $budgetAppName covers: a setting made it longer, the " +
            "Budget gained a Budget Account, or the Budget is served again. Until $budgetAppName is read again, the Transaction Statuses stay$asOf and nothing is " +
            "uploaded from ${summary.name}. Read $budgetAppName again · no Bank Fetch"
    }

    /**
     * UC-003 step 7, A1 step 2: when a Budget's Transaction Statuses were given; never shown as current when the read since
     * failed (failure postcondition). Null for a Budget with nothing to compare.
     */
    fun statusesAsOf(asOf: StatusesAsOf, budgetAppName: String, formats: Formats, now: Instant): String? = when (asOf) {
        StatusesAsOf.NothingToCompare -> null
        is StatusesAsOf.NotReadYet -> asOf.failedRead?.let {
            "No Transaction Statuses yet: the read of ${formats.moment(it.failedAt, now)} failed: ${readFailure(it.kind)}"
        } ?: "No Transaction Statuses yet: $budgetAppName has not been read for this Budget"
        is StatusesAsOf.LastRead -> asOf.failedRead?.let {
            "Statuses as of ${formats.moment(asOf.readAt, now)}, its last successful read · the read of " +
                "${formats.moment(it.failedAt, now)} failed: ${readFailure(it.kind)}"
        } ?: "Statuses as of ${formats.moment(asOf.readAt, now)}"
    }

    /**
     * UC-003 A1 step 2: the next action for a Budget whose statuses are not current, or null while they are: a read of
     * the Budget App, after entering its credentials while they are missing or refused (UC-014, A2).
     */
    fun readAgainNote(summary: BudgetSummary, budgetAppName: String): String? {
        val waits = when (val asOf = summary.statusesAsOf) {
            StatusesAsOf.NothingToCompare -> false
            is StatusesAsOf.NotReadYet -> true
            is StatusesAsOf.LastRead -> asOf.failedRead != null || summary.notComparedYet > 0
        }
        if (!waits) return null
        return when (summary.budgetAppCredentials) {
            BlockedReason.CredentialsMissing ->
                "Enter the credentials of $budgetAppName in Settings, then read $budgetAppName again; nothing else is needed."
            BlockedReason.CredentialsRefused ->
                "$budgetAppName refused Slussen's credentials: enter them again in Settings, then read $budgetAppName again; " +
                    "nothing else is needed."
            else -> readAgainNote(budgetAppName)
        }
    }

    /** UC-008 BR-003, UC-003 A1 (S-T-08): the counts, with the Bank Transactions not compared yet apart from them. */
    fun counts(counts: NotYetUploaded, notComparedYet: Int): String =
        "Eligible ${counts.eligible} · waiting for a decision ${counts.waitingForDecision}" +
            if (notComparedYet > 0) " · not compared yet $notComparedYet" else ""

    /** UC-008 BR-003 (`budget.html#sent-before-the-move`): where the Bank Account of a send counted here is mapped now. */
    fun mappedInto(budget: String?): String = if (budget == null) "Now mapped into no Budget" else "Now mapped into $budget"

    /** UC-008 BR-003: why a send is counted in [budget], the Budget it was sent to, though its Bank Account moved. */
    fun countedHere(budget: String): String =
        "Sent to $budget before its Account Mapping changed, outcome not known; it can be sent again only there, so it is counted here."

    /** UC-003 A1 step 2, S-T-08 (`budget.html#first-read-failed`): what not compared yet means, or null when none is. */
    fun notComparedYet(count: Int, budgetAppName: String): String? = when (count) {
        0 -> null
        1 -> "Not compared yet: 1 Bank Transaction, stored since the last successful read of $budgetAppName; it has no " +
            "Transaction Status and is counted neither as Eligible nor as waiting for a decision."
        else -> "Not compared yet: $count Bank Transactions, stored since the last successful read of $budgetAppName; they " +
            "have no Transaction Status and are counted neither as Eligible nor as waiting for a decision."
    }

    /**
     * The result of one tap of Read the Budget App again, at its line (NFR-023, UX-12): every outcome of the read in the
     * Operator's words, with the remedy of missing or refused credentials (UC-014). [now] is the time of the answer.
     */
    fun readResult(start: ComparisonStart, budgetAppName: String, formats: Formats, now: Instant, tap: Int): Pair<FetchResultUi, RemedyAction?> {
        val enter = RemedyAction("Enter credentials", available = true, service = ServiceKey.budgetApp, note = null)
        val report = when (start) {
            is ComparisonStart.Unavailable -> return FetchResultUi(refusal(start.reason), null, FetchResultKind.NotFetched, tap) to null
            is ComparisonStart.Ran -> start.report
        }
        return when (report) {
            ComparisonReport.NothingToCompare -> FetchResultUi(
                "Nothing to compare: no Bank Account is mapped to a Budget · map one in Account Mappings", null, FetchResultKind.NotFetched, tap,
            ) to null
            ComparisonReport.CredentialsMissing ->
                FetchResultUi("$budgetAppName not read: credentials missing · enter them", null, FetchResultKind.NotFetched, tap) to enter
            // A2 of UC-003: "credentials refused" with the action that enters them again (UC-014).
            ComparisonReport.CredentialsRefused ->
                FetchResultUi("Credentials refused by $budgetAppName · enter them again · statuses kept", null, FetchResultKind.Failed, tap) to enter
            is ComparisonReport.Compared -> compared(report, budgetAppName, formats, now, tap) to null
        }
    }

    private fun compared(report: ComparisonReport.Compared, budgetAppName: String, formats: Formats, now: Instant, tap: Int): FetchResultUi {
        val read = report.budgets.filterIsInstance<BudgetReadOutcome.Read>()
        val notRead = report.budgets.filterIsInstance<BudgetReadOutcome.NotRead>()
        fun asOf(outcome: BudgetReadOutcome.NotRead) =
            outcome.lastReadAt?.let { "statuses as of ${formats.moment(it, now)}" } ?: "no statuses yet"
        val readAt = read.maxOfOrNull { it.readAt }
        return when {
            // A1 of UC-003: no Budget read; each keeps its own last successful read, and each failure its own kind.
            readAt == null -> FetchResultUi(
                "$budgetAppName not read ${formats.moment(now, now)}" + if (notRead.map { it.kind }.distinct().size == 1) {
                    ": ${readFailure(notRead.first().kind)}"
                } else {
                    notRead.joinToString("") { " · ${it.budgetName}: ${readFailure(it.kind)}" }
                },
                notRead.joinToString(" · ") { "${it.budgetName}: ${asOf(it)}" } + " · " + READ_FAILED_DETAIL,
                FetchResultKind.Failed,
                tap,
            )
            notRead.isEmpty() -> FetchResultUi(
                "$budgetAppName read ${formats.moment(readAt, now)} · statuses as of ${formats.moment(readAt, now)}",
                "Transaction Statuses changed: ${report.statusesChanged} · no Bank Fetch",
                FetchResultKind.Fetched,
                tap,
            )
            // A1 of UC-003: the others are compared as usual; each one not read keeps the statuses of its last successful read.
            else -> FetchResultUi(
                "$budgetAppName read ${formats.moment(readAt, now)} · " +
                    notRead.joinToString(" · ") { "${it.budgetName} not read: ${readFailure(it.kind)}" },
                notRead.joinToString(" · ") { "${it.budgetName}: ${asOf(it)}" } + " · " + readAgainNote(budgetAppName),
                FetchResultKind.NotFetched,
                tap,
            )
        }
    }

    /** NFR-023: a read that could not be completed is an answer at its line, never a crash. */
    fun readNotCompleted(budgetAppName: String, tap: Int): FetchResultUi =
        FetchResultUi("$budgetAppName not read: the read could not be completed", READ_FAILED_DETAIL, FetchResultKind.Failed, tap)

    /** NFR-023: the stored status could not be read again after an action; said at the action's line, never a crash. */
    const val STATUS_NOT_READ = "The status stored on this device could not be read; nothing was changed by it. Open the screen again to see it."

    private const val READ_FAILED_DETAIL = "The stored statuses are kept; read again at any time. No Bank Fetch is needed."

    // ---- Balances (UC-008 step 7, BR-004, BR-005, A2-A4; UX-08, UX-24, UX-25) ------------------------------------------

    /**
     * The Account Balance next to its Budget Account's balance: the Bank balance as of the time the Data Provider reported
     * it, the Budget Account balance read at the time of the Budget App's read (UX-08), and what is said of a difference
     * that is hidden or cannot be shown (UC-008 A2, A3, A4).
     */
    fun balances(balance: BalanceComparison, formats: Formats, now: Instant): BalancesUi {
        // UC-008 BR-005: The Account Balance is shown with the date alone when its Data Provider gives no time.
        fun bank(amount: Amount, at: Instant?, on: LocalDate?) = BalanceLine(
            "Bank balance",
            formats.amount(amount),
            (on?.let { formats.day(it, formats.today(now)) } ?: at?.let { formats.moment(it, now) })?.let { "as of $it" },
        )
        fun budgetAccount(amount: Amount?, at: Instant?) =
            if (amount == null) BalanceLine("Budget Account balance", NOT_KNOWN, null, known = false)
            else BalanceLine("Budget Account balance", formats.amount(amount), at?.let { "read ${formats.moment(it, now)}" })
        return when (balance) {
            is BalanceComparison.Compared -> BalancesUi(
                listOf(
                    bank(balance.accountBalance, balance.accountBalanceReadAt, balance.accountBalanceReportedOn),
                    budgetAccount(balance.budgetAccountBalance, balance.budgetAccountBalanceReadAt),
                    BalanceLine("Difference", formats.difference(balance.difference), null),
                ),
            )
            is BalanceComparison.Outdated -> BalancesUi(
                listOf(
                    bank(balance.accountBalance, balance.accountBalanceReadAt, balance.accountBalanceReportedOn),
                    budgetAccount(balance.budgetAccountBalance, balance.budgetAccountBalanceReadAt),
                ),
                "Account Balance outdated · difference hidden", warns = true,
            )
            is BalanceComparison.CurrencyMismatch -> BalancesUi(
                emptyList(),
                "Bank Account in ${balance.bankAccountCurrency.code}, Budget in ${balance.budgetCurrency.code} · " +
                    "currency mismatch · difference hidden",
                warns = true,
            )
            is BalanceComparison.NotKnown -> BalancesUi(
                listOf(
                    balance.accountBalance?.takeIf { balance.accountBalanceKnown }?.let { bank(it, balance.accountBalanceReadAt, balance.accountBalanceReportedOn) }
                        ?: BalanceLine("Account Balance", NOT_KNOWN, null, known = false),
                    budgetAccount(balance.budgetAccountBalance?.takeIf { balance.budgetAccountBalanceKnown }, balance.budgetAccountBalanceReadAt),
                ),
                "no difference shown",
            )
        }
    }

    /** UC-008 BR-014: the balances of [account] in few words, for the compact header of its screen; the times are in its info overlay. */
    fun balanceSummary(account: BankAccountStatus, formats: Formats): String {
        val budgetAccount = when (val balance = account.balance) {
            is BalanceComparison.Compared -> balance.budgetAccountBalance
            is BalanceComparison.Outdated -> balance.budgetAccountBalance
            is BalanceComparison.NotKnown -> balance.budgetAccountBalance?.takeIf { balance.budgetAccountBalanceKnown }
            // A3 of UC-008: both currencies and that the difference is hidden; the Account Balance stays, in its own currency.
            is BalanceComparison.CurrencyMismatch ->
                return listOfNotNull(account.accountBalance?.let { "Bank balance ${listBalance(it, formats)}" }, balances(balance, formats, Instant.EPOCH).note).joinToString(" · ")
        }
        return listOfNotNull("Bank balance ${listBalance(account.accountBalance, formats)}", budgetAccount?.let { "Budget Account ${formats.amount(it)}" }).joinToString(" · ")
    }

    /** The [balances] in one line, as the Bank Account's info overlay shows them. */
    fun balance(balance: BalanceComparison, formats: Formats, now: Instant): String = balances(balance, formats, now).let { shown ->
        (shown.lines.map { listOfNotNull(it.name, it.value, it.time).joinToString(" ") } + listOfNotNull(shown.note)).joinToString(" · ")
    }

    private const val NOT_KNOWN = "not known"

    /** UC-008 A2 (UX-24): the remedy of an outdated Account Balance, a Fetch of its Data Provider and nothing else; else null. */
    fun balanceRemedy(balance: BalanceComparison): String? = (balance as? BalanceComparison.Outdated)?.let {
        "Fetch ${it.dataProviderName?.let { name -> "to ask $name" } ?: "again"} for a newer one; nothing else is needed."
    }
}

/** What a chip of a card says by its colour, beside its words. */
enum class ChipTone { Plain, Good, Attention }

/** A chip of a Bank Account's entry (`budget.html`). */
data class CardChip(val text: String, val tone: ChipTone)

/** UC-008 BR-013: the one entry to what waits for a decision in a Budget. */
data class WaitingEntryUi(val title: String, val detail: String?)

/** How a difference stands by its Account Balance (UC-008 BR-005): highlighted, quiet, or hidden with the reason. */
enum class DifferenceTone { Differs, Match, Hidden }

/** The difference of an entry of the balance list, or why it is not shown. */
data class DifferenceShown(val text: String, val tone: DifferenceTone)

/** One balance, or the difference, with the time it was read; [known] false where the value says that it is not known. */
data class BalanceLine(val name: String, val value: String, val time: String?, val known: Boolean = true)

/** The balances of a Bank Account (UC-008 step 7), and the [note] on a difference that is hidden or not shown; it [warns] when something is wrong with it. */
data class BalancesUi(val lines: List<BalanceLine>, val note: String? = null, val warns: Boolean = false)
