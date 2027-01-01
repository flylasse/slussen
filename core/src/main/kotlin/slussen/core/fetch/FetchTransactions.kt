package slussen.core.fetch

import slussen.core.comparison.Comparison
import slussen.core.connection.ConnectionReads
import slussen.core.connection.proposedMatchesOf
import slussen.core.credential.CredentialStatus
import slussen.core.credential.ServiceCredentials
import slussen.core.identity.BankAccountFingerprint
import slussen.core.journal.DecisionJournal
import slussen.core.operation.OperationCoordinator
import slussen.core.operation.OperationKind
import slussen.core.operation.OperationPermit
import slussen.core.operation.OperationResult
import slussen.core.operation.ScheduledAdmission
import slussen.core.plugin.RegisteredDataProvider
import slussen.core.plugin.RegisteredPlugins
import slussen.core.port.BackOffCause
import slussen.core.port.BankAccountDelivery
import slussen.core.port.DeliveredTransaction
import slussen.core.port.DeliveredTransactions
import slussen.core.port.DeliveryStored
import slussen.core.port.JournalEventKind
import slussen.core.port.NewUnreadableTransaction
import slussen.core.port.Reception
import slussen.core.port.TransactionField
import slussen.core.port.UnreadableTransactionReason
import slussen.core.port.ConnectionStore
import slussen.core.port.FetchOutcome
import slussen.core.port.FetchResultOutcome
import slussen.core.port.FetchStore
import slussen.core.port.NewBackOff
import slussen.core.port.NewAccountBalance
import slussen.core.port.NewFetch
import slussen.core.port.NewOfferedBankAccount
import slussen.core.port.OfferedBankAccountStore
import slussen.core.port.OperatorSettingsStore
import slussen.core.port.ProviderRequestStore
import slussen.core.port.ServiceKey
import slussen.core.port.StartedBy
import slussen.core.port.StoredBackOff
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredDataProvider
import slussen.core.consent.bankWaitUntil
import slussen.core.port.ConsentStore
import slussen.core.request.BankBackOffGate
import slussen.core.request.FetchReads
import slussen.core.request.UnattendedAccesses
import slussen.core.port.ProviderRequestKind
import slussen.core.request.ServiceRequestContext
import slussen.core.request.requestLimitFreesUpAt
import slussen.core.request.requestLimitWarningAt
import slussen.core.request.requestToWaitUntil
import slussen.pluginapi.provider.BankAccountResult
import slussen.pluginapi.provider.BankAccountSelection
import slussen.pluginapi.provider.BankAccountToRead
import slussen.pluginapi.provider.BankOutcome
import slussen.pluginapi.provider.DeliveredBankAccount
import slussen.pluginapi.provider.FetchRequest
import slussen.pluginapi.provider.FetchResponse
import slussen.pluginapi.provider.NotReadCause
import slussen.pluginapi.provider.OperatorPresence
import slussen.pluginapi.provider.ProviderTransaction
import slussen.pluginapi.provider.ReadKind
import slussen.pluginapi.provider.SourceOutcome
import slussen.pluginapi.provider.UnreadableReason
import slussen.pluginapi.request.RefusalReason
import slussen.pluginapi.value.Amount
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Fetch Transactions (UC-001), `:core` `fetch` (ADR-001 §7): the request gate (Back-off, Fetch Cooldown, Request Limit;
 * A1-A3, A16), the Fetch with the Operator present of the transactions and balance of every selected Bank Account
 * (step 4), the Offered Bank Accounts with their balance (step 6), the identification of the Bank Accounts the Operator
 * added (step 6, A10, A18, BR-011), the booked, non-zero Bank Transactions and the Unreadable Transactions of each
 * (steps 7-8, A17, BR-002, BR-003, BR-016), its Account Balance in its own currency (step 8, A21, BR-011), the Decision
 * Journal (step 9), the Back-offs a Data Provider asks for (A5, A15), and the Fetch record with its outcome and the Fetch
 * Result of each Bank Account it selected (step 11, A2, A6-A8, A19, A20), then the Comparison with the Budget App (step
 * 10, UC-003) in the same operation; the Fetch of one Budget (A11), and the Scheduled Fetch without the Operator present
 * (A12, A14, BR-013), deferred by the coordinator while an Upload Plan is open or written (ADR-007 §2).
 */
