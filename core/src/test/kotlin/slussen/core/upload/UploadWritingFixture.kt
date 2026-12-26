package slussen.core.upload

import slussen.core.comparison.Comparison
import slussen.core.credential.ServiceCredentials
import slussen.core.operation.OperationCoordinator
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StoredSentRecord
import slussen.core.port.UploadPlanHeader
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadPlanState
import slussen.core.port.StoredUploadPlan
import slussen.core.port.CoordinatorMode
import slussen.core.firstupload.FirstUploadMatching
import slussen.pluginapi.budgetapp.BudgetAppProfile
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ItemOutcome
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.budgetapp.TransactionLookup
import slussen.pluginapi.budgetapp.TransferLink
import slussen.pluginapi.request.FailureKind
import kotlinx.coroutines.CoroutineExceptionHandler
import slussen.pluginapi.value.Amount
import slussen.testing.ExampleData
import slussen.testing.FakeBudgetApp
import slussen.testing.ScriptedBudgetAppWriter
import java.time.Duration
import java.time.LocalDate

/** The process ended at a point of a test: an [Error], so that no code under test that catches an `Exception` stops it. */
class ProcessEnded(point: String) : Error("The invented process ended at $point.")

/**
 * The process's scope of these tests: a confirmation runs in it and throws what ended it from there too (ADR-002 §8
 * step 4), as it would reach a real process's handler. A [ProcessEnded] planted by a test is that end, taken here as
 * the real process would end; any other failure is thrown on, so that a test still sees it reported as uncaught.
 */
private val processEndsHere = CoroutineExceptionHandler { _, failure -> if (failure !is ProcessEnded) throw failure }

/**
 * The set-up of the confirmation and Upload tests (UC-006 steps 4 to 13, ADR-007 §6 to §9): the Uploads fixture with an
 * invented Budget App that keeps what the scripted writer wrote, answers a read of changes with what changed after the
 * cursor it gave, answers a read of one transaction, links the counterpart of a linked transfer, answers Already Present
 * for an Import Identifier its Budget Account holds (as YNAB does), and a restart of the process on the same stored data.
 * Invented data only (C-005).
 */
abstract class UploadWritingFixture(profile: BudgetAppProfile = FakeBudgetApp.PROFILE) : UploadsFixture(profile, uncaught = processEndsHere) {
    protected val writer: ScriptedBudgetAppWriter get() = slice.budgetApp.writer

    /** One transaction the invented Budget App holds, with the version of its last change. */
    private data class Held(val budget: String, val version: Long, val read: BudgetAppTransactionRead)

    private val held = mutableListOf<Held>()
    private var version = 0L
    private var seenWritten = 0
    private var seenCleared = 0
    private val budgetOfAccount: Map<String, String> =
        ExampleData.budgetsRead().flatMap { budget -> budget.budgetAccounts.map { it.reference to budget.reference } }.toMap()

    /** The Budget App matches every linked transfer it is sent to one typed by hand: the import has no link and no other side of its own (E-10 (31)). */
    protected var matchesLinkedTransfers = false

    /** With [matchesLinkedTransfers]: the entry it is matched to is no transfer. */
    protected var matchesAPlainEntry = false

    /** The current Uploads: the slice's, or the one of the process started again by [restarted]. */
    protected var uploads: Uploads = slice.uploads

