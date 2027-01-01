package slussen.core.comparison

import kotlinx.coroutines.CancellationException
import slussen.core.credential.CredentialStatus
import slussen.core.credential.ServiceCredentials
import slussen.core.journal.DecisionJournal
import slussen.core.operation.OperationCoordinator
import slussen.core.operation.OperationKind
import slussen.core.operation.OperationPermit
import slussen.core.operation.OperationResult
import slussen.core.plugin.RegisteredPlugins
import slussen.core.port.BudgetAppCopyStore
import slussen.core.port.BudgetReadToStore
import slussen.core.port.ChangeSetApplied
import slussen.core.port.ComparisonData
import slussen.core.port.ComparisonStore
import slussen.core.port.ConnectionStore
import slussen.core.port.DroppedTransferDecision
import slussen.core.port.FirstUploadMatchingStore
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.JournalEventKind
import slussen.core.port.SentRecordSettled
import java.time.Instant
import slussen.core.port.OperatorSettingsStore
import slussen.core.port.ServiceKey
import slussen.core.port.StartedBy
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StatusChange
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBudget
import slussen.core.transfer.TransferJournal
import slussen.pluginapi.budgetapp.BudgetRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.request.RequestContext
import java.time.Clock
import java.time.LocalDate

/**
 * Compare With the Budget App (UC-003), `:core` `comparison` (ADR-001 §7), as far as the transactions plan's Phases 7a
 * and 7b build it: the read of every Budget a Bank Account is mapped to, stored with its cursor (step 1, O-4, BR-016,
 * BR-020), the Transaction Statuses concluded from that stored copy alone (steps 2-3, O-5, BR-001), the Transfers
 * detected among them and stored with those statuses (step 4, UC-005, `slussen.core.transfer`), the Eligible
 * Transactions (step 5, BR-014), the Decision Journal (step 6), A1 and A2. It runs on its own when the Operator reads
 * the Budget App again, and within a Fetch (UC-001 step 10), always through the operation coordinator (ADR-007 §1); it
 * reads the Budget App only (BR-015). A Comparison left between O-4 and O-5 is concluded from the stored data alone at
 * the next start and whenever its marker is found (ADR-007 §3a, §8); the same conclusions follow a change that the
 * specification follows with statuses given again, through [statusesAgainAfter], the one operation for it (UC-009
 * BR-015, UC-005 BR-016, UC-010 step 5). The Review Decisions are followed in the order of
 * BR-001 (BR-009, BR-010), and a Transfer the Operator decided on is kept, joined or dropped as UC-005 BR-005 and BR-015
 * say. The Sent Records are read in step 1 (the Budgets a send names) and in the order of BR-001 (BR-004, BR-017, BR-021),
 * and while a First Upload Matching is open every listed Budget is read and `compared_at` recorded (BR-019).
 */