class FetchTransactions(
    private val plugins: RegisteredPlugins,
    private val credentials: ServiceCredentials,
    private val connections: ConnectionStore,
    private val offered: OfferedBankAccountStore,
    private val fetches: FetchStore,
    private val providerRequests: ProviderRequestStore,
    private val coordinator: OperationCoordinator,
    private val settings: OperatorSettingsStore,
    private val journal: DecisionJournal,
    private val clock: Clock,
    /** UC-001 A21: the balances reported in another currency, which the import status shows (UC-008). */
    private val notices: FetchNotices = FetchNotices(),
    /** Step 10: the Comparison with the Budget App (UC-003) that follows the Fetch within the same operation. */
    private val comparison: Comparison? = null,
    /**
     * O-10 (UC-007): the Bank Consents and Bank Sessions through which a Data Provider that needs a Bank Consent is read
     * (A4, A9); without it no Bank of such a Data Provider is contacted (BR-008).
     */
    private val consents: ConsentStore? = null,
) {
    private val connectionReads = ConnectionReads(plugins, connections, offered)

    /** A Fetch Cooldown that holds: from the last successful Fetch at [lastFetchAt] to [endsAt]. */
    private data class Cooldown(val lastFetchAt: Instant, val endsAt: Instant)

    /** A Bank Account selected at step 3 with what to read of it. */
    private data class Selected(val bankAccount: StoredBankAccount, val read: BankAccountToRead)

    // UC-001 BR-001: Slussen contacts a Data Provider only in a Fetch the Operator starts, never when the app is opened.
    /**
     * Step 1: the Operator starts a Fetch of the Data Provider [service]; [confirmedDespiteWarning] answers A16, and
     * [confirmedUnattended] A22.
     */
    suspend fun fetch(service: ServiceKey, confirmedDespiteWarning: Boolean = false, confirmedUnattended: Boolean = false): FetchStart =
        admitted { permit -> listOf(fetchOne(plugins.dataProvider(service), permit, confirmedDespiteWarning, confirmedUnattended = confirmedUnattended)) }

    /** A11: the Operator starts a Fetch of all Data Providers in use, each in turn under its own gate (BR-010). */
    suspend fun fetchAll(): FetchStart = admitted { permit ->
        val bankAccounts = connections.bankAccounts()
        plugins.dataProviders.filter { inUse(it, bankAccounts) }.map { provider ->
            // UC-001 BR-010: A failure, a Back-off, a Fetch Cooldown or a reached Request Limit of one Data Provider leaves the Fetch of every other Data Provider unaffected.
            fetchOne(provider, permit, confirmedDespiteWarning = false)
        }
    }

    /**
     * A11 (S-B-40): the Operator starts a Fetch of the Data Providers that read a Bank Account mapped into the Budget
     * [budgetId], for its transactions or for its balance only (BR-011), each under its own gate (BR-010) and reading
     * every Bank Account step 3 selects for it, also one mapped into another Budget. No screen offers it yet (G-05).
     */
    suspend fun fetchBudget(budgetId: Long): FetchStart = admitted { permit ->
        val bankAccounts = connections.bankAccounts()
        val budgetAccounts = connections.budgets().firstOrNull { it.id == budgetId }?.budgetAccounts.orEmpty().map { it.id }.toSet()
        // UC-001 BR-010: A failure, a Back-off, a Fetch Cooldown or a reached Request Limit of one Data Provider leaves the Fetch of every other Data Provider unaffected.
        plugins.dataProviders.filter { provider ->
            selectedBankAccounts(bankAccounts, provider.stored.id).any { (bankAccount, _) -> bankAccount.mapping?.budgetAccountId in budgetAccounts }
        }.map { provider -> fetchOne(provider, permit, confirmedDespiteWarning = false) }
    }

    /**
     * A12: the Scheduled Fetch, the entry point of the Fetch Schedule's worker. It returns when the Fetch of every Data
     * Provider in use and the Comparison that follows have ended, or at once when it is deferred or switched off; it
     * needs nothing a screen holds. Its outcome is also what it stored (BR-013), so a process that ends after it loses
     * nothing the Operator is shown but what only the process held (A21, UC-003 A1). It throws only what storage throws;
     * its caller repeats nothing (BR-005, BR-013).
     */
    suspend fun scheduledFetch(): ScheduledFetchOutcome {
        // UC-001 BR-013: The Fetch Schedule can be lowered to 0 to switch Scheduled Fetches off.
        if (settings.current().scheduledFetchesPerDay == 0) return ScheduledFetchOutcome.SwitchedOff
        return scheduledOutcome(coordinator.runScheduledFetch { permit -> scheduledRun(permit) })
    }

    /**
     * BR-013, ADR-007 §2: the deferred Scheduled Fetch, started once when the mode has returned to Normal in this
     * running process. The operation that ends a pause (the Upload Plan confirmed and written, cancelled, left or
     * expired) calls it once it has left the lane; a start of Slussen never calls it (BR-001, UC-008 BR-001).
     */
    suspend fun scheduledFetchAfterPause(): ScheduledFetchOutcome {
        if (settings.current().scheduledFetchesPerDay == 0) return ScheduledFetchOutcome.SwitchedOff
        return scheduledOutcome(coordinator.runDeferredScheduledFetch { permit -> scheduledRun(permit) })
    }

    private fun scheduledOutcome(admission: ScheduledAdmission<ScheduledFetchOutcome.Ran>): ScheduledFetchOutcome = when (admission) {
        is ScheduledAdmission.Ran -> admission.value
        is ScheduledAdmission.Deferred -> ScheduledFetchOutcome.Deferred(admission.reason)
        ScheduledAdmission.NoneDeferred -> ScheduledFetchOutcome.NoneDeferred
    }

    // UC-001 BR-013: A Scheduled Fetch fetches all Data Providers that have credentials entered or a Bank Account and compares, and never prepares an Upload Plan, writes to the Budget App or waits for an answer from the Operator.
    /** A12 steps 1-2: steps 2 to 9 for each Data Provider in use in turn, without the Operator present, then the Comparison. */
    private suspend fun scheduledRun(permit: OperationPermit): ScheduledFetchOutcome.Ran {
        val bankAccounts = connections.bankAccounts()
        val reports = plugins.dataProviders.filter { inUse(it, bankAccounts) }.map { provider ->
            fetchOne(provider, permit, confirmedDespiteWarning = false, startedBy = StartedBy.Schedule)
        }
        return ScheduledFetchOutcome.Ran(reports, comparedAfter(reports, permit))
    }

    /** Step 10, A2, A11, A12 step 2: the Comparison that follows a Fetch that stored what it read or was served from the Fetch Cooldown. */
    private suspend fun comparedAfter(reports: List<FetchReport>, permit: OperationPermit) =
        if (reports.any { it is FetchReport.Fetched || it is FetchReport.ServedFromFetchCooldown }) comparison?.compare(permit) else null

    private suspend fun admitted(block: suspend (OperationPermit) -> List<FetchReport>): FetchStart {
        // UC-006 BR-005: While an Upload Plan awaits confirmation or an Upload is written, no Fetch the Operator starts runs.
        val result = coordinator.run(OperationKind.Fetch, StartedBy.Operator) { permit ->
            val reports = block(permit)
            // Step 10, A2, A11: a Fetch that stored what it read, or was served from the Fetch Cooldown, compares with the Budget App (UC-003) in the same operation; A1, A3, A6 and A7 end before it.
            FetchStart.Ran(reports, comparedAfter(reports, permit))
        }
        return when (result) {
            is OperationResult.Ran -> result.value
            is OperationResult.Refused -> FetchStart.Unavailable(result.reason)
        }
    }

    /** UC-014 BR-007: a Data Provider is in use when its credentials are entered or it has a Bank Account. */
    private suspend fun inUse(provider: RegisteredDataProvider, bankAccounts: List<StoredBankAccount>): Boolean =
        credentials.status(provider.key) != CredentialStatus.Missing ||
            bankAccounts.any { it.dataProviderId == provider.stored.id || it.balanceDataProviderId == provider.stored.id }

    private suspend fun fetchOne(
        provider: RegisteredDataProvider,
        permit: OperationPermit,
        confirmedDespiteWarning: Boolean,
        startedBy: StartedBy = StartedBy.Operator,
        confirmedUnattended: Boolean = false,
    ): FetchReport {
        val key = provider.key
        val stored = provider.stored
        val name = stored.name
        // P9-16, ADR-007 §1: the screens show which Data Provider the running Fetch reads now.
        permit.workingOn(name)
        // UC-014 BR-005: Without entered credentials the Data Provider is not contacted; credentials missing is shown.
        val credential = credentials.stored(key) ?: return FetchReport.CredentialsMissing(key, name)
        // UC-014 BR-005: A Data Provider that refused Slussen's credentials is not contacted until new ones are accepted.
        if (refusedCredentials(provider)) return FetchReport.CredentialsRefused(key, name)
        val startedAt = clock.instant()
        val backOffs = fetches.backOffsOf(stored.id)
        // UC-001 BR-004: While a Back-off with cause Request To Wait holds, the Data Provider is not contacted, whoever starts the Fetch.
        backOffs.requestToWaitUntil(startedAt)?.let { until ->
            record(stored, startedAt, FetchOutcome.WaitingForBackOff, startedBy)
            return FetchReport.WaitingForProvider(key, name, until)
        }
        if (startedBy == StartedBy.Schedule) {
            // UC-001 BR-015: During a Request Limit warning no Scheduled Fetch contacts that Data Provider (A1).
            backOffs.requestLimitWarningAt(startedAt)?.let { warning ->
                record(stored, startedAt, FetchOutcome.WaitingForBackOff, startedBy)
                return FetchReport.WaitingForProvider(key, name, warning.endsAt)
            }
        }
        val all = selectedBankAccounts(connections.bankAccounts(), stored.id)
        // A4, A10, BR-004, BR-008: through a Data Provider that needs a Bank Consent, only the Bank Accounts of a Bank with a valid Bank Consent that covers them and asks no wait are read.
        val consented = if (stored.needsBankConsent) ConsentedSelection.of(stored.id, all, consents, connections, offered, backOffs, startedAt) else null
        val selected = consented?.readable?.map { Selected(it.bankAccount, it.read) } ?: all.map { (bankAccount, read) -> Selected(bankAccount, read) }
        if (consented != null && selected.isEmpty()) return nothingToRead(provider, consented, all.isNotEmpty(), startedAt, startedBy)
        val cooldown = cooldownOf(stored, startedAt)
        val toRead = if (cooldown == null) selected else notReadSinceIdentified(stored, selected)
        if (cooldown != null && toRead.isEmpty()) {
            record(stored, startedAt, FetchOutcome.ServedFromFetchCooldown, startedBy)
            return FetchReport.ServedFromFetchCooldown(key, name, cooldown.lastFetchAt, cooldown.endsAt, read = null, requestLimitFreesUpAt = null)
        }
        // UC-001 BR-007: A Data Provider gets at most its Request Limit of requests in the preceding 24 hours, also within the Fetch Cooldown.
        requestLimitFreesUpAt(providerRequests, stored, startedAt)?.let { freesUpAt ->
            if (cooldown != null) {
                record(stored, startedAt, FetchOutcome.ServedFromFetchCooldown, startedBy)
                return FetchReport.ServedFromFetchCooldown(key, name, cooldown.lastFetchAt, cooldown.endsAt, read = null, requestLimitFreesUpAt = freesUpAt)
            }
            record(stored, startedAt, FetchOutcome.RequestLimitReached, startedBy)
            return FetchReport.RequestLimitReached(key, name, freesUpAt)
        }
        // UC-001 BR-015: During a Request Limit warning a Fetch the Operator starts is made only after the Operator has seen the warning and confirmed.
        val warning = backOffs.requestLimitWarningAt(startedAt)
        if (warning != null && !confirmedDespiteWarning) {
            return FetchReport.WarningToConfirm(key, name, RequestLimitWarningShown(warning.startsAt, warning.endsAt))
        }
        // UC-001 BR-012: Before a Fetch the Operator starts reads a Bank whose requests cannot show that he is present, Slussen says so, with the Unattended Accesses used, and asks (A22).
        if (consented != null && startedBy == StartedBy.Operator && !confirmedUnattended) {
            val capability = provider.plugin.bankConsent
            val unattended = capability?.let { consented.unattendedBanks(toRead.map { it.read }, it, stored.id, providerRequests, startedAt) }.orEmpty()
            if (unattended.isNotEmpty()) return FetchReport.UnattendedToConfirm(key, name, unattended, warningConfirmed = warning != null)
        }
        // UC-001 BR-012: A Scheduled Fetch reads the transactions of a Bank Account at most 4 times and its balance at most 4 times in any 24 hours, through a Data Provider that needs a Bank Consent, each counted apart; a Fetch the Operator starts is never refused by this count.
        val limit = if (consented != null && startedBy == StartedBy.Schedule) {
            accessLimitOf(toRead, UnattendedAccesses.of(providerRequests, stored.id, startedAt))
        } else {
            null
        }
        // A13 of UC-001: when no read is left, the Data Provider is not contacted at all.
        if (limit != null && limit.reading.isEmpty()) return heldByAccessLimit(provider, consented!!, limit, startedAt, startedBy, cooldown)
        val reading = limit?.reading ?: toRead
        // UC-001 BR-013: Every request a Scheduled Fetch sends is kept as an unattended Provider Request, with the Bank Account it reads when it reads one.
        val reads = FetchReads(
            reading.associate { it.read.providerReference to it.bankAccount.id },
            scheduled = startedBy == StartedBy.Schedule,
            // E6 review item 3: the gate counts the Unattended Accesses at the time this choice was made.
            countedAt = startedAt,
        )
        val context = credentials.context(key, permit, credential, reads).let { base ->
            // UC-001 BR-004: a Back-off of one Bank, also one it asks for during this Fetch, holds for every request to that Bank.
            if (consented == null) base else ServiceRequestContext(BankBackOffGate(base.gate, stored.id, consented.bankIds, fetches, clock), base.timeout, base.credential)
        }
        val response = provider.plugin.fetch(request(reading, startedAt, startedBy, consented), context)
        return answered(provider, response, reading, startedAt, cooldown, backOffs, startedBy, consented, limit)
    }

    /**
     * A13, BR-012: what a Scheduled Fetch reads of [toRead] under the Unattended Access limit. [reading] holds each Bank
     * Account with what is still to be read of it (its balance only when its transactions reached the limit, its
     * transactions only when its balance did); [leftOut] the Bank Accounts of which nothing is read; [transactionsHeld] the
     * Bank Accounts whose transactions are held back while their balance is read; [held] what the report names.
     */
    private class AccessLimit(
        val reading: List<Selected>,
        val leftOut: List<StoredBankAccount>,
        val transactionsHeld: Set<Long>,
        val held: List<AccessLimitHeld>,
    )

    private fun accessLimitOf(toRead: List<Selected>, accesses: UnattendedAccesses): AccessLimit {
        val reading = mutableListOf<Selected>()
        val leftOut = mutableListOf<StoredBankAccount>()
        val transactionsHeld = mutableSetOf<Long>()
        val held = mutableListOf<AccessLimitHeld>()
        toRead.forEach { selected ->
            val bankAccount = selected.bankAccount
            val asked = selected.read.read
            // UC-001 BR-012: the transactions and the balance of a Bank Account are counted apart, from the stored Provider Requests.
            val transactionsFreeAt = if (asked != ReadKind.Balance) accesses.freesUpAt(bankAccount.id, ProviderRequestKind.Transactions) else null
            val balanceFreeAt = if (asked != ReadKind.Transactions) accesses.freesUpAt(bankAccount.id, ProviderRequestKind.Balance) else null
            if (transactionsFreeAt == null && balanceFreeAt == null) {
                reading += selected
                return@forEach
            }
            held += AccessLimitHeld(bankAccount.name, transactionsFreeAt, balanceFreeAt)
            val readsTransactions = asked != ReadKind.Balance && transactionsFreeAt == null
            val readsBalance = asked != ReadKind.Transactions && balanceFreeAt == null
            when {
                // A13 step 1: the Bank Account is left out without contacting its Bank.
                !readsTransactions && !readsBalance -> leftOut += bankAccount
                // A13, BR-012: the refusal of one read leaves the other.
                readsTransactions -> reading += selected.copy(read = selected.read.copy(read = ReadKind.Transactions))
                else -> {
                    reading += selected.copy(read = selected.read.copy(read = ReadKind.Balance))
                    transactionsHeld += bankAccount.id
                }
            }
        }
        return AccessLimit(reading, leftOut, transactionsHeld, held)
    }

    /**
     * A13 step 4: a Scheduled Fetch in which the Unattended Access limit left every selected Bank Account out sends
     * nothing. The Fetch is recorded as served from the Fetch Cooldown within it, as Not Consented when a Bank Account
     * was left out for its Bank Consent (A4, A10), otherwise as Access Limit Reached (S-B-56), with Access Limit Reached
     * for each Bank Account the limit left out and the outcome of each one left out before.
     */
    private suspend fun heldByAccessLimit(
        provider: RegisteredDataProvider,
        consented: ConsentedSelection,
        limit: AccessLimit,
        startedAt: Instant,
        startedBy: StartedBy,
        cooldown: Cooldown?,
    ): FetchReport {
        val stored = provider.stored
        val outcome = when {
            cooldown != null -> FetchOutcome.ServedFromFetchCooldown
            consented.missingConsent.isNotEmpty() || consented.notRecognised.isNotEmpty() -> FetchOutcome.NotConsented
            // A13 step 4 of UC-001: the limit left every Bank Account out; no Back-off holds.
            else -> FetchOutcome.AccessLimitReached
        }
        val fetchId = record(stored, startedAt, outcome, startedBy)
        consented.leftOutResults(fetchId).forEach { fetches.storeBankAccountDelivery(it) }
        // A13 step 3: the outcome Access Limit Reached for each Bank Account left out; nothing of it changes.
        limit.leftOut.forEach { fetches.storeBankAccountDelivery(BankAccountDelivery(fetchId, it.id, FetchResultOutcome.AccessLimitReached, 0, balance = null)) }
        if (cooldown != null) {
            return FetchReport.ServedFromFetchCooldown(provider.key, stored.name, cooldown.lastFetchAt, cooldown.endsAt, read = null, requestLimitFreesUpAt = null)
        }
        return FetchReport.NothingToRead(
            provider.key,
            stored.name,
            missingConsent = consented.missingConsent.map { it.name },
            notRecognised = consented.notRecognised.map { it.name },
            banksWaiting = consented.waiting,
            accessLimitReached = limit.held,
        )
    }

    /**
     * Step 4: what is asked of the Data Provider, with the Operator present, for the fetch period: the transactions and
     * the balance of each selected Bank Account, only the balance of one whose transactions come from Transaction Files
     * (see [selected]).
     */
    private suspend fun request(toRead: List<Selected>, now: Instant, startedBy: StartedBy, consented: ConsentedSelection?): FetchRequest {
        val today = now.atZone(clock.zone).toLocalDate()
        return FetchRequest(
            // Step 4: with no Bank Account to read, the Bank Accounts the Data Provider offers are asked for, with their balances.
            bankAccounts = if (toRead.isEmpty()) {
                BankAccountSelection.AllForIdentification(ReadKind.Balance)
            } else {
                BankAccountSelection.Selected(toRead.map { it.read })
            },
            // UC-001 BR-009: A Fetch asks for the transactions of the fetch period, an Operator Setting.
            periodFrom = today.minusDays(settings.current().fetchPeriodDays.toLong()),
            periodTo = today,
            // UC-001 BR-012: A Fetch the Operator starts is made with the Operator present; a Scheduled Fetch is unattended.
            presence = if (startedBy == StartedBy.Schedule) OperatorPresence.Unattended else OperatorPresence.OperatorPresent,
            // A4 (S-B-47): the Bank Session of each Bank read, and none of a Bank without a valid Bank Consent.
            sessions = consented?.sessions(toRead.map { it.read }).orEmpty(),
        )
    }

    /**
     * A4, A1 for one Bank, A10: through a Data Provider that needs a Bank Consent no selected Bank Account can be read,
     * so no Bank is contacted (BR-008). When Bank Accounts were selected, the Fetch is recorded, as Waiting For Back-off
     * when only Back-offs of Banks held them, otherwise as Not Consented, with the outcome of each one left out; with
     * none selected, nothing is recorded.
     */
    private suspend fun nothingToRead(
        provider: RegisteredDataProvider,
        consented: ConsentedSelection,
        anySelected: Boolean,
        startedAt: Instant,
        startedBy: StartedBy,
    ): FetchReport {
        val stored = provider.stored
        if (anySelected) {
            val onlyWaiting = consented.missingConsent.isEmpty() && consented.notRecognised.isEmpty()
            val fetchId = record(stored, startedAt, if (onlyWaiting) FetchOutcome.WaitingForBackOff else FetchOutcome.NotConsented, startedBy)
            consented.leftOutResults(fetchId).forEach { fetches.storeBankAccountDelivery(it) }
        }
        return FetchReport.NothingToRead(
            provider.key,
            stored.name,
            missingConsent = consented.missingConsent.map { it.name },
            notRecognised = consented.notRecognised.map { it.name },
            banksWaiting = consented.waiting,
            bankConsentGranted = !anySelected && consented.anyValidConsent,
            toMap = if (!anySelected && consented.anyValidConsent) toMapOf(stored) else 0,
        )
    }

    /**
     * S-B-140: the Bank Accounts of [stored] that wait only for their Account Mapping: those imported and still to map
     * (UC-013 BR-012) and those added whose Account Mapping was removed, but no Retired Account.
     */
    private suspend fun toMapOf(stored: StoredDataProvider): Int {
        val snapshot = connectionReads.snapshot()
        return connectionReads.toMap(snapshot).count { it.dataProviderId == stored.id } +
            snapshot.bankAccounts.count { it.dataProviderId == stored.id && !it.retired && it.mapping == null }
    }

    // UC-001 BR-006: Within the Fetch Cooldown a Bank Account is read until it has a Fetch Result Fetched since it was added or identified again.
    /**
     * A2: of the [selected] Bank Accounts, those not read since the Operator added them or confirmed or changed their
     * identification (`BANK_ACCOUNT.identified_at`), that is, without a Fetch Result Fetched of a Fetch started since then
     * (S-T-02, issue #9). A read that failed, was not delivered or needed a sign-in does not count.
     */
    private suspend fun notReadSinceIdentified(stored: StoredDataProvider, selected: List<Selected>): List<Selected> {
        val fetchesOf = fetches.fetchesOf(stored.id)
        return selected.filter { candidate ->
            val bankAccount = candidate.bankAccount
            fetchesOf.none { fetch ->
                !fetch.startedAt.isBefore(bankAccount.identifiedAt) &&
                    fetch.results.any { it.bankAccountId == bankAccount.id && it.outcome == FetchResultOutcome.Fetched }
            }
        }
    }

    /** A2: the Fetch Cooldown that holds at [now] after the last successful Fetch, or null. */
    private suspend fun cooldownOf(stored: StoredDataProvider, now: Instant): Cooldown? {
        // UC-001 BR-006: A Fetch Cooldown of 0 is switched off; otherwise it is the Operator's value, whose default the part declares.
        if (stored.fetchCooldownMinutes == 0) return null
        val last = fetches.fetchesOf(stored.id).firstOrNull { it.outcome == FetchOutcome.Fetched } ?: return null
        // UC-001 BR-006: A Fetch that delivered no Bank Account does not start a Fetch Cooldown; through a Data Provider that needs a Bank Consent, it delivered one when it read at least one Bank Account.
        val delivered = if (stored.needsBankConsent) {
            last.results.any { it.outcome == FetchResultOutcome.Fetched }
        } else {
            offered.offered().any { it.dataProviderId == stored.id && !it.offeredAt.isBefore(last.startedAt) }
        }
        if (!delivered) return null
        val endsAt = last.startedAt.plus(Duration.ofMinutes(stored.fetchCooldownMinutes.toLong()))
        return if (now.isBefore(endsAt)) Cooldown(last.startedAt, endsAt) else null
    }

    private suspend fun answered(
        provider: RegisteredDataProvider,
        response: FetchResponse,
        toRead: List<Selected>,
        startedAt: Instant,
        cooldown: Cooldown?,
        backOffs: List<StoredBackOff>,
        startedBy: StartedBy,
        consented: ConsentedSelection?,
        limit: AccessLimit?,
    ): FetchReport {
        if (consented != null) return answeredThroughBankSessions(provider, response, toRead, startedAt, cooldown, backOffs, startedBy, consented, limit)
        val key = provider.key
        val stored = provider.stored
        val name = stored.name
        // Per-Bank outcomes (A5 for one Bank, A9) concern only Data Providers that need a Bank Consent: answeredThroughBankSessions.
        return when (val outcome = response.sourceOutcome) {
            SourceOutcome.Completed, is SourceOutcome.AskedToWait, SourceOutcome.RequestLimitWarning -> {
                val waitingUntil = (outcome as? SourceOutcome.AskedToWait)?.let { startWait(stored, it.until, startedAt) }
                val warning = if (outcome == SourceOutcome.RequestLimitWarning) startWarning(stored, backOffs, startedAt) else null
                if (waitingUntil != null && response.bankAccounts.isEmpty()) {
                    record(stored, startedAt, FetchOutcome.WaitingForBackOff, startedBy)
                    return FetchReport.WaitingForProvider(key, name, waitingUntil)
                }
                val answeredAt = clock.instant()
                // UC-009 BR-004: a reference that two delivered Bank Accounts share identifies neither; neither is kept or identified.
                val shared = response.bankAccounts.groupingBy { it.providerReference }.eachCount().filterValues { it > 1 }.keys
                val usable = response.bankAccounts.filter { it.providerReference !in shared }
                val kept = keep(provider, usable, toRead, startedAt, waitingUntil, warning)
                    .copy(sharedReference = response.bankAccounts.size - usable.size)
                // UC-001 BR-006: A read within the Fetch Cooldown is recorded as served from it, so it neither starts nor extends it.
                val fetchId = record(stored, startedAt, if (cooldown == null) FetchOutcome.Fetched else FetchOutcome.ServedFromFetchCooldown, startedBy)
                // A2 step 3: a Fetch Served From Fetch Cooldown carries the outcome of each Bank Account it read.
                val fetched = storeDeliveries(fetchId, stored, usable, shared, toRead, startedAt, answeredAt, waiting = waitingUntil != null).let { outcomes ->
                    kept.copy(
                        notDelivered = outcomes.notDelivered,
                        signInNeeded = outcomes.signInNeeded,
                        balancesInOtherCurrency = outcomes.balancesInOtherCurrency,
                    )
                }
                if (cooldown == null) {
                    fetched
                } else {
                    FetchReport.ServedFromFetchCooldown(key, name, cooldown.lastFetchAt, cooldown.endsAt, read = fetched, requestLimitFreesUpAt = null)
                }
            }
            // UC-001 BR-005: A timeout, an outage or an unreadable answer starts no Back-off; the Operator can fetch again at any time, and a Scheduled Fetch that meets it is not repeated (A14).
            is SourceOutcome.TransientFailure -> {
                record(stored, startedAt, FetchOutcome.Failed, startedBy)
                FetchReport.Failed(key, name, outcome.kind, startedAt)
            }
            // UC-014 BR-005: A Data Provider that refuses Slussen's credentials is not contacted until new ones are accepted.
            SourceOutcome.CredentialsRefused -> {
                credentials.markRefused(key)
                record(stored, startedAt, FetchOutcome.CredentialsRefused, startedBy)
                FetchReport.CredentialsRefused(key, name)
            }
            is SourceOutcome.StoppedByGate -> stoppedByGate(stored, key, outcome.reason, startedAt, startedBy)
        }
    }

    /**
     * Steps 6-11 through a Data Provider that needs a Bank Consent (S-B-47, S-B-55): what each Bank answered for itself
     * holds for that Bank only (A5, A9), counted from the time of the answer; what the Fetch read completely is stored
     * whatever stopped the rest: a request to wait (A5), a refusal of the credentials (A7), a failure in transit (A6),
     * whose Bank Accounts not read are failed with its reason, or the gate (BR-007). The Fetch is recorded as Fetched
     * when it read a Bank Account or reported a failure of one, as Failed after a failure in transit that left nothing
     * read, and as Credentials Refused after that refusal.
     */
    private suspend fun answeredThroughBankSessions(
        provider: RegisteredDataProvider,
        response: FetchResponse,
        toRead: List<Selected>,
        startedAt: Instant,
        cooldown: Cooldown?,
        backOffs: List<StoredBackOff>,
        startedBy: StartedBy,
        consented: ConsentedSelection,
        limit: AccessLimit?,
    ): FetchReport {
        val key = provider.key
        val stored = provider.stored
        val name = stored.name
        val outcome = response.sourceOutcome
        // UC-001 BR-004: a request to wait, of a Bank or of the whole Data Provider, counts from the time of the answer.
        val answeredAt = clock.instant()
        val banks = bankOutcomes(stored, response, consented, answeredAt)
        val waitingUntil = (outcome as? SourceOutcome.AskedToWait)?.let { startWait(stored, it.until, answeredAt) }
        val warning = if (outcome == SourceOutcome.RequestLimitWarning) startWarning(stored, backOffs, answeredAt) else null
        // UC-014 BR-005: A Data Provider that refuses Slussen's credentials is not contacted until new ones are accepted.
        if (outcome == SourceOutcome.CredentialsRefused) credentials.markRefused(key)
        val anyRead = response.bankAccounts.any { it.result is BankAccountResult.Read }
        val anyResult = response.bankAccounts.any { it.result !is BankAccountResult.NotRead } || banks.consentRefused.isNotEmpty()
        when {
            outcome is SourceOutcome.StoppedByGate && !anyResult && response.bankOutcomes.isEmpty() ->
                return stoppedByGate(stored, key, outcome.reason, startedAt, startedBy)
            // A5: nothing was read while the whole Data Provider asks to wait.
            waitingUntil != null && !anyResult -> {
                record(stored, startedAt, FetchOutcome.WaitingForBackOff, startedBy)
                return FetchReport.WaitingForProvider(key, name, waitingUntil)
            }
        }
        val failedInTransit = outcome as? SourceOutcome.TransientFailure
        val recorded = when {
            outcome == SourceOutcome.CredentialsRefused -> FetchOutcome.CredentialsRefused
            // A6: a failure in transit before anything was read; the Bank Accounts it reached are failed with it.
            failedInTransit != null && !anyRead -> FetchOutcome.Failed
            // UC-001 BR-006: A read within the Fetch Cooldown is recorded as served from it, so it neither starts nor extends it.
            cooldown == null -> FetchOutcome.Fetched
            else -> FetchOutcome.ServedFromFetchCooldown
        }
        // UC-009 BR-004: a reference that two delivered Bank Accounts share identifies neither.
        val shared = response.bankAccounts.groupingBy { it.providerReference }.eachCount().filterValues { it > 1 }.keys
        val usable = response.bankAccounts.filter { it.providerReference !in shared }
        val kept = keep(provider, usable, toRead, startedAt, waitingUntil, warning).copy(sharedReference = response.bankAccounts.size - usable.size)
        val fetchId = record(stored, startedAt, recorded, startedBy)
        val refusedBanks = banks.consentRefused.toSet()
        val outcomes = storeDeliveries(
            fetchId, stored, usable, shared, toRead, startedAt, answeredAt, waiting = waitingUntil != null,
            // A9 step 2: the Bank Accounts of a Bank that refused its Bank Consent, not read, record Not Consented.
            notConsented = { bankAccount -> consented.bankOf(bankAccount) in refusedBanks },
            accessLimited = limit?.transactionsHeld.orEmpty(),
            gateRefusalIsAccessLimit = limit != null,
        )
        // A4, A10: the Bank Accounts left out before anything was sent, each with its outcome; nothing of them changes.
        consented.leftOutResults(fetchId).forEach { fetches.storeBankAccountDelivery(it) }
        // A13 step 3: the Bank Accounts the Unattended Access limit left out record Access Limit Reached; nothing of them changes.
        limit?.leftOut?.forEach { fetches.storeBankAccountDelivery(BankAccountDelivery(fetchId, it.id, FetchResultOutcome.AccessLimitReached, 0, balance = null)) }
        val failedKinds = usable.mapNotNull { one -> (one.result as? BankAccountResult.Failed)?.let { one.providerReference to it.kind } }.toMap()
        val fetched = kept.copy(
            notDelivered = outcomes.notDelivered,
            signInNeeded = outcomes.signInNeeded,
            balancesInOtherCurrency = outcomes.balancesInOtherCurrency,
            failedWith = toRead.mapNotNull { s -> failedKinds[s.read.providerReference]?.let { s.bankAccount.name to it } }.toMap(),
            missingConsent = consented.missingConsent.map { it.name },
            notRecognised = consented.notRecognised.map { it.name },
            consentRefused = banks.consentRefused,
            banksWaiting = consented.waiting + banks.waiting,
            stoppedByGate = (outcome as? SourceOutcome.StoppedByGate)?.reason,
            requestLimitFreesUpAt = (outcome as? SourceOutcome.StoppedByGate)?.takeIf { it.reason == RefusalReason.RequestLimitReached }
                ?.let { requestLimitFreesUpAt(providerRequests, stored, clock.instant()) },
            accessLimitReached = limit?.held.orEmpty(),
        )
        return when (recorded) {
            FetchOutcome.CredentialsRefused -> FetchReport.CredentialsRefused(key, name)
            FetchOutcome.Failed -> FetchReport.Failed(key, name, failedInTransit!!.kind, startedAt)
            FetchOutcome.ServedFromFetchCooldown ->
                FetchReport.ServedFromFetchCooldown(key, name, cooldown!!.lastFetchAt, cooldown.endsAt, read = fetched, requestLimitFreesUpAt = null)
            else -> fetched
        }
    }

    /** What the Banks answered for themselves in one Fetch (A5 for one Bank, A9), by the Bank's name. */
    private data class BankAnswers(val waiting: List<BankWaiting> = emptyList(), val consentRefused: List<String> = emptyList())

    /**
     * A5 for one Bank: a Back-off with cause Request To Wait of that Bank only, for the period it names or the default
     * wait (BR-004); a refusal of the gate for one Bank is such a Back-off already. A9: the Bank Consent of a Bank that
     * no longer accepts it is treated as expired from now on, by storing the time of the refusal with it, and no Back-off
     * starts for it. Only the Banks this Fetch handed a Bank Session for are taken.
     */
    private suspend fun bankOutcomes(stored: StoredDataProvider, response: FetchResponse, consented: ConsentedSelection, now: Instant): BankAnswers {
        val handed = consented.readable.map { it.bankName }.toSet()
        val waiting = mutableListOf<BankWaiting>()
        val refused = mutableListOf<String>()
        response.bankOutcomes.filter { it.bankReference in handed }.distinctBy { it.bankReference to it::class }.forEach { answer ->
            val bankId = consented.bankIds.getValue(answer.bankReference)
            val ofBank = consented.readable.filter { it.bankName == answer.bankReference }.map { it.bankAccount.name }
            when (answer) {
                is BankOutcome.AskedToWait -> {
                    // UC-001 BR-004: A request to wait lasts the period the Bank names, or the default wait, an Operator Setting, when it names none.
                    val endsAt = answer.until?.takeIf { it.isAfter(now) } ?: now.plus(Duration.ofHours(settings.current().defaultWaitHours.toLong()))
                    fetches.startBackOff(NewBackOff(stored.id, bankId, BackOffCause.RequestToWait, now, endsAt))
                    waiting += BankWaiting(answer.bankReference, endsAt, ofBank)
                }
                is BankOutcome.ConsentRefused -> {
                    // A9 of UC-001: treated as expired from now on, and no Back-off starts for that Bank.
                    consents?.markRefused(bankId, stored.id, now)
                    refused += answer.bankReference
                }
                is BankOutcome.StoppedByGate -> fetches.backOffsOf(stored.id).bankWaitUntil(bankId, now)?.let { waiting += BankWaiting(answer.bankReference, it, ofBank) }
            }
        }
        return BankAnswers(waiting, refused)
    }

    /** The gate refused the request after step 2 had let it through: recorded as A1 or A3 would record it. */
    private suspend fun stoppedByGate(
        stored: StoredDataProvider,
        key: ServiceKey,
        reason: RefusalReason,
        startedAt: Instant,
        startedBy: StartedBy,
    ): FetchReport =
        when (reason) {
            RefusalReason.BackOff -> {
                record(stored, startedAt, FetchOutcome.WaitingForBackOff, startedBy)
                FetchReport.WaitingForProvider(key, stored.name, fetches.backOffsOf(stored.id).requestToWaitUntil(startedAt) ?: startedAt)
            }
            RefusalReason.RequestLimitReached -> {
                record(stored, startedAt, FetchOutcome.RequestLimitReached, startedBy)
                FetchReport.RequestLimitReached(key, stored.name, requestLimitFreesUpAt(providerRequests, stored, startedAt) ?: startedAt)
            }
            RefusalReason.UnattendedAccessLimitReached, RefusalReason.OperationEnded -> FetchReport.NotSent(key, stored.name, reason)
        }

    /** A5: the Back-off with cause Request To Wait for the whole Data Provider, until [until] or for the default wait. */
    private suspend fun startWait(stored: StoredDataProvider, until: Instant?, now: Instant): Instant {
        // UC-001 BR-004: A request to wait lasts the period the Data Provider names, or the default wait, an Operator Setting, when it names none.
        val endsAt = until?.takeIf { it.isAfter(now) } ?: now.plus(Duration.ofHours(settings.current().defaultWaitHours.toLong()))
        fetches.startBackOff(NewBackOff(stored.id, null, BackOffCause.RequestToWait, now, endsAt))
        return endsAt
    }

    /** A15: the Back-off with cause Request Limit Warning for the Request Limit warning pause from the first warning. */
    private suspend fun startWarning(stored: StoredDataProvider, backOffs: List<StoredBackOff>, now: Instant): RequestLimitWarningShown {
        backOffs.requestLimitWarningAt(now)?.let { return RequestLimitWarningShown(it.startsAt, it.endsAt) }
        // UC-001 BR-015: A Request Limit warning starts a Back-off that lasts the Request Limit warning pause, an Operator Setting, from the first warning.
        val endsAt = now.plus(Duration.ofHours(settings.current().requestLimitWarningHours.toLong()))
        fetches.startBackOff(NewBackOff(stored.id, null, BackOffCause.RequestLimitWarning, now, endsAt))
        return RequestLimitWarningShown(now, endsAt)
    }

    /** Step 6: the delivered Bank Accounts kept as Offered Bank Accounts, and the selected ones identified. */
    private suspend fun keep(
        provider: RegisteredDataProvider,
        delivered: List<DeliveredBankAccount>,
        toRead: List<Selected>,
        startedAt: Instant,
        waitingUntil: Instant?,
        warning: RequestLimitWarningShown?,
    ): FetchReport.Fetched {
        val stored = provider.stored
        val offeredAt = clock.instant()
        val leftOut = connections.leftOutBankAccounts().filter { it.dataProviderId == stored.id }.map { it.providerReference }.toSet()
        // UC-009 BR-009: The Offered Bank Accounts of a Data Provider are replaced by those of its latest delivery, of the number only the last four digits and the fingerprint.
        val kept = if (stored.needsBankConsent) emptyList() else delivered.map { offeredOf(stored, it, offeredAt, it.providerReference in leftOut) }
        // ADR-001 §4.1 (S-B-42): a Fetch through a Data Provider that needs a Bank Consent replaces no Offered Bank Account; they come with the Bank Consent.
        if (!stored.needsBankConsent) {
            val proposals = proposedMatches(stored, kept, leftOut)
            offered.replaceOffered(stored.id, null, kept.map { it.copy(proposedBankAccountId = proposals[it.providerReference]) })
        }
        val references = delivered.map { it.providerReference }.toSet()
        // UC-001 BR-011: A Bank Account is identified with certainty by the identifier its Data Provider gives it, a file-imported one by the identifier its balance Data Provider gives it.
        val identified = toRead.filter { it.read.providerReference in references }.map { it.bankAccount.name }
        val failedReferences = delivered.filter { it.result is BankAccountResult.Failed }.map { it.providerReference }.toSet()
        val added = connections.bankAccounts().flatMap { bankAccount ->
            listOfNotNull(
                bankAccount.providerReference?.takeIf { bankAccount.dataProviderId == stored.id },
                bankAccount.balanceProviderReference?.takeIf { bankAccount.balanceDataProviderId == stored.id },
            )
        }.toSet()
        return FetchReport.Fetched(
            service = provider.key,
            dataProviderName = stored.name,
            fetchedAt = startedAt,
            offered = delivered.size,
            identified = identified,
            // A18: a delivered Bank Account that matches none the Operator added is kept only as an Offered Bank Account;
            // a Left-Out Bank Account is not counted (UC-013 BR-011).
            notAdded = delivered.count { it.providerReference !in added && it.providerReference !in leftOut },
            waitingUntil = waitingUntil,
            warning = warning,
            // A8: the identified Bank Accounts the Data Provider reported a failure for.
            failed = toRead.filter { it.read.providerReference in failedReferences }.map { it.bankAccount.name },
        )
    }

    /** What [storeDeliveries] found that the Fetch reports beside its Fetch Results (A19, A20, A21). */
    private data class DeliveryOutcomes(
        val notDelivered: List<String>,
        val signInNeeded: List<String>,
        val balancesInOtherCurrency: List<BalanceInOtherCurrency>,
    )

    /**
     * Steps 7-9 and 11 for each selected Bank Account (O-1, one storage operation each): its Fetch Result for the Fetch
     * [fetchId]; for one the Data Provider read, its booked, non-zero Bank Transactions and its Unreadable Transactions
     * (not for one read for its balance only, BR-011), and the Account Balance the Data Provider reported, at the time it
     * says it reported it, or as at [answeredAt] when it gives none (S-T-04), when it is in the Bank Account's own
     * currency (A21); then the Decision Journal entries of what was received (step 9). A Bank Account whose reference two
     * delivered Bank Accounts share is Ambiguous Bank Account (A10), one the answer does not contain Not Delivered (A19),
     * one the Data Provider reported a failure for Failed (A8), one whose Bank's sign-in at the Data Provider is needed
     * Sign-In Needed (A20); each of them keeps its stored data. One the answer lists but did not read (A5) keeps its
     * stored data and gets no Fetch Result. Offered Bank Accounts that are not added store nothing (A18, S-35).
     */
    private suspend fun storeDeliveries(
        fetchId: Long,
        stored: StoredDataProvider,
        delivered: List<DeliveredBankAccount>,
        shared: Set<String>,
        toRead: List<Selected>,
        startedAt: Instant,
        answeredAt: Instant,
        waiting: Boolean,
        notConsented: (StoredBankAccount) -> Boolean = { false },
        /** A13: the Bank Accounts whose transactions the Unattended Access limit held back while their balance was read. */
        accessLimited: Set<Long> = emptySet(),
        /** A13: in a Scheduled Fetch, a refusal of the gate for one Bank Account is the Unattended Access limit (ADR-001 §4.0). */
        gateRefusalIsAccessLimit: Boolean = false,
    ): DeliveryOutcomes {
        val byReference = delivered.associateBy { it.providerReference }
        val notDelivered = mutableListOf<String>()
        val signInNeeded = mutableListOf<String>()
        val otherCurrency = mutableListOf<BalanceInOtherCurrency>()
        toRead.forEach { selected ->
            val bankAccount = selected.bankAccount
            val reference = selected.read.providerReference
            val one = byReference[reference]
            val delivery = when {
                // A10 step 3: two delivered Bank Accounts share the reference, so neither identifies this Bank Account.
                reference in shared -> BankAccountDelivery(fetchId, bankAccount.id, FetchResultOutcome.AmbiguousBankAccount, 0, balance = null)
                // A5 step 2: while the Data Provider asks Slussen to wait, a Bank Account it did not deliver is one the wait
                // affects: its stored data stays unchanged and it is not Not Delivered.
                one == null && waiting -> null
                // A19: the answer contains the selected Bank Account neither as delivered nor as failed or not read.
                one == null -> {
                    notDelivered += bankAccount.name
                    BankAccountDelivery(fetchId, bankAccount.id, FetchResultOutcome.NotDelivered, 0, balance = null)
                }
                else -> when (val result = one.result) {
                    is BankAccountResult.Read -> readDelivery(fetchId, stored, selected, one, result, startedAt, answeredAt, otherCurrency).let {
                        // A13 step 3: its balance is stored, its transactions stay unchanged, and it records Access Limit Reached.
                        if (bankAccount.id in accessLimited) it.copy(outcome = FetchResultOutcome.AccessLimitReached) else it
                    }
                    // A8: a failure for one Bank Account keeps its stored data and records the outcome Failed.
                    is BankAccountResult.Failed -> BankAccountDelivery(fetchId, bankAccount.id, FetchResultOutcome.Failed, 0, balance = null)
                    // A20: the Bank's sign-in at the Data Provider is needed: its stored data stays unchanged and no Back-off starts.
                    BankAccountResult.SignInNeeded -> {
                        signInNeeded += bankAccount.name
                        BankAccountDelivery(fetchId, bankAccount.id, FetchResultOutcome.SignInNeeded, 0, balance = null)
                    }
                    // A9 step 2: a Bank Account of a Bank that refused its Bank Consent keeps its stored data and records Not Consented.
                    is BankAccountResult.NotRead -> when {
                        notConsented(bankAccount) -> BankAccountDelivery(fetchId, bankAccount.id, FetchResultOutcome.NotConsented, 0, balance = null)
                        // A13 step 3: the gate refused its transactions read for the Unattended Access limit; its transactions stay unchanged, and a balance read before it is stored.
                        gateRefusalIsAccessLimit && result.cause == NotReadCause.RefusedByGate -> {
                            val balanceOnly = selected.copy(read = selected.read.copy(read = ReadKind.Balance))
                            val read = BankAccountResult.Read(emptyList(), result.balance, result.balanceReportedAt, result.balanceReportedOn)
                            readDelivery(fetchId, stored, balanceOnly, one, read, startedAt, answeredAt, otherCurrency)
                                .copy(outcome = FetchResultOutcome.AccessLimitReached)
                        }
                        else -> null
                    }
                }
            }
            // UC-001 BR-010: A failure of one Bank Account leaves the others' storage unaffected: each is its own storage operation.
            val storedDelivery = delivery?.let { fetches.storeBankAccountDelivery(it) } ?: return@forEach
            journalReceived(bankAccount, storedDelivery)
        }
        return DeliveryOutcomes(notDelivered, signInNeeded, otherCurrency)
    }

    /** Steps 7-8, A21: what O-1 stores for a Bank Account the Data Provider read. */
    private fun readDelivery(
        fetchId: Long,
        stored: StoredDataProvider,
        selected: Selected,
        one: DeliveredBankAccount,
        result: BankAccountResult.Read,
        startedAt: Instant,
        answeredAt: Instant,
        otherCurrency: MutableList<BalanceInOtherCurrency>,
    ): BankAccountDelivery {
        val bankAccount = selected.bankAccount
        // UC-001 BR-011: A Bank Account whose transactions come from Transaction Files takes only its balance from the Data Provider.
        val transactions = if (selected.read.read == ReadKind.Balance) null else takenIn(stored, bankAccount, result.transactions, answeredAt)
        val reportedIn = one.currency ?: bankAccount.currency
        val balance = result.balance?.let { amount ->
            // A21: a balance reported in another currency than the Bank Account's is not stored, and nothing is converted.
            if (reportedIn != bankAccount.currency) {
                BalanceInOtherCurrency(bankAccount.id, bankAccount.name, stored.name, reportedIn, bankAccount.currency, startedAt).let {
                    otherCurrency += it
                    notices.noteBalanceInOtherCurrency(it)
                }
                null
            } else {
                notices.balanceStored(bankAccount.id)
                // Step 8 (S-T-04): reported at the time the Data Provider gives, or the time the answer arrived.
                // UC-008 BR-004: An Account Balance the Data Provider gives only a date for holds for that whole date, so its age counts from the end of it, or from the answer when that came first.
                val reportedOn = result.balanceReportedOn.takeIf { result.balanceReportedAt == null }
                val reportedAt = result.balanceReportedAt ?: reportedOn?.let { minOf(answeredAt, endOf(it)) } ?: answeredAt
                NewAccountBalance(amount, bankAccount.currency, reportedAt, reportedOn)
            }
        }
        return BankAccountDelivery(
            fetchId = fetchId,
            bankAccountId = bankAccount.id,
            outcome = FetchResultOutcome.Fetched,
            transactionCount = transactions?.interpretable?.size ?: 0,
            // UC-001 BR-011: The Account Balance of a file-imported Bank Account is the one its balance Data Provider reports, stored like any other.
            balance = balance,
            transactions = transactions,
        )
    }

    /**
     * Step 7, A17: the delivered transactions Slussen takes in, in the order delivered: the booked ones with an amount
     * other than zero, and those it cannot interpret unless they are known to be pending.
     */
    private fun takenIn(
        stored: StoredDataProvider,
        bankAccount: StoredBankAccount,
        delivered: List<ProviderTransaction>,
        answeredAt: Instant,
    ): DeliveredTransactions {
        val currency = bankAccount.currency
        val (interpretable, otherCurrency) = delivered.filterIsInstance<ProviderTransaction.Interpretable>()
            // UC-001 BR-002: Only booked transactions are taken in; a pending one is left out until a later Fetch delivers it as booked.
            .filter { it.booked }
            // UC-001 BR-003: A transaction with an amount of zero is left out.
            .filter { it.amount.thousandths != 0L }
            .partition { it.currency == currency }
        val unreadable = delivered.filterIsInstance<ProviderTransaction.Uninterpretable>()
            // UC-001 BR-002: an item the Data Provider reports as pending is left out, also when it cannot be interpreted.
            .filter { it.booked != false }
            .map { NewUnreadableTransaction(it.bookedDate, it.amount, it.currency, it.payee, it.memo, reasonOf(it.reason)) }
        // UC-001 BR-016: A transaction in another currency than its Bank Account's is kept for review, never converted (S-T-16, A17).
        val inOtherCurrency = otherCurrency.map {
            NewUnreadableTransaction(it.bookedDate, it.amount, it.currency, it.payee, it.memo, UnreadableTransactionReason.OtherCurrency)
        }
        return DeliveredTransactions(
            stored.sourceKey,
            // UC-003 BR-002: the Bank Account's identifier key enters every Import Identifier; it never changes once stored.
            bankAccount.importIdentifierKey,
            answeredAt,
            interpretable.map { DeliveredTransaction(it.stableReference, it.bookedDate, it.amount, it.currency, it.payee, it.memo) },
            unreadable + inOtherCurrency,
        )
    }

    private fun reasonOf(reason: UnreadableReason): UnreadableTransactionReason = when (reason) {
        UnreadableReason.MissingDate -> UnreadableTransactionReason.MissingDate
        UnreadableReason.UnreadableDate -> UnreadableTransactionReason.UnreadableDate
        UnreadableReason.MissingAmount -> UnreadableTransactionReason.MissingAmount
        UnreadableReason.UnreadableAmount -> UnreadableTransactionReason.UnreadableAmount
        UnreadableReason.MissingCurrency -> UnreadableTransactionReason.MissingCurrency
        UnreadableReason.UnreadableStructure -> UnreadableTransactionReason.UnreadableStructure
    }

    // UC-011 BR-001: Every Bank Transaction received for the first time or with changed content is recorded, naming its Bank Account and its Import Identifier.
    /**
     * Step 9: one Decision Journal entry per Bank Transaction [delivered] stored as received for the first time or with
     * changed content, and one per Import Identifier collision (ADR-008 §5). The details hold Slussen's own words, the
     * date and the amount, never a text the Data Provider delivered (NFR-012).
     */
    private suspend fun journalReceived(bankAccount: StoredBankAccount, delivered: DeliveryStored) {
        delivered.received.forEach { received ->
            val (kind, what) = when (received.reception) {
                Reception.FirstTime -> JournalEventKind.TransactionSeen to "Bank Transaction received for the first time"
                Reception.ChangedContent -> JournalEventKind.TransactionChanged to
                    "Bank Transaction received with changed content (${received.changed.joinToString(", ") { fieldName(it) }})"
            }
            val details = "$what: booked ${received.bookedDate}, ${amountText(received.amount)} ${received.currency.code}"
            journal.record(kind, details, received.importIdentifier, bankAccount.name)
        }
        delivered.collisions.forEach { importIdentifier ->
            journal.record(
                JournalEventKind.StatusChanged,
                "Delivered transaction kept as an Unreadable Transaction with the status Needs Review: Import Identifier collision",
                importIdentifier,
                bankAccount.name,
            )
        }
    }

    private fun fieldName(field: TransactionField): String = when (field) {
        TransactionField.BookedDate -> "booked date"
        TransactionField.Amount -> "amount"
        TransactionField.Currency -> "currency"
        TransactionField.Payee -> "payee"
        TransactionField.Memo -> "memo"
    }

    /** An amount as signed units with three decimals, the entity model's precision `12,3`: -64.180. */
    private fun amountText(amount: Amount): String {
        val thousandths = amount.thousandths
        val units = Math.abs(thousandths) / THOUSANDTHS
        val rest = (Math.abs(thousandths) % THOUSANDTHS).toString().padStart(3, '0')
        return "${if (thousandths < 0) "-" else ""}$units.$rest"
    }

    private suspend fun offeredOf(
        stored: StoredDataProvider,
        delivered: DeliveredBankAccount,
        offeredAt: Instant,
        leftOut: Boolean,
    ): NewOfferedBankAccount {
        val bankName = delivered.bankReference?.trim()?.take(BANK_NAME_MAX_LENGTH)?.takeIf { it.isNotEmpty() }
        return NewOfferedBankAccount(
            bankId = bankName?.let { connections.bankNamed(it).id },
            providerReference = delivered.providerReference,
            bankAccountFingerprint = delivered.number?.let { BankAccountFingerprint.of(stored.sourceKey, delivered.bankReference, it) },
            name = delivered.name?.take(NAME_MAX_LENGTH),
            bankAccountKind = delivered.kind?.take(KIND_MAX_LENGTH),
            currency = delivered.currency,
            // UC-013 BR-011: A Left-Out Bank Account is never read: no balance of it is stored, though it stays in the delivered list.
            balance = if (leftOut) null else balanceOf(delivered.result),
            lastFourDigits = delivered.number?.let { BankAccountFingerprint.lastFourDigits(it) },
            proposedBankAccountId = null,
            offeredAt = offeredAt,
        )
    }

    /** UC-013 A6, UC-009 steps 2-4: the likely matches of [kept], one delivery of the Data Provider [stored] ([proposedMatchesOf]). */
    private suspend fun proposedMatches(stored: StoredDataProvider, kept: List<NewOfferedBankAccount>, leftOut: Set<String>): Map<String, Long> =
        proposedMatchesOf(connections.bankAccounts().filter { it.dataProviderId == stored.id }, kept, leftOut)

    /**
     * The balance of an Offered Bank Account: from a Bank Account read, or the one the Data Provider gave with the list
     * for a Bank Account the request did not ask to read (S-35, ADR-001 §4.1), so the Offered Bank Accounts not yet
     * added keep their balance after another one was added (UC-013 step 5). Only an added Bank Account that was read
     * stores it as its Account Balance (step 8, [storeDeliveries]).
     */
    private fun balanceOf(result: BankAccountResult): Amount? = when (result) {
        is BankAccountResult.Read -> result.balance
        is BankAccountResult.NotRead -> result.balance.takeIf { result.cause == NotReadCause.NotSelected }
        is BankAccountResult.Failed -> null
        // A20: a Bank Account whose Bank's sign-in at the Data Provider is needed carries no balance.
        BankAccountResult.SignInNeeded -> null
    }

    /** UC-014 BR-005: refused in this process, or in the last Fetch after the credentials were last accepted. */
    private suspend fun refusedCredentials(provider: RegisteredDataProvider): Boolean {
        val status = credentials.status(provider.key)
        if (status == CredentialStatus.Refused) return true
        val acceptedAt = (status as? CredentialStatus.Accepted)?.acceptedAt ?: return false
        val last = fetches.fetchesOf(provider.stored.id).firstOrNull() ?: return false
        return last.outcome == FetchOutcome.CredentialsRefused && acceptedAt.isBefore(last.startedAt)
    }

    // UC-001 BR-013: Every Fetch of a Scheduled Fetch is recorded as started by the Fetch Schedule.
    /** Step 11, A12 step 2: the Fetch with its time, who started it and its outcome; only the most recent are kept (`FETCH`). */
    private suspend fun record(stored: StoredDataProvider, startedAt: Instant, outcome: FetchOutcome, startedBy: StartedBy): Long =
        fetches.recordFetch(NewFetch(stored.id, startedAt, startedBy, outcome), settings.current().fetchHistorySize)

    private companion object {
        /** `OFFERED_BANK_ACCOUNT.name` holds at most 100 characters (entity model). */
        const val NAME_MAX_LENGTH = 100

        /** `OFFERED_BANK_ACCOUNT.bank_account_kind` holds at most 50 characters (entity model). */
        const val KIND_MAX_LENGTH = 50

        /** `BANK.name` holds at most 100 characters (entity model). */
        const val BANK_NAME_MAX_LENGTH = 100

        /** Thousandths in one currency unit (ADR-001 §4 `Amount`). */
        const val THOUSANDTHS = 1000L
    }
}