    /** Every Budget served, the Budget App modelled as above, credentials entered. */
    protected suspend fun serve(credentials: Boolean = true) {
        ready(credentials)
        slice.budgetApp.reader.changesAnswer = { asked ->
            takeInWrites()
            when {
                refusesCredentials -> ReadResult.CredentialsRefused
                asked.budgetReference in failing -> ReadResult.TransientFailure(FailureKind.ServiceUnavailable)
                else -> {
                    val since = asked.since?.value?.removePrefix("v-")?.toLongOrNull() ?: -1L
                    val changed = held.filter { it.budget == asked.budgetReference && it.version > since }.map { it.read }
                    ReadResult.Answered(ChangeSet(changed, ChangeCursor("v-$version")))
                }
            }
        }
        slice.budgetApp.reader.transactionAnswer = { budget, reference ->
            takeInWrites()
            // E-10 (31): YNAB answers a read of a matched import by its reference as not found.
            val found = held.lastOrNull { it.budget == budget && it.read.reference == reference }?.read?.takeIf { it.matchedReference == null }
            ReadResult.Answered(if (found != null) TransactionLookup.Found(found) else TransactionLookup.NotFound)
        }
        writer.script = { item ->
            takeInWrites()
            val there = held.lastOrNull { it.read.budgetAccountReference == item.budgetAccountReference && it.read.importIdentifier == item.importIdentifier }
            if (there != null) {
                ScriptedBudgetAppWriter.Script.Answers(ItemOutcome.AlreadyPresent(there.read.reference))
            } else {
                ScriptedBudgetAppWriter.Script.Answers(ItemOutcome.Created("ref-${item.importIdentifier}"))
            }
        }
    }

    /** Kestrel Checking, mapped to Checking, with one New transaction of Corner Grocer; after [serve], never before. */
    protected suspend fun grocer(): slussen.core.port.StoredBankTransaction = stored(bankAccount("Kestrel Checking", "Checking"), "grocer-1", -42_500)

    /** Takes in what the writer wrote and cleared since the last look, each a change of a new version. */
    private fun takeInWrites() {
        writer.written.drop(seenWritten).forEach { item ->
            seenWritten++
            val budget = budgetOfAccount.getValue(item.budgetAccountReference)
            val reference = "ref-${item.importIdentifier}"
            val other = item.transferBudgetAccountReference
            version++
            if (other != null && matchesLinkedTransfers && matchesAPlainEntry) {
                held += Held(budget, version, read(reference, item.budgetAccountReference, item.date, item.amount, item.payee, item.importIdentifier, EntryKind.Imported, null, item.cleared).copy(matchedReference = "typed-plain"))
                held += Held(budget, version, read("typed-plain", item.budgetAccountReference, item.date, item.amount, "TYPED-PAYEE", null, EntryKind.Typed, null, false).copy(matchedReference = reference))
                return@forEach
            }
            if (other != null && matchesLinkedTransfers) {
                held += Held(budget, version, read(reference, item.budgetAccountReference, item.date, item.amount, item.payee, item.importIdentifier, EntryKind.Imported, null, item.cleared).copy(matchedReference = "typed-out"))
                held += Held(budget, version, read("typed-out", item.budgetAccountReference, item.date, item.amount, "TYPED-PAYEE", null, EntryKind.TransferSide, TransferLink("typed-in", other), false).copy(matchedReference = reference))
                held += Held(budget, version, read("typed-in", other, item.date, Amount(-item.amount.thousandths), "TYPED-PAYEE", null, EntryKind.TransferSide, TransferLink("typed-out", item.budgetAccountReference), false))
                return@forEach
            }
            val link = other?.let { TransferLink("cp-${item.importIdentifier}", it) }
            held += Held(budget, version, read(reference, item.budgetAccountReference, item.date, item.amount, item.payee, item.importIdentifier, EntryKind.Imported, link, item.cleared))
            if (other != null) {
                held += Held(
                    budget, version,
                    read("cp-${item.importIdentifier}", other, item.date, Amount(-item.amount.thousandths), item.payee, null, EntryKind.TransferSide, TransferLink(reference, item.budgetAccountReference), false),
                )
            }
        }
        writer.cleared.drop(seenCleared).forEach { reference ->
            seenCleared++
            val index = held.indexOfLast { it.read.reference == reference }
            if (index >= 0) {
                version++
                held += held[index].copy(version = version, read = held[index].read.copy(cleared = true))
            }
        }
    }