class Comparison(
    private val plugins: RegisteredPlugins,
    private val credentials: ServiceCredentials,
    private val connections: ConnectionStore,
    private val copies: BudgetAppCopyStore,
    private val comparisons: ComparisonStore,
    private val coordinator: OperationCoordinator,
    private val settings: OperatorSettingsStore,
    private val journal: DecisionJournal,
    private val clock: Clock,
    /** A1 step 2: the read of each Budget that failed since its last successful read, for the screens. */
    private val notices: ComparisonNotices = ComparisonNotices(),
    /** UC-003 step 1, BR-019: whether a First Upload Matching is open, so that every Budget the Budget App lists is read; none without it. */
    private val firstUploadMatching: FirstUploadMatchingStore? = null,
) {
    private val reading = kotlinx.coroutines.flow.MutableStateFlow<List<BudgetProgress>>(emptyList())

    /** UC-008 A9 step 1 (`first-upload-matching.html#comparing`): each Budget the running Comparison reads, as it is read; empty while none runs. */
    val progress: kotlinx.coroutines.flow.StateFlow<List<BudgetProgress>> = reading

    /**
     * Trigger: the Operator asks Slussen to read the Budget App again; no Bank is contacted (BR-015). [onProgress] hears
     * each Budget as it is read (UC-008 A9 step 1), as [progress] shows it.
     */
    suspend fun readAgain(onProgress: (List<BudgetProgress>) -> Unit = {}): ComparisonStart =
        // UC-006 BR-005: While an Upload Plan awaits confirmation or an Upload is written, the Budget App is not read again.
        when (
            val result = coordinator.run(OperationKind.Comparison, StartedBy.Operator) { permit ->
                // ADR-007 §1: the screens show that the Budget App is read; within a Fetch they show the Fetch.
                permit.workingOn(plugins.budgetApp.profile.name)
                compare(permit, onProgress)
            }
        ) {
            is OperationResult.Ran -> ComparisonStart.Ran(result.value)
            is OperationResult.Refused -> ComparisonStart.Unavailable(result.reason)
        }

    /**
     * ADR-007 §3a, §8: when a Comparison's read is stored and its conclusions are not, concludes it from the stored data
     * alone, without a request, for every Budget read so far. Returns whether one was pending.
     */
    suspend fun recomputePending(): Boolean {
        if (!comparisons.comparisonPending()) return false
        val result = coordinator.run(OperationKind.Comparison, StartedBy.Operator) { concludeFromStoredData() }
        return result is OperationResult.Ran
    }

    // UC-009 BR-015: After a change Slussen gives the stored Bank Transactions their Transaction Status again and detects the Transfers again by the rules of the Comparison, from what it has stored; it reads no Budget App and contacts no Bank or Data Provider, and when it stops between the change and the statuses no Upload Plan is prepared before they are given.
    /**
     * The one operation that follows a change with statuses given again and Transfers detected again from stored data
     * (UC-009 BR-015, UC-010 step 5, UC-005 BR-016; ADR-007 §3a): on the coordinator's lane, admitted as [kind] (§2),
     * it runs [change], whose storage operation (O-13) sets the Comparison marker in its own transaction when it stores
     * something the statuses depend on, and then, when the marker is set, concludes with the Comparison's own rules from
     * the stored copy alone and commits with O-5, which clears it. No Budget is read and the time of each read stays. A
     * change that stores nothing leaves no marker and is followed by nothing; a marker an earlier stop left is concluded
     * too, as §3a asks whenever it is found. When the conclusions cannot be stored now, the marker stays, which keeps
     * every Upload Plan from being prepared (§3) until the next start concludes ([recomputePending]) or a Comparison does.
     * [change] answers a storage that fails itself; what it throws ends the operation.
     */
    suspend fun <T> statusesAgainAfter(kind: OperationKind, change: suspend () -> T): OperationResult<StatusesAgain<T>> =
        coordinator.run(kind, StartedBy.Operator) {
            val changed = change()
            StatusesAgain(changed, statusesGiven = concludedWhenPending())
        }

    /**
     * Concludes from stored data when the Comparison marker is set, and answers whether none is pending after it: the
     * marker itself says so, also when only what follows the conclusions failed.
     */
    private suspend fun concludedWhenPending(): Boolean {
        try {
            if (comparisons.comparisonPending()) concludeFromStoredData()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // The marker, read below, says whether the conclusions were stored.
        }
        return try {
            !comparisons.comparisonPending()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            false
        }
    }

    /** Steps 1-6 within the operation that holds [permit]: on its own, or as step 10 of a Fetch (UC-001). */
    internal suspend fun compare(permit: OperationPermit, onProgress: (List<BudgetProgress>) -> Unit = {}): ComparisonReport {
        val bankAccounts = connections.bankAccounts()
        val stored = connections.budgets()
        // Step 1: every served Budget that a Bank Account is mapped to, and every Budget a send names that no read after it confirmed (BR-004, BR-017).
        val mapped = stored.filter { budget -> budget.served && bankAccounts.any { it.mappedInto(budget) } }.map { it.id }.toSet()
        val namedBySends = SentRecords.budgetsToRead(stored, comparisons.sentRecords())
        val firstUploadMatchingOpen = firstUploadMatching?.openChecks()?.isNotEmpty() == true
        // UC-003 BR-019: While a First Upload Matching is open, every Budget the Budget App lists is read, also with no Bank Account mapped, so that it can be confirmed (UC-008 A9).
        if (mapped.isEmpty() && namedBySends.isEmpty() && !firstUploadMatchingOpen) return ComparisonReport.NothingToCompare
        // UC-014 BR-005: Without entered credentials the Budget App is not contacted; credentials missing is shown.
        val credential = credentials.stored(ServiceKey.budgetApp) ?: return ComparisonReport.CredentialsMissing
        // UC-014 BR-005: A Budget App that refused Slussen's credentials is not contacted until new ones are accepted.
        if (credentials.status(ServiceKey.budgetApp) == CredentialStatus.Refused) return ComparisonReport.CredentialsRefused
        val pendingBefore = comparisons.comparisonPending()
        val context = credentials.context(ServiceKey.budgetApp, permit, credential)
        val reader = plugins.budgetApp.reader
        val listed = when (val read = reader.readBudgets(context)) {
            is ReadResult.Answered -> read.value
            ReadResult.CredentialsRefused -> return refused(read = emptySet(), pendingBefore)
            // A1: the Budget App does not answer, is unavailable or the read is not sent: no Budget can be read.
            is ReadResult.TransientFailure ->
                return noted(ComparisonReport.Compared(stored.filter { it.served && it.id in mapped + namedBySends }.map { notRead(it, read.kind) }, statusesChanged = 0))
            is ReadResult.StoppedByGate -> return noted(ComparisonReport.Compared(stored.filter { it.served && it.id in mapped + namedBySends }.map { notRead(it, null) }, statusesChanged = 0))
        }
        // UC-008 BR-006: A Budget Account the Budget App's latest list of its Budget no longer holds is noted for this process (G-45), for UC-004 A13.
        val listedReferences = listed.map { it.reference }.toSet()
        stored.forEach { budget ->
            val listedBudget = listed.firstOrNull { it.reference == budget.budgetAppReference }
            // UC-008 BR-006: A Budget the Budget App no longer lists counts with every Budget Account of it as not listed (S-B-88).
            notices.noteBudgetListed(budget.id, listedBudget != null)
            val listedAccounts = listedBudget?.budgetAccounts?.map { it.reference }?.toSet().orEmpty()
            val (present, missing) = budget.budgetAccounts.partition { it.budgetAppReference in listedAccounts }
            notices.noteListed(present.map { it.id }.toSet(), missing.map { it.id }.toSet())
        }
        // UC-003 BR-019: While a First Upload Matching is open, every Budget the Budget App lists is read; one Slussen holds no record of is stored as one it does not serve, and so is every Budget Account a listed Budget lists that Slussen holds no record of (S-B-88).
        val named = if (firstUploadMatchingOpen) {
            connections.keepListedBudgets(listed.map { it.toServe() }, clock.instant())
            connections.budgets().filter { it.id in mapped || it.id in namedBySends || it.budgetAppReference in listedReferences }
        } else {
            stored.filter { it.id in mapped || it.id in namedBySends }
        }
        // UC-003 BR-017: A Budget the Budget App no longer lists is not read until it lists it again; its statuses are kept (A1).
        val (budgets, notListed) = named.partition { it.budgetAppReference in listedReferences }
        val outcomes: MutableList<BudgetReadOutcome> = notListed.map { notRead(it, null) }.toMutableList()
        // A9 of UC-008: each Budget is shown as it is read (`first-upload-matching.html#comparing`).
        reading.value = budgets.map { BudgetProgress(it.name, BudgetProgress.State.Waiting) }
        fun progressed(index: Int, state: BudgetProgress.State) {
            reading.value = reading.value.mapIndexed { i, budget -> if (i == index) budget.copy(state = state) else budget }
            onProgress(reading.value)
        }
        try {
            for ((index, budget) in budgets.withIndex()) {
                progressed(index, BudgetProgress.State.Reading)
                val outcome = readOne(budget, listed, context)
                if (outcome == null) return refused(outcomes.filterIsInstance<BudgetReadOutcome.Read>().map { it.budgetId }.toSet(), pendingBefore)
                progressed(index, if (outcome is BudgetReadOutcome.Read) BudgetProgress.State.Read else BudgetProgress.State.NotRead)
                outcomes += outcome
            }
        } finally {
            reading.value = emptyList()
            onProgress(emptyList())
        }
        val read = outcomes.filterIsInstance<BudgetReadOutcome.Read>().map { it.budgetId }.toSet()
        // UC-003 BR-019: A Comparison that read every Budget the Budget App lists records that it ran; one in which a Budget could not be read records nothing.
        val everyListedRead = firstUploadMatchingOpen && listed.all { listedBudget -> budgets.any { it.budgetAppReference == listedBudget.reference && it.id in read } }
        val comparedAt = if (everyListedRead) clock.instant() else null
        val changed = if (read.isEmpty() && !pendingBefore) 0 else concludeWith(read, pendingBefore, comparedAt).size
        // The screens show the Budgets Slussen serves; one read only for a send or for First Upload Matching is not among them.
        val served = named.filter { it.served }.map { it.id }.toSet()
        return noted(
            ComparisonReport.Compared(
                outcomes.filter { it.budgetId in served },
                changed,
                everyListedRead = everyListedRead,
                notServedNotRead = outcomes.filter { it.budgetId !in served && it is BudgetReadOutcome.NotRead }.map { it.budgetName },
            ),
        )
    }


    /**
     * UC-006 step 2, ADR-007 §3 (S-B-61): within the preparation's own operation, which holds [permit], the read of the
     * plan's one Budget and its Comparison: UC-003 steps 1 to 6 for [budget] only, O-4 and then O-5, which records nothing
     * for First Upload Matching (`compared_at` stays empty, UC-003 BR-019). A Comparison left pending is concluded with it
     * (ADR-007 §3a). The Budget App's list of Budgets is read first, so that the Budget Accounts it lacks are known to the
     * process (G-45). Answers how the read went: anything but [OneBudgetRead.Read] is UC-006 A15.
     */
    internal suspend fun compareBudget(permit: OperationPermit, budget: StoredBudget): OneBudgetRead {
        // UC-014 BR-005: Without entered credentials the Budget App is not contacted; credentials missing is shown.
        val credential = credentials.stored(ServiceKey.budgetApp) ?: return OneBudgetRead.CredentialsMissing
        if (credentials.status(ServiceKey.budgetApp) == CredentialStatus.Refused) return OneBudgetRead.CredentialsRefused
        val pendingBefore = comparisons.comparisonPending()
        val context = credentials.context(ServiceKey.budgetApp, permit, credential)
        val listed = when (val read = plugins.budgetApp.reader.readBudgets(context)) {
            is ReadResult.Answered -> read.value
            ReadResult.CredentialsRefused -> {
                refused(read = emptySet(), pendingBefore)
                return OneBudgetRead.CredentialsRefused
            }
            is ReadResult.TransientFailure -> return OneBudgetRead.NotRead(noted(notRead(budget, read.kind)))
            is ReadResult.StoppedByGate -> return OneBudgetRead.NotRead(noted(notRead(budget, null)))
        }
        // UC-008 BR-006: A Budget Account the Budget App's latest list of its Budget no longer holds is noted for this process (G-45).
        connections.budgets().forEach { stored ->
            val listedBudget = listed.firstOrNull { it.reference == stored.budgetAppReference }
            notices.noteBudgetListed(stored.id, listedBudget != null)
            val listedAccounts = listedBudget?.budgetAccounts?.map { it.reference }?.toSet().orEmpty()
            val (present, missing) = stored.budgetAccounts.partition { it.budgetAppReference in listedAccounts }
            notices.noteListed(present.map { it.id }.toSet(), missing.map { it.id }.toSet())
        }
        // UC-003 BR-017: A Budget the Budget App no longer lists is not read until it lists it again.
        if (listed.none { it.reference == budget.budgetAppReference }) return OneBudgetRead.NotRead(noted(notRead(budget, null)))
        val outcome = readOne(budget, listed, context)
        if (outcome == null) {
            refused(read = emptySet(), pendingBefore)
            return OneBudgetRead.CredentialsRefused
        }
        noted(outcome)
        if (outcome !is BudgetReadOutcome.Read) return OneBudgetRead.NotRead(outcome as BudgetReadOutcome.NotRead)
        // UC-003 BR-019: this read is not one of every listed Budget, so it records nothing for First Upload Matching.
        concludeWith(setOf(budget.id), pendingBefore, comparedAt = null)
        return OneBudgetRead.Read(outcome)
    }

    /**
     * ADR-007 §6 step 4, on the lane of a confirmation: the changes of [budget] since the cursor [since] the plan captured.
     * An answer that holds no changed transaction is [UnchangedCheck.Unchanged], also when its cursor moved, and nothing of
     * it is stored; one that holds a changed transaction is [UnchangedCheck.Changed] with the answer, which
     * [storeChangedAndConclude] stores once the plan is Changed Before Writing. A read that fails is UC-006 A6.
     */
    internal suspend fun unchangedSince(permit: OperationPermit, budget: StoredBudget, since: ChangeCursor?): UnchangedCheck {
        // UC-014 BR-005: Without entered credentials, or after the Budget App refused them, the Budget App is not contacted.
        val credential = credentials.stored(ServiceKey.budgetApp) ?: return UnchangedCheck.CredentialsMissing
        if (credentials.status(ServiceKey.budgetApp) == CredentialStatus.Refused) return UnchangedCheck.CredentialsRefused
        // Assumed (conservative): a plan that captured no cursor cannot be checked; it counts as changed and nothing is stored.
        if (since == null) return UnchangedCheck.Changed(null)
        val context = credentials.context(ServiceKey.budgetApp, permit, credential)
        val from = ComparisonRules.readFrom(settings.current(), plugins.budgetApp.profile.matchingDateWindowDays, today())
        return when (val read = plugins.budgetApp.reader.readChanges(budget.budgetAppReference, since, from, context)) {
            // UC-006 BR-004: An answer with no changed transaction leaves the Budget App unchanged; one changed transaction in any of its Budget Accounts is a change.
            is ReadResult.Answered -> if (read.value.transactions.isEmpty()) UnchangedCheck.Unchanged else UnchangedCheck.Changed(read.value)
            ReadResult.CredentialsRefused -> {
                credentials.markRefused(ServiceKey.budgetApp)
                UnchangedCheck.CredentialsRefused
            }
            is ReadResult.TransientFailure -> UnchangedCheck.NotRead(noted(notRead(budget, read.kind)).kind)
            is ReadResult.StoppedByGate -> UnchangedCheck.NotRead(null)
        }
    }

    /**
     * ADR-007 §6 step 4, after the plan became Changed Before Writing: the answer [changes], read from [since], stored with
     * its cursor (O-4, which marks the Comparison pending) and the Comparison of [budget] concluded (O-5), so that the
     * statuses the Operator returns to are current (UC-006 A5). Records nothing for First Upload Matching.
     */
    internal suspend fun storeChangedAndConclude(budget: StoredBudget, since: ChangeCursor, changes: ChangeSet) {
        val pendingBefore = comparisons.comparisonPending()
        val readAt = clock.instant()
        when (copies.applyChangeSet(BudgetReadToStore(budget.id, since, changes.transactions, changes.next, emptyMap(), readAt, null))) {
            is ChangeSetApplied.Stored -> notices.noteRead(budget.id)
            ChangeSetApplied.CursorMoved -> Unit
        }
        concludeWith(setOf(budget.id), pendingBefore, comparedAt = null)
    }

    /** A1 step 2 for one Budget's read, as [noted] notes a whole Comparison's. */
    private fun <T : BudgetReadOutcome> noted(outcome: T): T {
        when (outcome) {
            is BudgetReadOutcome.Read -> notices.noteRead(outcome.budgetId)
            is BudgetReadOutcome.NotRead -> notices.noteFailed(outcome.budgetId, BudgetReadFailure(clock.instant(), outcome.kind))
        }
        return outcome
    }

    /**
     * ADR-007 §3a, within the operation that holds the lane: concludes a Comparison left pending from the stored data
     * alone, and answers whether none is pending now. What a preparation and the plan that replaces an open one run.
     */
    internal suspend fun noComparisonPending(): Boolean = concludedWhenPending()

    /** The stored data of [budgetIds] as O-5 reads it, read only, for the counts of UC-008 BR-003 (`Uploads.unknownSendCounts`). */
    internal suspend fun storedDataOf(budgetIds: Set<Long>): ComparisonData = comparisons.comparisonDataOf(budgetIds)

    private fun BudgetRead.toServe() = BudgetToServe(reference, name, currency, budgetAccounts.map { BudgetAccountToStore(it.reference, it.name, it.balance) })

    /**
     * A1 step 2: notes, for the screens, the read of each Budget that failed with its time, and forgets it once a read of
     * that Budget succeeds.
     */
    private fun noted(report: ComparisonReport.Compared): ComparisonReport.Compared {
        val at = clock.instant()
        report.budgets.forEach { outcome ->
            when (outcome) {
                is BudgetReadOutcome.Read -> notices.noteRead(outcome.budgetId)
                is BudgetReadOutcome.NotRead -> notices.noteFailed(outcome.budgetId, BudgetReadFailure(at, outcome.kind))
            }
        }
        return report
    }

    /**
     * Step 1 for one Budget: its changes since the stored cursor, or from the first day of the read period (BR-016),
     * stored with the balances of its Budget Accounts and the next cursor (O-4, BR-020). Null when the Budget App refused
     * Slussen's credentials (A2).
     */
    private suspend fun readOne(budget: StoredBudget, listed: List<BudgetRead>, context: RequestContext): BudgetReadOutcome? {
        val since = copies.changeCursorOf(budget.id)
        // UC-003 BR-016: The first read of a Budget covers the read period; every later read takes all changes since the previous one.
        val current = settings.current()
        val from = ComparisonRules.readFrom(current, plugins.budgetApp.profile.matchingDateWindowDays, today())
        val periodOwed = since != null && copies.periodReadOwed(budget.id)
        return when (val read = readChanges(budget, since, from, periodOwed, context)) {
            is ReadResult.Answered -> {
                val balances = listed.firstOrNull { it.reference == budget.budgetAppReference }
                    ?.budgetAccounts?.associate { it.reference to it.balance }
                    .orEmpty()
                val readAt = clock.instant()
                // UC-003 BR-004: A complete first read (no cursor) takes a transaction of the copy within the read period that it no longer returns as deleted (O-4).
                val firstReadFrom = from.takeIf { since == null }
                // UC-003 BR-016: A read that covered the read period stores how far back it reached, so that a start under a longer read period owes the read again.
                val readPeriodDays = ComparisonRules.readBackDays(current, plugins.budgetApp.profile.matchingDateWindowDays).takeIf { since == null || periodOwed }
                // UC-003 BR-020: The copy and the point up to which the Budget App was read are stored together.
                when (copies.applyChangeSet(BudgetReadToStore(budget.id, since, read.value.transactions, read.value.next, balances, readAt, firstReadFrom, readPeriodDays))) {
                    is ChangeSetApplied.Stored -> BudgetReadOutcome.Read(budget.id, budget.name, readAt)
                    ChangeSetApplied.CursorMoved -> notRead(budget, null)
                }
            }
            ReadResult.CredentialsRefused -> null
            // A1: this Budget cannot be read; its statuses and stored copy are kept, and the other Budgets are read.
            is ReadResult.TransientFailure -> notRead(budget, read.kind)
            is ReadResult.StoppedByGate -> notRead(budget, null)
        }
    }

    /**
     * The changes of [budget] since [since], or from [from] on for its first read (BR-016). When [periodOwed], the read
     * period is read first and the changes since [since] after it, and the two are stored as one read with the later
     * cursor (S-T-18): a read of the period brings the earlier transactions of a Budget Account the Budget gained, and only
     * the changes since the cursor bring what was deleted or merged since the previous read. A failure of either is the
     * failure of the read, and nothing of it is stored.
     */
    private suspend fun readChanges(
        budget: StoredBudget,
        since: ChangeCursor?,
        from: LocalDate,
        periodOwed: Boolean,
        context: RequestContext,
    ): ReadResult<ChangeSet> {
        val reader = plugins.budgetApp.reader
        if (!periodOwed) return reader.readChanges(budget.budgetAppReference, since, from, context)
        val period = reader.readChanges(budget.budgetAppReference, null, from, context)
        if (period !is ReadResult.Answered) return period
        return when (val changes = reader.readChanges(budget.budgetAppReference, since, from, context)) {
            // The changes since the cursor are the later answer: where both report a transaction, theirs is kept.
            is ReadResult.Answered -> ReadResult.Answered(
                ChangeSet(
                    (period.value.transactions + changes.value.transactions).associateBy { it.reference }.values.toList(),
                    changes.value.next,
                ),
            )
            else -> changes
        }
    }

    /**
     * A2: the Budget App refused Slussen's credentials. It is not contacted again until new ones are accepted (UC-014
     * BR-005); the Budgets already stored in this Comparison are concluded, so that no read is left pending.
     */
    private suspend fun refused(read: Set<Long>, pendingBefore: Boolean): ComparisonReport {
        credentials.markRefused(ServiceKey.budgetApp)
        if (read.isNotEmpty() || pendingBefore) concludeWith(read, pendingBefore)
        return ComparisonReport.CredentialsRefused
    }

    /**
     * O-5 for the Budgets [read] now, and for every Budget read before when a Comparison was left pending (ADR-007 §3a);
     * [comparedAt] is given only by a Comparison that read every Budget the Budget App lists (UC-003 BR-019).
     */
    private suspend fun concludeWith(read: Set<Long>, pendingBefore: Boolean, comparedAt: Instant? = null): List<StatusChange> {
        val budgetIds = if (pendingBefore) read + connections.budgets().filter { it.lastReadAt != null }.map { it.id } else read
        return conclude(budgetIds, comparedAt)
    }

    /**
     * ADR-007 §3a: within the operation that holds the lane, the conclusions from the stored data alone for every Budget
     * read so far, without a request and with the time of each read unchanged: what [statusesAgainAfter] and
     * [recomputePending] run. A Bank Account mapped into a Budget not read yet is not compared yet (UC-003 A1). It
     * clears the Comparison-pending marker.
     */
    private suspend fun concludeFromStoredData(): List<StatusChange> =
        conclude(connections.budgets().filter { it.lastReadAt != null }.map { it.id }.toSet())

    /**
     * Steps 2-4 and 6 (O-5): the Transaction Statuses and the Transfers from the stored data alone, and the Decision
     * Journal of each changed status, also that of a Transfer Leg (UC-011 BR-001), and of each Transfer Decision the
     * conclusions dropped (UC-005 BR-015). Every conclusion of a Comparison, of [recomputePending] and of
     * [statusesAgainAfter] runs here, so this is the one place that leaves a Budget that owes a read of its read period
     * as it is (BR-016, ADR-007 §3a): the marker is still cleared, and the read of that Budget, which clears what it owes
     * in O-4 before this runs, gives it its statuses.
     */
    private suspend fun conclude(budgetIds: Set<Long>, comparedAt: Instant? = null): List<StatusChange> {
        val windows = ComparisonWindows.of(settings.current(), plugins.budgetApp.profile.matchingDateWindowDays, today(), plugins.cashPositionMoves)
        // The other writes of statuses from stored data, the Review Decisions and Transfer Decisions, are refused on such a Budget (UC-004 A12, UC-005 A11; `ReviewDecisions`, `TransferDecisions`, checked again in O-13's transaction), so this holds for every path.
        // UC-003 BR-016: Until the read of its read period, no conclusion from stored data changes the Transaction Statuses of a Budget that owes it; they stay as the latest Comparison that read it left them.
        val owing = connections.budgets().filter { copies.periodReadOwed(it.id) }
        val owingAccounts = owing.flatMap { it.budgetAccounts }.map { it.id }.toSet()
        var dropped = emptyList<DroppedTransferDecision>()
        var settled = emptyList<Pair<SentRecordSettled, Long>>()
        // UC-003 BR-019: compared_at is filled in the same commit, only when this Comparison read every Budget the Budget App lists; a conclusion from stored data passes none (W4-07).
        val changes = comparisons.applyComparison(budgetIds - owing.map { it.id }.toSet(), comparedAt) { data ->
            // A Transfer Leg judged with a Transfer of another Budget keeps its status while its own Budget owes the read.
            val keptAsTheyAre = data.bankTransactions.filter { transaction ->
                data.bankAccounts.firstOrNull { it.id == transaction.bankAccountId }?.mapping?.budgetAccountId in owingAccounts
            }.map { it.id }.toSet()
            val bankAccountOf = data.bankTransactions.associate { it.id to it.bankAccountId }
            ComparisonRules.conclude(data, windows)
                .let { it.copy(statuses = it.statuses - keptAsTheyAre) }
                .also { conclusions ->
                    dropped = conclusions.dropped
                    settled = conclusions.settled.mapNotNull { one -> bankAccountOf[one.record.storedBankTransaction]?.let { one to it } }
                }
        }
        journalChanges(changes, dropped)
        journalSettled(settled)
        return changes
    }

    // UC-003 BR-017: What the Budget App reported for each transaction Slussen sent is recorded in the Decision Journal (step 6).
    /** Step 6: one Budget App Outcome entry for each Sent Record a read settled, naming its Bank Account and its Import Identifier, never a payee or memo. */
    private suspend fun journalSettled(settled: List<Pair<SentRecordSettled, Long>>) {
        if (settled.isEmpty()) return
        val bankAccountNames = connections.bankAccounts().associate { it.id to it.name }
        settled.forEach { (one, bankAccountId) ->
            val name = bankAccountNames[bankAccountId] ?: return@forEach
            val identifier = one.record.importIdentifier ?: return@forEach
            journal.record(
                JournalEventKind.BudgetAppOutcome,
                "Sent Record settled by a read of the Budget App: outcome ${one.record.outcome.text} became ${one.outcome.text}, the Budget App holds it under its Import Identifier" +
                    // UC-003 BR-001: what a read shows wins over "It is not", and the Re-upload of that answer is cleared (UC-004 A13).
                    (if (one.record.outcome == SentRecordOutcome.OperatorSetAside) "; the Re-upload decision of \"It is not\" no longer applies and is cleared" else ""),
                identifier,
                name,
            )
        }
    }

    // UC-011 BR-001: Every change of the Transaction Status Slussen gave a Bank Transaction is recorded, naming its Bank Account and its Import Identifier.
    /**
     * Step 6: one Decision Journal entry per changed Transaction Status, in Slussen's own words, never a payee or memo,
     * and the entries of each Transfer Decision Slussen [dropped].
     */
    private suspend fun journalChanges(changes: List<StatusChange>, dropped: List<DroppedTransferDecision>) {
        if (changes.isEmpty() && dropped.isEmpty()) return
        val bankAccountNames = connections.bankAccounts().associate { it.id to it.name }
        // UC-005 BR-015: Slussen records the dropped Transfer Decision with its reason in the Decision Journal.
        if (dropped.isNotEmpty()) {
            val budgetAccountNames = connections.budgets().flatMap { it.budgetAccounts }.associate { it.id to it.name }
            TransferJournal.recordDropped(journal, dropped, bankAccountNames, budgetAccountNames)
        }
        journal.recordStatusChanges(changes, bankAccountNames)
    }

    private fun notRead(budget: StoredBudget, kind: FailureKind?) =
        BudgetReadOutcome.NotRead(budget.id, budget.name, kind, budget.lastReadAt)

    private fun StoredBankAccount.mappedInto(budget: StoredBudget): Boolean =
        budget.budgetAccounts.any { it.id == mapping?.budgetAccountId }

    private fun today(): LocalDate = clock.instant().atZone(clock.zone).toLocalDate()
}