/** S-B-139: the end of [date] in UTC, since a Data Provider that gives only a date names no time zone. */
private fun endOf(date: LocalDate): Instant = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()

/**
 * UC-001 step 3: the Bank Accounts of [all] that a Fetch of the Data Provider [dataProviderId] selects, each with what to
 * read of it: those that have an Account Mapping, are not Retired Accounts and have a reference at the Data Provider.
 * The Fetch and the recent Fetches (UC-008 A5) use this one rule.
 */
internal fun selectedBankAccounts(all: List<StoredBankAccount>, dataProviderId: Long): List<Pair<StoredBankAccount, BankAccountToRead>> =
    all.filter { it.mapping != null && !it.retired }
        .mapNotNull { bankAccount ->
            val ownReference = bankAccount.providerReference
            val balanceReference = bankAccount.balanceProviderReference
            when {
                // Step 4: the transactions and the balance of each Bank Account the Operator added for the Data Provider.
                bankAccount.dataProviderId == dataProviderId && ownReference != null ->
                    bankAccount to BankAccountToRead(ownReference, ReadKind.TransactionsAndBalance)
                // UC-001 BR-011: A Bank Account whose transactions come from Transaction Files is read for its balance only, from the Data Provider the Operator chose for it.
                bankAccount.balanceDataProviderId == dataProviderId && balanceReference != null ->
                    bankAccount to BankAccountToRead(balanceReference, ReadKind.Balance)
                else -> null
            }
        }