    private fun read(
        reference: String,
        budgetAccount: String,
        date: LocalDate,
        amount: Amount,
        payee: String?,
        importIdentifier: String?,
        entry: EntryKind,
        link: TransferLink?,
        cleared: Boolean,
    ) = BudgetAppTransactionRead(reference, budgetAccount, date, amount, payee, null, importIdentifier, entry, link, ReadState.Present, cleared, false)

    /** The Operator types a transaction into [budgetAccount] in the Budget App: a change of the Budget. */
    protected fun typedInBudgetApp(budgetAccount: String, amount: Long, reference: String = "typed-${version + 1}") {
        version++
        held += Held(budgetOfAccount.getValue(budgetAccount), version, read(reference, budgetAccount, oct14, Amount(amount), "TYPED-PAYEE", null, EntryKind.Typed, null, false))
    }

    /** The Budget App holds [importIdentifier] in [budgetAccount] already, imported by an earlier request. */
    protected fun heldInBudgetApp(budgetAccount: String, importIdentifier: String, amount: Long) {
        version++
        held += Held(budgetOfAccount.getValue(budgetAccount), version, read("held-$version", budgetAccount, oct14, Amount(amount), "PLANTED-PAYEE", importIdentifier, EntryKind.Imported, null, false))
    }

    /** The Budget App holds the other side of an earlier linked transfer, [reference] in [budgetAccount], [cleared] or not (S-B-119). */
    protected fun counterpartInBudgetApp(budgetAccount: String, reference: String, amount: Long, cleared: Boolean) {
        version++
        held += Held(budgetOfAccount.getValue(budgetAccount), version, read(reference, budgetAccount, oct14, Amount(amount), null, null, EntryKind.TransferSide, null, cleared))
    }

    /** How many transactions the Budget App holds with [importIdentifier] in [budgetAccount]: never more than one. */
    protected fun copiesHeld(budgetAccount: String, importIdentifier: String): Int {
        takeInWrites()
        return held.filter { it.read.budgetAccountReference == budgetAccount && it.read.importIdentifier == importIdentifier }.map { it.read.reference }.distinct().size
    }

    /** No Import Identifier was written twice into one Budget Account by the writer. */
    protected fun noneWrittenTwice(): Boolean =
        writer.written.groupBy { it.budgetAccountReference to it.importIdentifier }.values.all { it.size == 1 }

    protected suspend fun confirm(planId: Long): Confirmation = uploads.confirm(planId)

    protected fun record(bankTransaction: Long): StoredSentRecord? = slice.copyStore.sentRecords.singleOrNull { it.storedBankTransaction == bankTransaction }

    protected fun outcomeOf(bankTransaction: Long): SentRecordOutcome? = record(bankTransaction)?.outcome

    /**
     * A plan stored as O-6 would store it, awaiting confirmation with the mode Plan Open, for the kinds of items a
     * preparation on the slice cannot reach without a long set-up (linked transfers, clearing items); its header holds the
     * current `state_version` and the cursor of the latest read of [budgetId].
     */
    protected fun planted(budgetId: Long, items: List<UploadPlanItem>): StoredUploadPlan {
        val store = slice.uploadStore
        val plan = StoredUploadPlan(
            id = 9_000L + store.plans.size, budgetId = budgetId, bankAccountId = null, preparedAt = slice.clock.instant(),
            expiresAt = slice.clock.instant().plus(Duration.ofMinutes(15)), newCount = items.count { it.reusedSentRecordId == null && it.storedBankTransaction != null },
            matchCount = 0, counterpartCount = items.count { it.counterpartReference != null || it.clearCounterpart == true },
            totalInflow = Amount(0), totalOutflow = Amount(0), state = UploadPlanState.AwaitingConfirmation,
        )
        store.plans += plan
        val cursor = slice.copyStore.cursors.getOrPut(budgetId) { ChangeCursor("v-$version") }
        store.headers[plan.id] = UploadPlanHeader(slice.stateVersion.value, cursor)
        store.items[plan.id] = items
        slice.coordinatorStore.mode = CoordinatorMode.PlanOpen
        slice.coordinatorStore.uploadPlanId = plan.id
        return plan
    }

    /**
     * The process started again on the same stored data after it ended (ADR-007 §8): a new coordinator, credentials,
     * Comparison and Uploads, and the start run as the composition root runs it. The Budget App keeps what it holds.
     */
    protected suspend fun restarted(): slussen.core.port.UploadRestart? {
        slice.uploadStore.interrupt = {}
        writer.beforeWrite = {}
        writer.afterWrite = {}
        writer.beforeClear = {}
        writer.afterClear = {}
        val coordinator = OperationCoordinator(slice.coordinatorStore)
        val credentials = ServiceCredentials(
            slice.plugins, slice.vault, coordinator, slice.journal, slice.settings, slice.providerRequests, slice.importStatusStore,
            slice.refusals, slice.clock,
        )
        val comparison = Comparison(
            slice.plugins, credentials, slice.connectionStore, slice.copyStore, slice.copyStore, coordinator, slice.settings, slice.journal,
            slice.clock, slice.comparisonNotices, firstUploadMatching = slice.firstUploadMatchingStore,
        )
        uploads = Uploads(
            slice.plugins, slice.connectionStore, slice.copyStore, slice.uploadStore, comparison, coordinator, slice.settings, slice.journal,
            slice.clock, FirstUploadMatching(slice.firstUploadMatchingStore),
            consentRequestWaiting = { false },
            notListed = { emptySet() },
            processScope = slice.processScope,
            afterPause = {},
            credentials = credentials,
            writer = slice.budgetApp.writer,
        )
        return uploads.atStart()
    }

    /** The slice's Uploads, with [writer] in place of the Budget App's own: for a point between a call's answer and its storing. */
    protected fun writingThrough(writer: slussen.pluginapi.budgetapp.BudgetAppWriter) {
        uploads = Uploads(
            slice.plugins, slice.connectionStore, slice.copyStore, slice.uploadStore, slice.comparison, slice.coordinator, slice.settings,
            slice.journal, slice.clock, FirstUploadMatching(slice.firstUploadMatchingStore),
            consentRequestWaiting = { false },
            notListed = { emptySet() },
            processScope = slice.processScope,
            afterPause = { slice.fetch.scheduledFetchAfterPause() },
            credentials = slice.credentials,
            writer = writer,
        )
    }

    /** A transaction-send item of a planted plan for [transaction], as O-6 would state it. */
    protected fun sendItem(
        position: Int,
        transaction: slussen.core.port.StoredBankTransaction,
        budgetAccountId: Long,
        kind: slussen.core.port.UploadWriteKind = slussen.core.port.UploadWriteKind.Create,
        otherBudgetAccountId: Long? = null,
        clearCounterpart: Boolean? = null,
        reused: StoredSentRecord? = null,
    ) = UploadPlanItem(
        position = position, kind = kind, storedBankTransaction = transaction.id, budgetAccountId = budgetAccountId,
        importIdentifier = reused?.importIdentifier ?: transaction.importIdentifier, occurrence = reused?.occurrence ?: 0,
        bookedDate = transaction.bookedDate, amount = transaction.amount, payeeSent = transaction.payee, memoSent = null, cleared = true,
        transferBudgetAccountId = otherBudgetAccountId, clearCounterpart = clearCounterpart,
        reusedSentRecordId = reused?.id, reusedOutcome = reused?.outcome, reusedSentAt = reused?.sentAt,
    )

    /** Prepares a plan of Household on the current Uploads. */
    protected suspend fun preparedNow(): Preparation.Prepared =
        uploads.prepare(UploadScope.WholeBudget(household())) as? Preparation.Prepared ?: error("The invented plan of this test was not prepared.")
}
