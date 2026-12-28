package slussen.core.comparison

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetAppTransactionState
import slussen.core.port.BudgetToServe
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.JournalEventKind
import slussen.core.port.ReviewChoice
import slussen.core.review.ReviewOutcome
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StableReferenceKind
import slussen.core.port.StoredAccountMapping
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredReviewDecision
import slussen.core.port.StoredSentRecord
import slussen.core.port.SentThrough
import slussen.core.port.TransactionStatus
import slussen.core.port.TransferCounterpartState
import slussen.core.port.TransferDecision
import slussen.core.mapping.MoveOutcome
import slussen.pluginapi.budgetapp.BudgetAccountRead
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.BudgetRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.budgetapp.TransferLink
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import slussen.testing.ExampleData.amount
import slussen.testing.TestSlice
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * Compare With the Budget App (UC-003) with Sent Records planted, as the Uploads of Wave 4 will write them (build-out
 * phase C3): each outcome's place in the order of BR-001 (BR-003, BR-004, BR-005, BR-017, BR-021, A6), the Re-upload
 * identifiers (UC-004 BR-003, ADR-008 §5), the Budgets step 1 reads, First Upload Matching's Comparison (BR-006, BR-008,
 * BR-019), and the Transfers once a Transfer Leg was sent (UC-005 BR-005, BR-009, BR-010). Every sequence of the second
 * review W4-R1 that the Comparison decides is here. Every name, amount and identifier is invented (C-005).
 */
@DisplayName("UC-003: Compare With the Budget App, with Sent Records")
class UC003ComparisonWithSentRecordsTest {
    private val slice = TestSlice()
    private val now: Instant = slice.clock.instant()
    private var nextId = 5000L
    private var nextRecordId = 100L
    private val oct12: LocalDate = LocalDate.of(2026, 10, 12)
    private val oct13: LocalDate = LocalDate.of(2026, 10, 13)
    private val oct14: LocalDate = LocalDate.of(2026, 10, 14)

    /** What the Budget App answers for each Budget, by its reference; every read answers the same, with a new cursor. */
    private val answers = mutableMapOf<String, List<BudgetAppTransactionRead>>()
    private val failing = mutableSetOf<String>()
    private var cursor = 0

    // ---- Set-up -----------------------------------------------------------------------------------------------------

    /** Household (USD), Summer House (EUR) and Care Fund (USD) are served; every read answers [answers]. */
    private suspend fun ready() {
        slice.enterCredentials()
        val listed = ExampleData.budgetsRead().map { budget ->
            BudgetToServe(budget.reference, budget.name, budget.currency, budget.budgetAccounts.map { BudgetAccountToStore(it.reference, it.name, it.balance) })
        }
        slice.connectionStore.serveBudgets(listed, listed.map { it.budgetAppReference }.toSet(), now.minus(Duration.ofDays(3)))
        slice.budgetApp.reader.changesAnswer = { asked ->
            if (asked.budgetReference in failing) {
                ReadResult.TransientFailure(FailureKind.ServiceUnavailable)
            } else {
                ReadResult.Answered(ChangeSet(answers[asked.budgetReference].orEmpty(), ChangeCursor("c-${cursor++}")))
            }
        }
    }

    private suspend fun budgetAccountId(name: String): Long = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id

    private suspend fun budget(name: String) = slice.connectionStore.budgets().single { it.name == name }

    /** A Bank Account the Operator added, mapped to [budgetAccountName], or to none. */
    private suspend fun bankAccount(
        name: String,
        budgetAccountName: String?,
        type: BankAccountType = BankAccountType.Checking,
        transferPartner: String? = null,
        fileFormat: Boolean = false,
    ): Long {
        val id = nextId++
        slice.connectionStore.bankAccountList += StoredBankAccount(
            id = id,
            generatedIdentifier = "00000000-0000-4000-8000-%012d".format(id),
            bankId = slice.connectionStore.bankNamed("Kestrel Bank").id,
            providerBankId = null,
            dataProviderId = if (fileFormat) null else slice.feedsId,
            fileFormatId = if (fileFormat) slice.plugins.fileFormats.single().id else null,
            balanceDataProviderId = null,
            name = name,
            currency = USD,
            type = type,
            startDate = null,
            providerReference = if (fileFormat) null else "acct-$id",
            bankAccountFingerprint = null,
            balanceProviderReference = null,
            identifiedAt = now.minus(Duration.ofDays(30)),
            retired = false,
            fundedByBudgetAccountId = null,
            transferPartnerBudgetAccountId = transferPartner?.let { budgetAccountId(it) },
            mapping = budgetAccountName?.let { StoredAccountMapping(nextId++, id, budgetAccountId(it), null) },
            importIdentifierKey = slussen.core.identity.IdentifierKeys.generated("00000000-0000-4000-8000-%012d".format(id)),
        )
        return id
    }

    private suspend fun checking() = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")

    private suspend fun reserve() = bankAccount("Kestrel Reserve", "Reserve Savings")

    private fun identifier(reference: String) =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(null, "example-feeds", reference))

    private fun reUploadIdentifier(own: String, occurrence: Int) =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.ReUpload(own, occurrence))

    /** A Bank Transaction a Fetch stored, not compared yet. */
    private fun stored(
        bankAccountId: Long,
        reference: String?,
        date: LocalDate,
        amount: Amount,
        payee: String = "PLANTED-PAYEE",
        firstSeenAt: Instant = now.minus(Duration.ofHours(1)),
    ): Long {
        val id = nextId++
        slice.importStatusStore.bankTransactions += StoredBankTransaction(
            id = id,
            bankAccountId = bankAccountId,
            stableReference = reference,
            referenceKind = if (reference == null) StableReferenceKind.None else StableReferenceKind.Supplied,
            occurrenceNumber = 1,
            importIdentifier = reference?.let(::identifier) ?: "SLS1-${"f".repeat(22)}%04d".format(id % 10000),
            bookedDate = date,
            amount = amount,
            currency = USD,
            payee = payee,
            memo = null,
            firstSeenAt = firstSeenAt,
            status = null,
            transferId = null,
        )
        return id
    }

    private fun transaction(id: Long): StoredBankTransaction = slice.importStatusStore.bankTransactions.single { it.id == id }

    private fun status(id: Long): TransactionStatus? = transaction(id).status

    /** A Sent Record as the Uploads will store it (UC-006, ADR-002 §4), planted: [sentAt] is when it was recorded, before the send. */
    private suspend fun sent(
        transaction: Long,
        budgetAccountName: String,
        outcome: SentRecordOutcome,
        sentAt: Instant = now.minus(Duration.ofHours(2)),
        asTransfer: Boolean = false,
        occurrence: Int = 0,
        budgetAppReference: String? = null,
    ): StoredSentRecord {
        val own = transaction(transaction).importIdentifier
        val record = StoredSentRecord(
            storedBankTransaction = transaction,
            budgetAccountId = budgetAccountId(budgetAccountName),
            sentAsTransfer = asTransfer,
            outcome = outcome,
            importIdentifier = if (occurrence == 0) own else reUploadIdentifier(own, occurrence),
            occurrence = occurrence,
            sentAt = sentAt,
            budgetAppReference = budgetAppReference,
            id = nextRecordId++,
        )
        slice.copyStore.sentRecords += record
        return record
    }

    private fun record(id: Long): StoredSentRecord = slice.copyStore.sentRecords.single { it.id == id }

    /** One Budget App Transaction as the Budget App reports it (ADR-001 §4.2.3). */
    private fun read(
        reference: String,
        date: LocalDate,
        amount: Amount,
        account: String = "ba-checking",
        importIdentifier: String? = null,
        entry: EntryKind = if (importIdentifier == null) EntryKind.Typed else EntryKind.Imported,
        state: ReadState = ReadState.Present,
        link: TransferLink? = null,
        cleared: Boolean = false,
        matched: String? = null,
    ) = BudgetAppTransactionRead(reference, account, date, amount, "Corner Grocer", null, importIdentifier, entry, link, state, cleared, approved = false, matchedReference = matched)

    private fun household(vararg transactions: BudgetAppTransactionRead) {
        answers["budget-household"] = transactions.toList()
    }

    private suspend fun compare(): ComparisonReport = (slice.comparison.readAgain() as ComparisonStart.Ran).report

    /** Statuses given again from stored data alone (ADR-007 §3a): the engine of UC-009 BR-015 and of a pending Comparison. */
    private suspend fun givenAgain() {
        slice.copyStore.pending = true
        assertTrue(slice.comparison.recomputePending())
    }

    private fun readsOf(budgetReference: String): Int = slice.budgetApp.reader.changeReads.count { it.budgetReference == budgetReference }

    private suspend fun eligible(bankAccountId: Long): Int = slice.importStatusStore.transactionCounts().single { it.bankAccountId == bankAccountId }.eligible

    // ---- BR-003, BR-017, A6: a send found under its Import Identifier --------------------------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-001", "BR-003", "BR-017"])
    @DisplayName("BR-017, A6: a send whose outcome is not yet known or unknown, found in its Budget Account under its Import Identifier, becomes Written with the Budget App's identifier, and its Bank Transaction is Already In Budget App and never eligible")
    fun anUnsettledSendFoundIsSettledAsWritten() = runTest {
        ready()
        val checking = checking()
        val notYetKnown = stored(checking, "TX-1", oct12, amount(-20))
        val unknown = stored(checking, "TX-2", oct13, amount(-30))
        val first = sent(notYetKnown, "Checking", SentRecordOutcome.NotYetKnown)
        val second = sent(unknown, "Checking", SentRecordOutcome.Unknown)
        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")),
            read("ynab-2", oct13, amount(-30), importIdentifier = identifier("TX-2")),
        )

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(notYetKnown))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(unknown))
        assertEquals(first.copy(outcome = SentRecordOutcome.Written, budgetAppReference = "ynab-1"), record(first.id))
        assertEquals(second.copy(outcome = SentRecordOutcome.Written, budgetAppReference = "ynab-2"), record(second.id))
        assertEquals(0, eligible(checking))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-017"])
    @DisplayName("BR-017: a Rejected send that its Budget Account holds is settled as Written, since a refusal can come after part of a write was stored: Already In Budget App, never sent again")
    fun aRejectedSendFoundIsSettledAsWritten() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        val rejected = sent(bought, "Checking", SentRecordOutcome.Rejected)
        household(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")))

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertEquals(SentRecordOutcome.Written, record(rejected.id).outcome)
        assertEquals(0, eligible(checking))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-017"])
    @DisplayName("BR-017, A6: an Already Present send without the Budget App's identifier gets it from the copy and stays Already Present; a Written one keeps what it has")
    fun anAlreadyPresentSendGetsItsReference() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        val paid = stored(checking, "TX-2", oct13, amount(-30))
        val present = sent(bought, "Checking", SentRecordOutcome.AlreadyPresent)
        val written = sent(paid, "Checking", SentRecordOutcome.Written, budgetAppReference = "ynab-2")
        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")),
            read("ynab-2", oct13, amount(-30), importIdentifier = identifier("TX-2")),
        )

        compare()

        assertEquals(present.copy(budgetAppReference = "ynab-1"), record(present.id))
        assertEquals(written, record(written.id))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-017"])
    @DisplayName("Step 6: what the Budget App reported for a send that a read settled is journaled as a Budget App Outcome, naming the Bank Account and the Import Identifier, never a payee")
    fun aSettledSendIsJournaled() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20), payee = "PLANTED-PAYEE-SETTLED")
        sent(bought, "Checking", SentRecordOutcome.Unknown)
        household(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")))

        compare()

        val entry = slice.journalRecorder.entries.single { it.eventKind == JournalEventKind.BudgetAppOutcome }
        assertEquals(identifier("TX-1"), entry.importIdentifier)
        assertEquals("Kestrel Checking", entry.bankAccountName)
        assertTrue(entry.details.contains("Written"), entry.details)
        assertFalse(slice.journalRecorder.entries.any { it.details.contains("PLANTED-PAYEE") })
    }

    // ---- BR-017: Outcome Unknown -----------------------------------------------------------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-001", "BR-017"])
    @DisplayName("BR-017: a send not yet known or unknown that its Budget Account does not hold is Outcome Unknown, never New, also after further reads, and it stands before the Review Decision (UC-004 BR-008)")
    fun anUnsettledSendNotFoundIsOutcomeUnknown() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        val paid = stored(checking, "TX-2", oct13, amount(-30))
        sent(bought, "Checking", SentRecordOutcome.NotYetKnown)
        sent(paid, "Checking", SentRecordOutcome.Unknown)
        slice.copyStore.reviewDecisions += StoredReviewDecision(paid, ReviewChoice.Defer, null, now)

        compare()
        compare()

        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))
        assertEquals(TransactionStatus.OutcomeUnknown, status(paid))
        assertEquals(SentRecordOutcome.NotYetKnown, slice.copyStore.sentRecords.first().outcome)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A5: Transaction Leaves the Upload Window While Waiting", businessRules = ["BR-011", "BR-017", "BR-018"])
    @DisplayName("BR-011, BR-018: what is known of a send stands before the Upload Window and the Start Date: Already In Budget App, Deleted In Budget App and Outcome Unknown are kept for a Bank Transaction dated before them")
    fun whatIsKnownOfASendStandsBeforeTheWindow() = runTest {
        ready()
        val checking = checking()
        val old = LocalDate.of(2026, 9, 1)
        val written = stored(checking, "TX-1", old, amount(-20))
        val deleted = stored(checking, "TX-2", old, amount(-30))
        val unknown = stored(checking, "TX-3", old, amount(-40))
        sent(written, "Checking", SentRecordOutcome.Written)
        sent(deleted, "Checking", SentRecordOutcome.Written)
        sent(unknown, "Checking", SentRecordOutcome.Unknown)
        household(
            read("ynab-1", old, amount(-20), importIdentifier = identifier("TX-1")),
            read("ynab-2", old, amount(-30), importIdentifier = identifier("TX-2"), state = ReadState.Deleted),
        )

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(written))
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(deleted))
        assertEquals(TransactionStatus.OutcomeUnknown, status(unknown))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-021"])
    @DisplayName("BR-021: a Rejected send was not written: its Bank Transaction is New and eligible, to be sent to the Budget Account of its current Account Mapping")
    fun aRejectedSendNotFoundIsEligibleAgain() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Rejected)

        compare()

        assertEquals(TransactionStatus.New, status(bought))
        assertEquals(1, eligible(checking))
    }

    // ---- BR-004, BR-005: Deleted or Merged, only from a read after the send ---------------------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004", "BR-005"])
    @DisplayName("BR-004, BR-005: a sent Bank Transaction whose Import Identifier the copy holds deleted or merged is Deleted In Budget App or Merged In Budget App, offering Re-upload only and never eligible")
    fun aSendTheCopyHoldsDeletedOrMerged() = runTest {
        ready()
        val checking = checking()
        val deleted = stored(checking, "TX-1", oct12, amount(-20))
        val merged = stored(checking, "TX-2", oct13, amount(-30))
        sent(deleted, "Checking", SentRecordOutcome.Written)
        sent(merged, "Checking", SentRecordOutcome.Written)
        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1"), state = ReadState.Deleted),
            read("ynab-2", oct13, amount(-30), importIdentifier = identifier("TX-2"), state = ReadState.Merged("ynab-9")),
            read("ynab-9", oct13, amount(-30)),
        )

        compare()

        assertEquals(TransactionStatus.DeletedInBudgetApp, status(deleted))
        assertEquals(TransactionStatus.MergedInBudgetApp, status(merged))
        assertEquals(listOf(ReviewChoice.ReUpload), slice.review.sheet(deleted)!!.choices)
        assertEquals(0, eligible(checking))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004"])
    @DisplayName("BR-004: a Written send that a read of its Budget made after the send does not hold is Deleted In Budget App, never New: the Budget App may have removed it without a deletion Slussen read")
    fun aWrittenSendALaterReadDoesNotHoldIsDeleted() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Written, sentAt = now.minus(Duration.ofMinutes(5)))

        compare()

        assertEquals(TransactionStatus.DeletedInBudgetApp, status(bought))
        assertEquals(0, eligible(checking))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004", "BR-021"])
    @DisplayName("W4-R1 item 1: written; the Comparison after the Upload fails; the mapping moves to another Budget; the statuses are given again from a copy older than the send: the Bank Transaction counts by its Sent Record, Already In Budget App, offers no Re-upload, and its Budget is read at the next Comparison")
    fun aStaleCopyNeverMakesAWrittenSendDeleted() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        compare()
        assertEquals(TransactionStatus.New, status(bought))
        // The Upload writes it after that read; the Comparison after it cannot read Household.
        slice.clock.advance(Duration.ofMinutes(10))
        val written = sent(bought, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant())
        failing += "budget-household"
        slice.clock.advance(Duration.ofMinutes(1))
        compare()
        // The Operator moves Kestrel Checking into Care Fund, confirming the written send; the statuses are given again.
        assertEquals(MoveOutcome.Stored(statusesGiven = true), slice.mappings.move(checking, budgetAccountId("Health Savings"), confirmed = SentThrough(1, 0)))

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertTrue(slice.review.sheet(bought)!!.choices.isEmpty())
        assertEquals(written, record(written.id))
        // Household is read again although no Bank Account is mapped into it any more.
        failing.clear()
        val before = readsOf("budget-household")
        compare()
        assertEquals(before + 1, readsOf("budget-household"))
        // That read holds no copy of it: now, from a read after the send, it is Deleted In Budget App.
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(bought))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-004", "BR-017"])
    @DisplayName("A6, BR-004 (W4-R1 item 9): an Already Present send without the Budget App's identifier that the copy does not hold counts as Already In Budget App until a read after the send, and is Deleted In Budget App after one; never New")
    fun anAlreadyPresentSendWithoutReferenceFollowsBr004() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        compare()
        slice.clock.advance(Duration.ofMinutes(10))
        sent(bought, "Checking", SentRecordOutcome.AlreadyPresent, sentAt = slice.clock.instant())

        givenAgain()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))

        slice.clock.advance(Duration.ofMinutes(1))
        compare()
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(bought))
    }

    // ---- BR-021: a sent Bank Transaction after its Account Mapping moved -----------------------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-021"])
    @DisplayName("BR-021 (W4-01): after a move into another Budget not read yet, a written Bank Transaction is still compared with the Budget Account of its Sent Record and is Already In Budget App, not uncompared or New; after a removal too")
    fun aWrittenSendAfterAMoveOrARemovalIsAlreadyInBudgetApp() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Written)
        household(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")))
        compare()

        assertEquals(MoveOutcome.Stored(statusesGiven = true), slice.mappings.move(checking, budgetAccountId("Health Savings"), confirmed = SentThrough(1, 0)))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertEquals(0, eligible(checking))

        assertEquals(MoveOutcome.Stored(statusesGiven = true), slice.mappings.remove(checking, confirmed = SentThrough(1, 0)))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-017", "BR-021"])
    @DisplayName("BR-021, UC-006 BR-007: a send whose outcome is unknown at a move stays Outcome Unknown for the Budget Account of its Sent Record, never New for the new one; when that Budget's read finds it, it is settled and Already In Budget App")
    fun anUnknownSendAfterAMoveStaysOutcomeUnknown() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        compare()
        val unknown = sent(bought, "Checking", SentRecordOutcome.Unknown)
        assertEquals(MoveOutcome.Stored(statusesGiven = true), slice.mappings.move(checking, budgetAccountId("Health Savings"), confirmed = SentThrough(1, 0)))
        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))

        compare()
        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))

        household(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")))
        compare()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertEquals(SentRecordOutcome.Written, record(unknown.id).outcome)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-003"])
    @DisplayName("BR-003: an Import Identifier held only in another Budget Account, neither its own nor its Sent Record's (a restore lost the move with the Sent Record), makes the Bank Transaction Needs Review, never New")
    fun anImportIdentifierHeldOnlyElsewhereIsNeedsReview() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        household(read("ynab-1", oct12, amount(-20), account = "ba-reserve", importIdentifier = identifier("TX-1")))

        compare()

        assertEquals(TransactionStatus.NeedsReview, status(bought))
        assertEquals(0, eligible(checking))
    }

    // ---- Re-upload identifiers (W4-01, UC-004 BR-003, ADR-008 §5) -----------------------------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-003", "BR-004"])
    @DisplayName("BR-001, UC-004 BR-003 (W4-01, W2-0 item 5): a Re-upload is used up by its send: once its Import Identifier is found the Bank Transaction is Already In Budget App and its decision locked; deleted again, it is Deleted In Budget App again and is sent again only after a new choice")
    fun aReUploadIsUsedUpByItsSend() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Written)
        household(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1"), state = ReadState.Deleted))
        compare()
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(bought))
        slice.review.decide(bought, ReviewChoice.ReUpload)
        assertEquals(TransactionStatus.New, status(bought))
        // The Upload sends the Re-upload under occurrence 1; the next read finds it.
        slice.clock.advance(Duration.ofMinutes(5))
        sent(bought, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant(), occurrence = 1)
        val reUploaded = reUploadIdentifier(identifier("TX-1"), 1)
        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1"), state = ReadState.Deleted),
            read("ynab-2", oct12, amount(-20), importIdentifier = reUploaded),
        )
        slice.clock.advance(Duration.ofMinutes(1))
        compare()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertTrue(slice.review.sheet(bought)!!.locked)

        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1"), state = ReadState.Deleted),
            read("ynab-2", oct12, amount(-20), importIdentifier = reUploaded, state = ReadState.Deleted),
        )
        compare()
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(bought))
        assertEquals(0, eligible(checking))
        // A new choice sends it once more, under the next occurrence.
        slice.review.decide(bought, ReviewChoice.ReUpload)
        assertEquals(TransactionStatus.New, status(bought))
        assertEquals(ReUploadOccurrence.Next(2, reUploadIdentifier(identifier("TX-1"), 2)), SentRecords.nextReUploadOccurrence(bought, slice.copyStore.comparisonDataOf(setOf(budget("Household").id))))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-003"])
    @DisplayName("W4-R1 item 4: a Re-upload made after a backup is not made again after the restore: the Re-upload decision is back, its Sent Record gone, and the copy holds the Import Identifier of its occurrence: the Bank Transaction is Already In Budget App, the Re-upload used up, and that occurrence is never skipped to send the next")
    fun aReUploadARestoreLostIsFoundByItsImportIdentifier() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Written)
        slice.copyStore.reviewDecisions += StoredReviewDecision(bought, ReviewChoice.ReUpload, null, now.minus(Duration.ofDays(1)))
        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1"), state = ReadState.Deleted),
            read("ynab-2", oct12, amount(-20), importIdentifier = reUploadIdentifier(identifier("TX-1"), 1)),
        )

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertEquals(0, eligible(checking))
        assertEquals(ReUploadOccurrence.UsedUp, SentRecords.nextReUploadOccurrence(bought, slice.copyStore.comparisonDataOf(setOf(budget("Household").id))))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-017"])
    @DisplayName("W4-01: a Re-upload whose own send is unknown is Outcome Unknown, never New again: it never applies twice")
    fun aReUploadWhoseSendIsUnknownIsOutcomeUnknown() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Written)
        household(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1"), state = ReadState.Deleted))
        compare()
        slice.review.decide(bought, ReviewChoice.ReUpload)
        slice.clock.advance(Duration.ofMinutes(5))
        sent(bought, "Checking", SentRecordOutcome.Unknown, sentAt = slice.clock.instant(), occurrence = 1)

        compare()

        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))
        assertEquals(0, eligible(checking))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("ADR-008 §5: the next Re-upload skips an occurrence a Sent Record or a deleted or merged copy holds, and stops at one a present copy holds: that one was made already")
    fun theNextReUploadOccurrenceSkipsOnlyWhatIsGone() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Written)
        val own = identifier("TX-1")
        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = own, state = ReadState.Deleted),
            read("ynab-2", oct12, amount(-20), importIdentifier = reUploadIdentifier(own, 1), state = ReadState.Deleted),
        )
        compare()
        val household = budget("Household").id

        assertEquals(ReUploadOccurrence.Next(2, reUploadIdentifier(own, 2)), SentRecords.nextReUploadOccurrence(bought, slice.copyStore.comparisonDataOf(setOf(household))))
        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = own, state = ReadState.Deleted),
            read("ynab-2", oct12, amount(-20), importIdentifier = reUploadIdentifier(own, 1), state = ReadState.Deleted),
            read("ynab-3", oct12, amount(-20), importIdentifier = reUploadIdentifier(own, 2)),
        )
        compare()
        assertEquals(ReUploadOccurrence.UsedUp, SentRecords.nextReUploadOccurrence(bought, slice.copyStore.comparisonDataOf(setOf(household))))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
    }

    // ---- Step 1: which Budgets are read ----------------------------------------------------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-017"])
    @DisplayName("Step 1, UC-006 BR-007 (S-B-78): a Budget is read while a send not yet known or unknown names one of its Budget Accounts, mapped or not, served or not; once the send is settled it is no longer read")
    fun aBudgetIsReadWhileAnUnsettledSendNamesIt() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        compare()
        sent(bought, "Checking", SentRecordOutcome.Unknown)
        // Kestrel Checking moves to Care Fund, and Household is no longer served.
        slice.mappings.move(checking, budgetAccountId("Health Savings"), confirmed = SentThrough(1, 0))
        slice.connectionStore.budgetList.replaceAll { if (it.name == "Household") it.copy(served = false) else it }

        compare()
        assertEquals(2, readsOf("budget-household"))
        compare()
        assertEquals(3, readsOf("budget-household"))
        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))

        household(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")))
        compare()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        compare()
        assertEquals(4, readsOf("budget-household"))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004"])
    @DisplayName("Step 1, BR-004 (S-B-78 as amended): a Budget is read at the next Comparison while a Written or Already Present send names one of its Budget Accounts and no read of it was made after the send, and no longer after one")
    fun aBudgetIsReadOnceAfterAWrittenSend() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        household(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")))
        compare()
        slice.mappings.remove(checking)
        slice.clock.advance(Duration.ofMinutes(5))
        sent(bought, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant())
        slice.connectionStore.budgetList.replaceAll { if (it.name == "Household") it.copy(served = false) else it }
        slice.clock.advance(Duration.ofMinutes(1))

        compare()
        assertEquals(2, readsOf("budget-household"))
        compare()
        assertEquals(2, readsOf("budget-household"))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-017"])
    @DisplayName("Step 1, BR-017 (the conservative reading of build-out phase C3): a Budget is read at the next Comparison also while a Rejected send to one of its Budget Accounts was not followed by a read, since a refusal can come after part of a write was stored; found, it is settled as Written and never sent again")
    fun aBudgetIsReadOnceAfterARejectedSend() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        compare()
        slice.mappings.move(checking, budgetAccountId("Health Savings"))
        slice.clock.advance(Duration.ofMinutes(5))
        val rejected = sent(bought, "Checking", SentRecordOutcome.Rejected, sentAt = slice.clock.instant())
        household(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")))
        slice.clock.advance(Duration.ofMinutes(1))

        compare()

        assertEquals(2, readsOf("budget-household"))
        assertEquals(SentRecordOutcome.Written, record(rejected.id).outcome)
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        compare()
        assertEquals(2, readsOf("budget-household"))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("Step 1, BR-019 (S-B-83): while a First Upload Matching is open the Comparison reads every Budget the Budget App lists, storing one Slussen holds no record of as not served with its Budget Accounts; once it is confirmed, such a Budget is not read any more")
    fun aFirstUploadMatchingReadsEveryListedBudget() = runTest {
        ready()
        checking()
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.NewInstallation, now.minus(Duration.ofHours(3)))
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(ExampleData.budgetsRead() + elsewhereBudget())

        compare()

        val stored = budget("Old Household")
        assertFalse(stored.served)
        assertEquals(listOf("Old Checking"), stored.budgetAccounts.map { it.name })
        assertEquals(1, readsOf("budget-old"))
        assertEquals(1, readsOf("budget-summer"))
        slice.firstUploadMatchingStore.checks.replaceAll { it.copy(confirmedAt = now) }
        compare()
        assertEquals(1, readsOf("budget-old"))
    }

    private fun elsewhereBudget() = BudgetRead("budget-old", "Old Household", USD, listOf(BudgetAccountRead("ba-old", "Old Checking", amount(0))))

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-003", "BR-019"])
    @DisplayName("W4-R1 item 5: an Import Identifier with Slussen's marker found in a Budget the restored data no longer maps makes its Bank Transaction Needs Review, never New")
    fun anUploadIntoABudgetNoLongerMappedIsFoundByFirstUploadMatching() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.RestoredBackup, now.minus(Duration.ofHours(3)))
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(ExampleData.budgetsRead() + elsewhereBudget())
        answers["budget-old"] = listOf(read("ynab-old", oct12, amount(-20), account = "ba-old", importIdentifier = identifier("TX-1")))

        compare()

        assertEquals(TransactionStatus.NeedsReview, status(bought))
        assertEquals(0, eligible(checking))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("BR-019 (S-B-70, W4-07): compared_at is filled by a Comparison that read every Budget the Budget App lists while a First Upload Matching is open; never by statuses given again from stored data, nor by a Comparison in which a Budget could not be read")
    fun comparedAtNeedsAReadOfEveryListedBudget() = runTest {
        ready()
        checking()
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.NewInstallation, now.minus(Duration.ofHours(3)))
        failing += "budget-care"
        compare()
        assertNull(slice.firstUploadMatchingStore.checks.single().comparedAt)

        givenAgain()
        assertNull(slice.firstUploadMatchingStore.checks.single().comparedAt)

        failing.clear()
        slice.clock.advance(Duration.ofMinutes(1))
        compare()
        assertEquals(slice.clock.instant(), slice.firstUploadMatchingStore.checks.single().comparedAt)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("BR-006 (W4-R1 item 6): while a First Upload Matching is open, a Bank Transaction that would be Match For Typed Entry is Needs Review; once it is confirmed, Match For Typed Entry again")
    fun aMatchForATypedEntryWaitsWhileFirstUploadMatchingIsOpen() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        household(read("ynab-typed", oct13, amount(-20)))
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.LastGoodCopy, now.minus(Duration.ofHours(3)))

        compare()
        assertEquals(TransactionStatus.NeedsReview, status(bought))
        assertEquals(0, eligible(checking))

        slice.firstUploadMatchingStore.checks.replaceAll { it.copy(confirmedAt = now) }
        compare()
        assertEquals(TransactionStatus.MatchForTypedEntry, status(bought))
    }

    // ---- BR-008 (S-B-67, W4-10): an Import of Slussen's own that no Bank Transaction holds --------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-008"])
    @DisplayName("BR-008 (S-B-67): a Bank Transaction resembling an Import of Slussen's own whose Import Identifier no Bank Transaction of its Bank Account and no Sent Record holds is Needs Review, never New; one whose Import Identifier another Bank Transaction holds is no reason")
    fun anImportOfSlussensOwnThatNoBankTransactionHoldsIsNeedsReview() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        val paid = stored(checking, "TX-2", oct13, amount(-35))
        val earlier = stored(checking, "TX-3", oct13, amount(-35))
        household(
            read("ynab-1", oct13, amount(-20), importIdentifier = identifier("EARLIER-INSTALLATION-1")),
            read("ynab-3", oct13, amount(-35), importIdentifier = identifier("TX-3")),
        )

        compare()

        assertEquals(TransactionStatus.NeedsReview, status(bought))
        assertEquals(TransactionStatus.New, status(paid))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(earlier))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-008"])
    @DisplayName("W4-10: a file history cut differently on a new installation: two identical transactions, sent from two files under other Import Identifiers, both imported again from one file, are each Needs Review, never New")
    fun aFileHistoryCutDifferentlyIsNeedsReview() = runTest {
        ready()
        val hsa = bankAccount("Kestrel HSA", "Checking", fileFormat = true)
        val first = stored(hsa, null, oct12, amount(-42))
        val second = stored(hsa, null, oct12, amount(-42))
        household(
            read("ynab-a", oct12, amount(-42), importIdentifier = identifier("FILE-ONE-LINE")),
            read("ynab-b", oct12, amount(-42), importIdentifier = identifier("FILE-TWO-LINE")),
        )
        // Two lines with a Stable Reference the new files derive: the other Import Identifiers of the same history.
        slice.importStatusStore.bankTransactions.replaceAll {
            if (it.id == first || it.id == second) it.copy(stableReference = "derived-${it.id}", referenceKind = StableReferenceKind.Derived) else it
        }

        compare()

        assertEquals(TransactionStatus.NeedsReview, status(first))
        assertEquals(TransactionStatus.NeedsReview, status(second))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-008", "BR-019"])
    @DisplayName("BR-008 (S-B-100): a Bank Account of a File Format whose G: key cannot be derived again, added on a new installation: its earlier Upload, under the Import Identifier of its earlier key, sits in a Budget this installation does not map; while First Upload Matching is open the Bank Transaction resembling it is Needs Review, never New")
    fun anEarlierUploadUnderAKeyNotDerivedAgainIsNeedsReviewWhereverItIs() = runTest {
        ready()
        val hsa = bankAccount("Harbor HSA", "Checking", fileFormat = true)
        val line = stored(hsa, null, oct12, amount(-42))
        val sourceKey = slice.plugins.fileFormats.single().sourceKey
        fun f(key: slussen.core.identity.IdentifierKey?) = ImportIdentifierProtocol.importIdentifier(
            ImportIdentifierInput.WithoutStableReference(key, sourceKey, oct12, amount(-42), "PLANTED-PAYEE", null, 1),
        )
        val ownKey = slice.connectionStore.bankAccountList.single { it.id == hsa }.importIdentifierKey
        slice.importStatusStore.bankTransactions.replaceAll { if (it.id == line) it.copy(importIdentifier = f(ownKey)) else it }
        val earlier = f(slussen.core.identity.IdentifierKeys.generated("0f8c2b6e-9a41-4d3c-8e57-2b9d6a1c4f80"))
        assertNotEquals(earlier, transaction(line).importIdentifier, "another key, another Import Identifier")
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.NewInstallation, now.minus(Duration.ofHours(3)))
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(ExampleData.budgetsRead() + elsewhereBudget())
        answers["budget-old"] = listOf(read("ynab-old", oct12, amount(-42), account = "ba-old", importIdentifier = earlier))

        compare()

        assertEquals(TransactionStatus.NeedsReview, status(line))
        assertEquals(0, eligible(hsa))
    }

    // ---- Transfers with Sent Records (UC-005 BR-005, BR-008, BR-009, BR-010; Q-07, Q-10) ----------------------------------

    /**
     * Kestrel Checking paid 500.00 to Reserve Savings on Oct 12, its Transfer Partner: a Lonely Transfer, uploaded as a
     * linked transfer whose counterpart "ynab-c" the Budget App created in Reserve Savings. Returns (the leg, its record).
     */
    private suspend fun uploadedLonelyTransfer(outcome: SentRecordOutcome = SentRecordOutcome.Written, counterpartRead: Boolean = true): Pair<Long, StoredSentRecord> {
        ready()
        val checking = checking()
        reserve()
        val leg = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        assertEquals(TransactionStatus.TransferLeg, status(leg))
        val record = sent(leg, "Checking", outcome, sentAt = slice.clock.instant(), asTransfer = true)
        slice.clock.advance(Duration.ofMinutes(1))
        if (counterpartRead) {
            household(
                read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve")),
                read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
            )
        }
        compare()
        return leg to record
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-017"])
    @DisplayName("BR-017, ADR-001 §4.2.3: the Transfer Counterpart of a linked send is recorded from the stored link with its Cleared state; the leg is Already In Budget App and its Transfer is kept as it is")
    fun aTransferCounterpartIsRecordedFromTheStoredLink() = runTest {
        val (leg, record) = uploadedLonelyTransfer()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(leg))
        val counterpart = slice.copyStore.transferCounterparts.single()
        assertEquals(record.id, counterpart.sentRecordId)
        assertEquals("ynab-c", counterpart.budgetAppReference)
        assertEquals(budgetAccountId("Reserve Savings"), counterpart.budgetAccountId)
        assertEquals(TransferCounterpartState.Uncleared, counterpart.state)
        assertNull(counterpart.settledByBankTransaction)
        assertNotNull(transaction(leg).transferId)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-005, BR-008: a Lonely Transfer whose Transfer Leg was uploaded as a linked transfer is never ended by its grace period: its Transfer is kept as it is")
    fun anUploadedLonelyTransferOutlivesItsGracePeriod() = runTest {
        val (leg, _) = uploadedLonelyTransfer()
        val transfer = transaction(leg).transferId
        slice.clock.advance(Duration.ofDays(20))

        compare()

        assertEquals(transfer, transaction(leg).transferId)
        assertEquals(1, slice.copyStore.transfers.size)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-010, UC-006 BR-010: the other side that arrives within the transfer pairing days joins the uploaded Transfer, is Arrived As Transfer Counterpart, is not eligible, and settles the counterpart")
    fun theOtherSideWithinThePairingDaysArrivesAsTransferCounterpart() = runTest {
        val (leg, _) = uploadedLonelyTransfer()
        val received = stored(slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        slice.clock.advance(Duration.ofMinutes(1))

        compare()

        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))
        assertEquals(transaction(leg).transferId, transaction(received).transferId)
        assertEquals(received, slice.copyStore.transferCounterparts.single().settledByBankTransaction)
        assertEquals(0, eligible(transaction(received).bankAccountId))
        assertTrue(slice.review.sheet(received)!!.locked)
        // The same from stored data alone.
        givenAgain()
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("Q-10, UC-005 BR-010 (W4-0 item 6): the other side of an uploaded Lonely Transfer that arrives after the pairing days, at any date, is Needs Review while the counterpart is not settled, never New")
    fun theLateOtherSideIsNeedsReviewAtAnyDate() = runTest {
        uploadedLonelyTransfer()
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        slice.clock.advance(Duration.ofDays(40))
        val late = stored(reserve, "TX-2", LocalDate.of(2026, 11, 22), amount(500), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))

        compare()

        assertEquals(TransactionStatus.NeedsReview, status(late))
        assertEquals(0, eligible(reserve))
        assertNull(slice.copyStore.transferCounterparts.single().settledByBankTransaction)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("S-B-71 as amended (W4-0 item 3): a linked send whose outcome is unknown counts for the side its Transfer names before any Transfer Counterpart is recorded: the late other side is Needs Review, never New")
    fun aLinkedSendCountsBeforeItsCounterpartIsRecorded() = runTest {
        val (leg, _) = uploadedLonelyTransfer(outcome = SentRecordOutcome.Unknown, counterpartRead = false)
        assertEquals(TransactionStatus.OutcomeUnknown, status(leg))
        assertTrue(slice.copyStore.transferCounterparts.isEmpty())
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        slice.clock.advance(Duration.ofDays(20))
        val late = stored(reserve, "TX-3", oct12.plusDays(20), amount(500), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))

        compare()

        assertEquals(TransactionStatus.NeedsReview, status(late))
        assertEquals(TransactionStatus.OutcomeUnknown, status(leg))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("S-B-71 as amended: the other side of a linked send whose outcome is unknown, dated within the pairing days, joins its Transfer and is Arrived As Transfer Counterpart, never New")
    fun theOtherSideOfAnUnknownLinkedSendArrivesAsTransferCounterpart() = runTest {
        uploadedLonelyTransfer(outcome = SentRecordOutcome.Unknown, counterpartRead = false)
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        val arrived = stored(reserve, "TX-2", oct14, amount(500), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))

        compare()

        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(arrived))
        assertEquals(0, eligible(reserve))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("W4-R1 item 2: after a First Upload Matching without any Sent Record, a Bank Transaction resembling a Transfer Counterpart that no Bank Transaction settled is Needs Review, never New")
    fun aTransferCounterpartWithoutASentRecordHoldsTheLateSide() = runTest {
        ready()
        checking()
        val reserve = reserve()
        household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("SENT-BEFORE-THE-RESTORE"), link = TransferLink("ynab-c", "ba-reserve")),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
        )
        val late = stored(reserve, "TX-2", oct14, amount(500))

        compare()

        assertEquals(TransactionStatus.NeedsReview, status(late))
        assertEquals(0, eligible(reserve))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-010, BR-009 (W4-02, S-B-65): when the Budget App deleted the leg sent as a linked transfer, that leg is Deleted In Budget App and offers Re-upload; the other Transfer Leg is Arrived As Transfer Counterpart while its counterpart is unchanged, and Transfer Counterpart Changed, for review, once the counterpart is gone")
    fun theOtherLegFollowsItsCounterpartAfterTheSentLegWasDeleted() = runTest {
        ready()
        val checking = checking()
        val reserve = reserve()
        val paid = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        val received = stored(reserve, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        compare()
        assertEquals(TransactionStatus.TransferLeg, status(paid))
        assertEquals(TransactionStatus.TransferLeg, status(received))
        sent(paid, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant(), asTransfer = true)
        slice.clock.advance(Duration.ofMinutes(1))
        household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve")),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
        )
        compare()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))

        household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve"), state = ReadState.Deleted),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
        )
        compare()
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(paid))
        assertEquals(listOf(ReviewChoice.ReUpload), slice.review.sheet(paid)!!.choices)
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))

        household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), state = ReadState.Deleted),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, state = ReadState.Deleted),
        )
        compare()
        assertEquals(TransactionStatus.TransferCounterpartChanged, status(received))
        assertEquals(TransferCounterpartState.ChangedInBudgetApp, slice.copyStore.transferCounterparts.single().state)
        assertEquals(listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer), slice.review.sheet(received)!!.choices)
        assertEquals(0, eligible(reserve))
        // The Transfer stays as it is (UC-005 BR-015).
        assertEquals(transaction(paid).transferId, transaction(received).transferId)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-009, ADR-001 §4.2.3: a counterpart whose amount is no longer the opposite of the leg's, or that lies in another Budget Account, is Changed In Budget App, and its arrived side Transfer Counterpart Changed")
    fun aCounterpartWithAnotherAmountOrBudgetAccountIsChanged() = runTest {
        val (_, _) = uploadedLonelyTransfer()
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        val received = stored(reserve, "TX-2", oct13, amount(500), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))
        household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve")),
            read("ynab-c", oct12, amount(450), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
        )

        compare()

        assertEquals(TransferCounterpartState.ChangedInBudgetApp, slice.copyStore.transferCounterparts.single().state)
        assertEquals(TransactionStatus.TransferCounterpartChanged, status(received))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("Q-07 (W4-02): a Bank Transaction uploaded as an ordinary transaction while it was a Transfer Leg of no Transfer never becomes one: its other side that arrives later is an ordinary Bank Transaction, New")
    fun aSideAlreadyWrittenAsOrdinaryIsNoTransferLeg() = runTest {
        ready()
        val checking = checking()
        val reserve = reserve()
        val paid = stored(checking, "TX-1", oct12, amount(-500), payee = "PLANTED-PAYEE")
        compare()
        assertEquals(TransactionStatus.New, status(paid))
        sent(paid, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant())
        household(read("ynab-1", oct12, amount(-500), importIdentifier = identifier("TX-1")))
        val received = stored(reserve, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        slice.clock.advance(Duration.ofMinutes(1))

        compare()

        assertNull(transaction(paid).transferId)
        assertNull(transaction(received).transferId)
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.New, status(received))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-014"])
    @DisplayName("W2-0 item 9, UC-005 BR-015: retiring the Bank Account of the other side of an uploaded Lonely Transfer dissolves nothing: the Transfer is kept with its leg, nothing becomes eligible, and restoring the Bank Account brings back the same Transfer")
    fun retiringASideOfAnUploadedTransferDissolvesNothing() = runTest {
        val (leg, _) = uploadedLonelyTransfer()
        val transfer = transaction(leg).transferId
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id

        slice.connectionStore.bankAccountList.replaceAll { if (it.id == reserve) it.copy(retired = true) else it }
        givenAgain()
        assertEquals(transfer, transaction(leg).transferId)
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(leg))
        assertEquals(0, eligible(transaction(leg).bankAccountId))

        slice.connectionStore.bankAccountList.replaceAll { if (it.id == reserve) it.copy(retired = false) else it }
        givenAgain()
        assertEquals(transfer, transaction(leg).transferId)
        assertEquals(1, slice.copyStore.transfers.size)
    }

    // ---- The review of phase C3 ---------------------------------------------------------------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-003", "BR-019"])
    @DisplayName("BR-019 (S-B-88, review C3 item 1): while a First Upload Matching is open, a Budget Account the Budget App lists in a Budget Slussen holds, which the stored data lacks, is stored, not mapped: a transaction written into it after the backup is found, and the Bank Transaction a restore mapped back to an older Budget Account is not New")
    fun aFirstUploadMatchingStoresTheBudgetAccountsTheStoredDataLacks() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.RestoredBackup, now.minus(Duration.ofHours(3)))
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(
            ExampleData.budgetsRead().map { budget ->
                if (budget.reference == "budget-household") budget.copy(budgetAccounts = budget.budgetAccounts + BudgetAccountRead("ba-new", "New Checking", amount(0))) else budget
            },
        )
        household(read("ynab-1", oct12, amount(-20), account = "ba-new", importIdentifier = identifier("TX-1")))

        compare()

        assertNotEquals(TransactionStatus.New, status(bought))
        assertEquals(0, eligible(checking))
        val stored = budget("Household")
        assertTrue(stored.served)
        assertTrue(stored.budgetAccounts.any { it.budgetAppReference == "ba-new" })
        assertTrue(slice.connectionStore.bankAccountList.none { it.mapping?.budgetAccountId == budgetAccountId("New Checking") })
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A4: Review Decision No Longer Holds", businessRules = ["BR-003", "BR-009"])
    @DisplayName("A4, UC-004 BR-006 (S-B-89): an Import Anyway that keeps no Budget App Transaction, as one restored from a backup, no longer holds once the Bank Transaction's Import Identifier is held only in another Budget Account: Decision No Longer Holds, never New")
    fun aRestoredImportAnywayNoLongerHoldsAgainstAnIdentifierHeldElsewhere() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        slice.copyStore.reviewDecisions += StoredReviewDecision(bought, ReviewChoice.ImportAnyway, null, now.minus(Duration.ofDays(2)))
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.RestoredBackup, now.minus(Duration.ofDays(1)))
        household(read("ynab-1", oct12, amount(-20), account = "ba-reserve", importIdentifier = identifier("TX-1")))

        compare()

        assertEquals(TransactionStatus.DecisionNoLongerHolds, status(bought))
        assertEquals(0, eligible(checking))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A4: Review Decision No Longer Holds", businessRules = ["BR-008"])
    @DisplayName("A4, UC-004 BR-006 (S-B-89): an Import Anyway taken against S-B-67's reason keeps the Budget App Transaction it rests on and still holds: New")
    fun anImportAnywayTakenOnTheReasonItselfHolds() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.NewInstallation, now.minus(Duration.ofDays(1)))
        household(read("ynab-1", oct13, amount(-20), importIdentifier = identifier("EARLIER-INSTALLATION-1")))
        compare()
        assertEquals(TransactionStatus.NeedsReview, status(bought))

        slice.review.decide(bought, ReviewChoice.ImportAnyway)
        compare()

        assertEquals(TransactionStatus.New, status(bought))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A4: Review Decision No Longer Holds", businessRules = ["BR-001"])
    @DisplayName("A4, UC-004 BR-006 (S-B-89): an Import Anyway that keeps no Budget App Transaction, as one restored from a backup, no longer holds once the Bank Transaction could be the late other side of an uploaded Transfer")
    fun aRestoredImportAnywayNoLongerHoldsAgainstALateSide() = runTest {
        uploadedLonelyTransfer()
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        slice.clock.advance(Duration.ofDays(40))
        val late = stored(reserve, "TX-2", LocalDate.of(2026, 11, 22), amount(500), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))
        slice.copyStore.reviewDecisions += StoredReviewDecision(late, ReviewChoice.ImportAnyway, null, slice.clock.instant().minus(Duration.ofDays(2)))
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.LastGoodCopy, slice.clock.instant().minus(Duration.ofDays(1)))

        compare()

        assertEquals(TransactionStatus.DecisionNoLongerHolds, status(late))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004"])
    @DisplayName("BR-004 (review C3 item 10): a Written send whose sent_at is empty is never taken as confirmed by a read: Already In Budget App, never Deleted, and its Budget is read at every Comparison")
    fun aSendWithoutSentAtIsNeverConfirmed() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        slice.copyStore.sentRecords += StoredSentRecord(bought, budgetAccountId("Checking"), sentAsTransfer = false, outcome = SentRecordOutcome.Written, id = 900)
        slice.mappings.remove(checking, confirmed = SentThrough(1, 0))
        slice.clock.advance(Duration.ofMinutes(1))

        compare()
        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertEquals(2, readsOf("budget-household"))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A1: Budget App Cannot Be Read", businessRules = ["BR-017"])
    @DisplayName("Step 1, UC-008 BR-006 (S-B-88, review C3 item 6): a stored Budget the Budget App no longer lists is not read; its Budget Accounts count as not listed, so an unsettled send in it cannot be retried (UC-004 A13); the import status says that the Budget is no longer in the Budget App")
    fun aBudgetNoLongerListedIsNotReadAndItsSendsCannotBeRetried() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Unknown)
        compare()
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(ExampleData.budgetsRead().filterNot { it.reference == "budget-household" })

        compare()

        assertEquals(1, readsOf("budget-household"))
        assertTrue(slice.review.sheet(bought)!!.cannotBeRetried)
        val blocked = slice.status.workspace(budget("Household").id).summary.blocked
        assertTrue(blocked.any { it.reason == slussen.core.status.BlockedReason.BudgetNoLongerInBudgetApp }, "$blocked")
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-005, BR-010 (review C3 item 8, item 10): the judgment of a Transfer does not depend on the order of the Budgets a conclusion covers: the other side joins the uploaded Lonely Transfer whose leg is now compared in another Budget, in either order")
    fun theJudgmentOfATransferDoesNotDependOnTheOrderOfBudgets() = runTest {
        val (leg, _) = uploadedLonelyTransfer()
        val checking = transaction(leg).bankAccountId
        assertEquals(MoveOutcome.Stored(statusesGiven = true), slice.mappings.move(checking, budgetAccountId("Health Savings"), confirmed = SentThrough(1, 0)))
        compare()
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        val arrived = stored(reserve, "TX-2", oct13, amount(500), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))
        slice.clock.advance(Duration.ofMinutes(1))
        compare()
        // The stored data as it is before a conclusion joins the arrived side, which the Comparison above did.
        slice.importStatusStore.bankTransactions.replaceAll { if (it.id == arrived) it.copy(transferId = null) else it }
        val ids = slice.connectionStore.budgets().filter { it.lastReadAt != null }.map { it.id }.toSet()
        val data = slice.copyStore.comparisonDataOf(ids)
        val windows = ComparisonWindows.of(slice.settings.current(), ExampleData.MATCHING_DATE_WINDOW_DAYS, LocalDate.of(2026, 10, 15), CashPositionMoves.NONE)

        val forwards = ComparisonRules.conclude(data, windows)
        val backwards = ComparisonRules.conclude(data.copy(budgets = data.budgets.reversed()), windows)

        assertEquals(forwards.statuses, backwards.statuses)
        assertEquals(forwards.joins, backwards.joins)
        assertEquals(forwards.transfers, backwards.transfers)
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, forwards.statuses[arrived])
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-004", "BR-019", "BR-021"])
    @DisplayName("ADR-007 §3a (review C3 item 8): statuses given again from stored data equal the Comparison's for every rule with a Sent Record: a send not confirmed by a read, a moved mapping, a Transfer Counterpart and the side it settles, a late side, a Re-upload, and a First Upload Matching open")
    fun statusesGivenAgainEqualTheComparisonsForEveryRule() = runTest {
        val (leg, _) = uploadedLonelyTransfer()
        slice.clock.advance(Duration.ofDays(20))
        val nov1 = oct12.plusDays(20)
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        val late = stored(reserve, "TX-3", nov1, amount(500), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))
        val joint = bankAccount("Kestrel Joint", "Rewards Card")
        val unconfirmed = stored(joint, "TX-4", nov1, amount(-30), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))
        val deleted = stored(joint, "TX-5", nov1, amount(-31), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))
        val moved = stored(joint, "TX-6", nov1, amount(-32), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))
        sent(unconfirmed, "Rewards Card", SentRecordOutcome.Written, sentAt = slice.clock.instant().plus(Duration.ofMinutes(30)))
        sent(deleted, "Rewards Card", SentRecordOutcome.Written, sentAt = slice.clock.instant().minus(Duration.ofMinutes(4)))
        sent(moved, "Health Savings", SentRecordOutcome.Unknown, sentAt = slice.clock.instant().minus(Duration.ofMinutes(4)))
        slice.copyStore.reviewDecisions += StoredReviewDecision(deleted, ReviewChoice.ReUpload, null, slice.clock.instant())
        // A Bank Account mapped nowhere whose unknown send names Care Fund, which is not served: compared there alone (BR-021).
        val old = bankAccount("Kestrel Old", null)
        val orphan = stored(old, "TX-7", nov1, amount(-33), firstSeenAt = slice.clock.instant().minus(Duration.ofMinutes(5)))
        sent(orphan, "Health Savings", SentRecordOutcome.Unknown, sentAt = slice.clock.instant().minus(Duration.ofMinutes(4)))
        slice.connectionStore.budgetList.replaceAll { if (it.name == "Care Fund") it.copy(served = false) else it }
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.NewInstallation, now.minus(Duration.ofDays(1)))
        household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve")),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
            read("ynab-5", nov1, amount(-31), account = "ba-rewards", importIdentifier = identifier("TX-5"), state = ReadState.Deleted),
        )
        slice.clock.advance(Duration.ofMinutes(1))
        compare()
        val ids = listOf(leg, late, unconfirmed, deleted, moved, orphan)
        val compared = ids.associateWith { status(it) }
        val records = slice.copyStore.sentRecords.toList()
        val counterparts = slice.copyStore.transferCounterparts.toList()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, compared[leg])
        assertEquals(TransactionStatus.NeedsReview, compared[late])
        assertEquals(TransactionStatus.AlreadyInBudgetApp, compared[unconfirmed])
        assertEquals(TransactionStatus.New, compared[deleted])
        assertEquals(TransactionStatus.OutcomeUnknown, compared[moved])
        assertEquals(TransactionStatus.OutcomeUnknown, compared[orphan])
        assertEquals(1, counterparts.size)
        // Every status from stored data alone, from none stored.
        slice.importStatusStore.bankTransactions.replaceAll { it.copy(status = null) }

        givenAgain()

        assertEquals(compared, ids.associateWith { status(it) })
        assertEquals(records, slice.copyStore.sentRecords.toList())
        assertEquals(counterparts, slice.copyStore.transferCounterparts.toList())
    }

    // ---- S-B-88 to S-B-101 ---------------------------------------------------------------------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-003", "BR-017"])
    @DisplayName("BR-017 (S-B-90, audit finding 2): a send whose Import Identifier a present transaction holds in another Budget Account (moved there by hand) is settled as Written there: Already In Budget App, never retried and never Deleted")
    fun aSendMovedByHandIsSettledWhereItNowIs() = runTest {
        ready()
        val checking = checking()
        val unknown = stored(checking, "TX-1", oct12, amount(-20))
        val written = stored(checking, "TX-2", oct13, amount(-30))
        val first = sent(unknown, "Checking", SentRecordOutcome.Unknown)
        val second = sent(written, "Checking", SentRecordOutcome.Written)
        household(
            read("ynab-1", oct12, amount(-20), account = "ba-reserve", importIdentifier = identifier("TX-1")),
            read("ynab-2", oct13, amount(-30), account = "ba-reserve", importIdentifier = identifier("TX-2")),
        )

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(unknown))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(written))
        assertEquals(first.copy(outcome = SentRecordOutcome.Written, budgetAppReference = "ynab-1", budgetAccountId = budgetAccountId("Reserve Savings")), record(first.id))
        assertEquals(budgetAccountId("Reserve Savings"), record(second.id).budgetAccountId)
        compare()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(written))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-009 (S-B-92, audit finding 4): the other side of a linked send concluded Deleted In Budget App with no Transfer Counterpart ever known is Transfer Counterpart Changed, which the Operator can decide, never Arrived As Transfer Counterpart")
    fun theOtherSideOfADeletedLinkedSendWithoutACounterpartIsChanged() = runTest {
        ready()
        val checking = checking()
        val reserve = reserve()
        val paid = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        val received = stored(reserve, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        compare()
        sent(paid, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant(), asTransfer = true)
        slice.clock.advance(Duration.ofMinutes(1))
        household(read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), state = ReadState.Deleted))

        compare()

        assertEquals(TransactionStatus.DeletedInBudgetApp, status(paid))
        assertEquals(TransactionStatus.TransferCounterpartChanged, status(received))
        assertTrue(slice.copyStore.transferCounterparts.isEmpty())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-014", "BR-017"])
    @DisplayName("BR-014 (S-B-94, audit finding 7): an unsettled send dated before the Upload Window is Outcome Unknown and its retry is decided whatever the window: retried by a Budget App that refuses a reused Import Identifier")
    fun anUnsettledSendIsRetriedWhateverTheWindow() = runTest {
        ready()
        val checking = checking()
        val old = stored(checking, "TX-1", LocalDate.of(2026, 9, 1), amount(-20))
        sent(old, "Checking", SentRecordOutcome.Unknown)

        compare()

        assertEquals(TransactionStatus.OutcomeUnknown, status(old))
        val data = slice.copyStore.comparisonDataOf(setOf(budget("Household").id))
        assertEquals(UnknownRetry.Retried, SentRecords.unknownRetry(old, data, refusesReusedImportIdentifier = true))
        assertEquals(UnknownRetry.WaitsForDecision, SentRecords.unknownRetry(old, data, refusesReusedImportIdentifier = false))
        // Review of C3's third round, item 7: dated also before the Start Date, it stays Outcome Unknown and waits for nothing but its retry.
        slice.connectionStore.bankAccountList.replaceAll { if (it.id == checking) it.copy(startDate = LocalDate.of(2026, 10, 1)) else it }
        slice.clock.advance(Duration.ofMinutes(1))
        compare()
        assertEquals(TransactionStatus.OutcomeUnknown, status(old))
        assertEquals(UnknownRetry.Retried, SentRecords.unknownRetry(old, slice.copyStore.comparisonDataOf(setOf(budget("Household").id)), refusesReusedImportIdentifier = true))
        assertTrue(slice.review.sheet(old)!!.choices.isEmpty())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-017"])
    @DisplayName("BR-017 (S-B-90 as amended after the review of C3's third round, item 3): a send is never settled on the Budget App Transaction its Bank Transaction's Import Anyway keeps; it stays unsettled")
    fun aSendIsNotSettledOnTheTransactionItsImportAnywayKeeps() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        household(read("ynab-9", oct12, amount(-20), account = "ba-reserve", importIdentifier = identifier("TX-1")))
        compare()
        assertEquals(ReviewOutcome.Stored(ReviewChoice.ImportAnyway, TransactionStatus.New), slice.review.decide(bought, ReviewChoice.ImportAnyway))
        val lost = sent(bought, "Checking", SentRecordOutcome.Unknown, sentAt = slice.clock.instant())
        slice.clock.advance(Duration.ofMinutes(1))

        compare()

        assertEquals(lost, record(lost.id))
        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-017"])
    @DisplayName("BR-017 (S-B-90 as amended after the review of C3's third round, item 3): a send is never settled onto a Budget Account and Import Identifier another Sent Record holds; it stays unsettled and O-5 does not fail")
    fun aSendIsNotSettledOntoAnotherSentRecordsIdentifier() = runTest {
        ready()
        val checking = checking()
        val reserve = reserve()
        val mine = stored(checking, "TX-1", oct12, amount(-20))
        val theirs = stored(reserve, "TX-1", oct12, amount(-20))
        assertEquals(transaction(mine).importIdentifier, transaction(theirs).importIdentifier)
        sent(theirs, "Reserve Savings", SentRecordOutcome.Written, budgetAppReference = "ynab-r")
        val lost = sent(mine, "Checking", SentRecordOutcome.Unknown)
        household(read("ynab-r", oct12, amount(-20), account = "ba-reserve", importIdentifier = identifier("TX-1")))

        compare()

        assertEquals(lost, record(lost.id))
        assertEquals(TransactionStatus.OutcomeUnknown, status(mine))
        compare()
        assertEquals(lost, record(lost.id))
    }

    // ---- The one engine: the same status from the same stored data (ADR-007 §3a) --------------------------------------

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("ADR-007 §3a: statuses given again from stored data give every Bank Transaction with a Sent Record the status the Comparison that read the Budget App gave it")
    fun statusesGivenAgainEqualTheComparisons() = runTest {
        ready()
        val checking = checking()
        val ids = listOf(
            SentRecordOutcome.Written to ReadState.Present,
            SentRecordOutcome.Written to ReadState.Deleted,
            SentRecordOutcome.AlreadyPresent to ReadState.Merged("ynab-typed"),
            SentRecordOutcome.Unknown to null,
            SentRecordOutcome.NotYetKnown to null,
            SentRecordOutcome.Rejected to null,
        ).mapIndexed { index, (outcome, state) ->
            val id = stored(checking, "TX-$index", oct12, amount(-10L - index))
            sent(id, "Checking", outcome)
            state?.let { id to read("ynab-$index", oct12, amount(-10L - index), importIdentifier = identifier("TX-$index"), state = it) } ?: (id to null)
        }
        household(*(ids.mapNotNull { it.second } + read("ynab-typed", oct12, amount(-99))).toTypedArray())
        compare()
        val compared = ids.associate { (id, _) -> id to status(id) }
        assertEquals(
            listOf(
                TransactionStatus.AlreadyInBudgetApp, TransactionStatus.DeletedInBudgetApp, TransactionStatus.MergedInBudgetApp,
                TransactionStatus.OutcomeUnknown, TransactionStatus.OutcomeUnknown, TransactionStatus.New,
            ),
            compared.values.toList(),
        )

        givenAgain()

        assertEquals(compared, ids.associate { (id, _) -> id to status(id) })
        assertNotEquals(0, slice.copyStore.sentRecords.size)
    }

    // ---- The audit A1's findings (S-B-122 to S-B-124) ------------------------------------------------------------------

    private fun copyState(reference: String) = slice.copyStore.copy.single { it.budgetAppReference == reference }.state

    /** The next read of every Budget is a first read (no cursor), as after a longer fetch period or a restored backup. */
    private fun nextReadIsAFirstRead() {
        slice.copyStore.cursors.clear()
        slice.clock.advance(Duration.ofMinutes(1))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004"])
    @DisplayName("BR-004 (S-B-122): a first read that leaves out an import and returns the typed entry that names it as its match, pending or approved, keeps the import: its Bank Transaction stays Already In Budget App and no Re-upload is offered")
    fun aFirstReadKeepsTheImportAReturnedTransactionNamesAsItsMatch() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Written)
        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1"), matched = "ynab-typed"),
            read("ynab-typed", oct13, amount(-20), matched = "ynab-1"),
        )
        compare()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))

        listOf(false, true).forEach { approved ->
            household(read("ynab-typed", oct13, amount(-20), matched = "ynab-1").copy(approved = approved))
            nextReadIsAFirstRead()

            compare()

            assertEquals(BudgetAppTransactionState.Present, copyState("ynab-1"), "approved $approved")
            assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought), "approved $approved")
            assertTrue(slice.review.sheet(bought)!!.choices.isEmpty(), "approved $approved")
        }
        assertEquals(0, eligible(checking))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004"])
    @DisplayName("BR-004 (S-B-122): a first read that leaves out both sides of a linked transfer matched to a typed one keeps both: neither side can be uploaded again")
    fun aFirstReadKeepsBothSidesOfAMatchedLinkedTransfer() = runTest {
        ready()
        val checking = checking()
        val reserve = reserve()
        val paid = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        val received = stored(reserve, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        compare()
        sent(paid, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant(), asTransfer = true)
        slice.clock.advance(Duration.ofMinutes(1))
        val typedPaid = read("ynab-tp", oct12, amount(-500), entry = EntryKind.TransferSide, link = TransferLink("ynab-tr", "ba-reserve"), matched = "ynab-l")
        val typedReceived = read("ynab-tr", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-tp", "ba-checking"))
        household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve")),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
            typedPaid,
            typedReceived,
        )
        compare()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))

        household(typedPaid, typedReceived)
        nextReadIsAFirstRead()
        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))
        assertEquals(BudgetAppTransactionState.Present, copyState("ynab-c"))
        assertEquals(TransferCounterpartState.Uncleared, slice.copyStore.transferCounterparts.single().state)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-003", "BR-004"])
    @DisplayName("BR-004 (S-B-122): what a first read leaves out is still taken as deleted when no returned transaction names it, when the one that names it is itself deleted, and, with the send Already In Budget App, when the one that names it holds its Import Identifier")
    fun aFirstReadStillTakesAsDeletedWhatNothingStandsFor() = runTest {
        ready()
        val checking = checking()
        val alone = stored(checking, "TX-1", oct12, amount(-20))
        val namedByADeletion = stored(checking, "TX-2", oct12, amount(-30))
        val takenOver = stored(checking, "TX-3", oct12, amount(-40))
        listOf(alone, namedByADeletion, takenOver).forEach { sent(it, "Checking", SentRecordOutcome.Written) }
        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")),
            read("ynab-2", oct12, amount(-30), importIdentifier = identifier("TX-2")),
            read("ynab-3", oct12, amount(-40), importIdentifier = identifier("TX-3")),
        )
        compare()

        household(
            read("ynab-other", oct12, amount(-20)),
            read("ynab-gone", oct12, amount(-30), state = ReadState.Deleted, matched = "ynab-2"),
            read("ynab-typed", oct12, amount(-40), importIdentifier = identifier("TX-3"), matched = "ynab-3"),
        )
        nextReadIsAFirstRead()
        compare()

        assertEquals(listOf(BudgetAppTransactionState.Deleted, BudgetAppTransactionState.Deleted, BudgetAppTransactionState.Deleted), listOf("ynab-1", "ynab-2", "ynab-3").map { copyState(it) })
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(alone))
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(namedByADeletion))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(takenOver))
    }

    @ParameterizedTest(name = "the other side {0}")
    @ValueSource(strings = ["deleted", "not returned"])
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-009 (S-B-123): a linked transfer unlinked in the Budget App before Slussen read its link, so that no Transfer Counterpart was ever recorded: its other side is Transfer Counterpart Changed, which the Operator can decide, never Arrived As Transfer Counterpart")
    fun aTransferUnlinkedBeforeItsLinkWasReadIsChanged(otherSide: String) = runTest {
        ready()
        val checking = checking()
        val reserve = reserve()
        val paid = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        val received = stored(reserve, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        compare()
        sent(paid, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant(), asTransfer = true)
        // Statuses given from a copy older than the send conclude nothing yet.
        givenAgain()
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))
        slice.clock.advance(Duration.ofMinutes(1))
        household(
            *listOfNotNull(
                read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1")),
                read("ynab-c", oct12, amount(500), account = "ba-reserve", state = ReadState.Deleted).takeIf { otherSide == "deleted" },
            ).toTypedArray(),
        )

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.TransferCounterpartChanged, status(received))
        assertEquals(listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer), slice.review.sheet(received)!!.choices)
        assertEquals(ReviewOutcome.Stored(ReviewChoice.ImportAnyway, TransactionStatus.New), slice.review.decide(received, ReviewChoice.ImportAnyway))
        assertEquals(1, eligible(reserve))
    }

    /** What YNAB holds of a linked send it matched to a transfer typed by hand (E-10 (31)): the import has no link, the typed one keeps both sides. */
    private fun matchedToATypedTransfer(typedOn: LocalDate = oct12) = arrayOf(
        read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), matched = "ynab-tp"),
        read("ynab-tp", typedOn, amount(-500), entry = EntryKind.TransferSide, link = TransferLink("ynab-tr", "ba-reserve"), matched = "ynab-l"),
        read("ynab-tr", typedOn, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-tp", "ba-checking")),
    )

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-009 (S-B-127): a linked send matched to a transfer typed by hand has no link of its own and is not taken as unlinked: its other side stays Arrived As Transfer Counterpart and is never offered for Upload, after a read by cursor and after a first read")
    fun aLinkedSendMatchedToATypedTransferIsNotUnlinked() = runTest {
        ready()
        val checking = checking()
        val reserve = reserve()
        val paid = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        val received = stored(reserve, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        compare()
        sent(paid, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant(), asTransfer = true)
        slice.clock.advance(Duration.ofMinutes(1))
        household(*matchedToATypedTransfer())
        compare()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))

        household(*matchedToATypedTransfer().drop(1).toTypedArray())
        nextReadIsAFirstRead()
        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))
        assertEquals(0, eligible(reserve))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-009, BR-010 (S-B-127): the late side of a linked send matched to a transfer typed by hand stays Needs Review, never eligible, also after the Operator moved the typed transfer beyond the Matching Date Window, changed its amount, or deleted the import and kept the typed one; without the typed one it is judged like any other")
    fun aLateSideOfASendMatchedToATypedTransferStaysNeedsReview() = runTest {
        uploadedLonelyTransfer(counterpartRead = false)
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        slice.clock.advance(Duration.ofDays(5))
        household(*matchedToATypedTransfer())
        val late = stored(reserve, "TX-2", LocalDate.of(2026, 10, 19), amount(500), firstSeenAt = slice.clock.instant())
        compare()
        assertEquals(TransactionStatus.NeedsReview, status(late))
        assertEquals(0, eligible(reserve))
        // S-B-128: the typed transfer's other side can be named, as a Transfer Counterpart can.
        assertTrue(ReviewChoice.AlreadyPresent in slice.review.sheet(late)!!.choices)

        val matched = matchedToATypedTransfer()
        val later = mapOf(
            "moved" to matchedToATypedTransfer(typedOn = LocalDate.of(2026, 10, 1)),
            "another amount" to arrayOf(matched[0], matched[1].copy(amount = amount(-510)), matched[2].copy(amount = amount(510))),
            "the import deleted" to arrayOf(matched[0].copy(state = ReadState.Deleted), matched[1], matched[2]),
            "the import deleted, the match named no more" to
                arrayOf(matched[0].copy(state = ReadState.Deleted, matchedReference = null), matched[1].copy(matchedReference = null), matched[2]),
        )
        later.forEach { (how, answers) ->
            household(*answers)
            compare()
            assertEquals(TransactionStatus.NeedsReview, status(late), how)
            assertEquals(0, eligible(reserve), how)
        }

        household(matched[0], matched[1].copy(state = ReadState.Deleted), matched[2].copy(state = ReadState.Deleted))
        compare()
        assertEquals(TransactionStatus.New, status(late))
    }

    /** Kestrel Checking's -500.00 sent as a linked transfer whose received side has arrived in Kestrel Reserve: (sent leg, received leg). */
    private suspend fun sentPair(budgetAppReference: String? = "ynab-l"): Pair<Long, Long> {
        ready()
        val checking = checking()
        val reserve = reserve()
        val paid = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        val received = stored(reserve, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        compare()
        sent(paid, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant(), asTransfer = true, budgetAppReference = budgetAppReference)
        slice.clock.advance(Duration.ofMinutes(1))
        return paid to received
    }

    @ParameterizedTest(name = "the typed transfer {0}")
    @ValueSource(strings = ["moved beyond the Matching Date Window", "given another amount"])
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-020"])
    @DisplayName("UC-005 BR-009 (S-B-128): the stored match, not the date or the amount, tells that a linked send was matched to a typed transfer: after the Operator moved the typed one or changed its amount the received side stays Arrived As Transfer Counterpart, with no Import Anyway")
    fun aMatchedSendStaysMatchedWhateverTheTypedTransferSays(how: String) = runTest {
        val (paid, received) = sentPair()
        val matched = matchedToATypedTransfer()
        household(
            *if (how.startsWith("moved")) {
                matchedToATypedTransfer(typedOn = LocalDate.of(2026, 9, 1))
            } else {
                arrayOf(matched[0], matched[1].copy(amount = amount(-510)), matched[2].copy(amount = amount(510)))
            },
        )

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))
        assertTrue(slice.review.sheet(received)!!.choices.isEmpty())
        // The typed transfer's other side is the Operator's own: never recorded as a Transfer Counterpart, so never cleared.
        assertTrue(slice.copyStore.transferCounterparts.isEmpty())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-020"])
    @DisplayName("UC-005 BR-009 (S-B-128): a linked send really unlinked is recognised beside a typed transfer of the same amount and date that no match joins to it: its other side is Transfer Counterpart Changed, which the Operator can decide")
    fun anUnlinkedSendBesideAnUnrelatedTypedTransferIsChanged() = runTest {
        val (paid, received) = sentPair()
        household(*matchedToATypedTransfer().map { it.copy(matchedReference = null) }.toTypedArray())

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.TransferCounterpartChanged, status(received))
        assertTrue(ReviewChoice.ImportAnyway in slice.review.sheet(received)!!.choices)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-009 (S-B-128): a linked send without a link that names a match the copy does not hold is not taken as unlinked: its other side is never offered for Upload")
    fun aMatchTheCopyDoesNotHoldIsStillAMatch() = runTest {
        val (_, received) = sentPair()
        household(matchedToATypedTransfer()[0])

        compare()

        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004", "BR-020"])
    @DisplayName("BR-004 (S-B-128): a send the copy never held, because the read after the Upload failed, is Already In Budget App and never Deleted In Budget App when the first read that follows returns only the typed entry that names it as its match; one that nothing names is Deleted In Budget App")
    fun aSendTheCopyNeverHeldIsNotDeletedWhileATypedEntryNamesIt() = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        val gone = stored(checking, "TX-2", oct12, amount(-30))
        sent(bought, "Checking", SentRecordOutcome.Written, budgetAppReference = "ynab-1")
        sent(gone, "Checking", SentRecordOutcome.Written, budgetAppReference = "ynab-2")
        household(read("ynab-typed", oct13, amount(-20), matched = "ynab-1"))

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertTrue(slice.review.sheet(bought)!!.choices.isEmpty())
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(gone))

        // The Operator deletes the typed entry too: now nothing holds the send.
        household(read("ynab-typed", oct13, amount(-20), state = ReadState.Deleted))
        slice.clock.advance(Duration.ofMinutes(1))
        compare()
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(bought))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-004"])
    @DisplayName("UC-005 BR-009 (S-B-128): the received side of a linked send the copy never held is Arrived As Transfer Counterpart, not Changed, while the typed transfer names the send as its match")
    fun theOtherSideOfASendTheCopyNeverHeldIsNotChanged() = runTest {
        val (paid, received) = sentPair()
        household(*matchedToATypedTransfer().drop(1).toTypedArray())
        nextReadIsAFirstRead()

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))
    }

    @ParameterizedTest(name = "named by {0}")
    @ValueSource(strings = ["both", "the typed entry alone", "the import alone"])
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004", "BR-020"])
    @DisplayName("BR-004 (S-B-128): a first read whose read period starts between the typed entry and the import it is matched to, so that it returns neither, keeps the import through the match stored with either of them")
    fun aMatchDatedBeforeTheReadPeriodKeepsTheImport(namedBy: String) = runTest {
        ready()
        val checking = checking()
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Written, budgetAppReference = "ynab-1")
        household(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1"), matched = "ynab-typed".takeIf { namedBy != "the typed entry alone" }),
            read("ynab-typed", LocalDate.of(2026, 1, 5), amount(-20), matched = "ynab-1".takeIf { namedBy != "the import alone" }),
        )
        compare()

        household()
        nextReadIsAFirstRead()
        compare()

        assertEquals(BudgetAppTransactionState.Present, copyState("ynab-1"))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-010 (S-B-128): the late side of a matched send is settled by Already Present on the typed transfer's other side, and stays so at the next Comparison")
    fun aLateSideOfAMatchedSendIsSettledByTheTypedTransfer() = runTest {
        uploadedLonelyTransfer(counterpartRead = false)
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        slice.clock.advance(Duration.ofDays(5))
        household(*matchedToATypedTransfer())
        val late = stored(reserve, "TX-2", LocalDate.of(2026, 10, 19), amount(500), firstSeenAt = slice.clock.instant())
        compare()
        assertEquals(ReviewOutcome.Stored(ReviewChoice.AlreadyPresent, TransactionStatus.AlreadyInBudgetApp), slice.review.decide(late, ReviewChoice.AlreadyPresent, "ynab-tr"))
        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(late))
        assertTrue(slice.copyStore.transferCounterparts.isEmpty())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-003"])
    @DisplayName("UC-005 BR-009 (S-B-127): when the import and the typed leg that took its Import Identifier are both present, the linked one stands for the send: its other side is Arrived As Transfer Counterpart, not unlinked")
    fun theLinkedHolderOfTheImportIdentifierStandsForTheSend() = runTest {
        ready()
        val checking = checking()
        val reserve = reserve()
        val paid = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        val received = stored(reserve, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        compare()
        sent(paid, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant(), asTransfer = true)
        slice.clock.advance(Duration.ofMinutes(1))
        val matched = matchedToATypedTransfer()
        household(matched[0], matched[1].copy(importIdentifier = identifier("TX-1")), matched[2])

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))
    }

    /** The answers after the uploaded Lonely Transfer of [uploadedLonelyTransfer] was unlinked, or deleted, in the Budget App. */
    private fun counterpartGone(how: String) = when (how) {
        "unlinked" -> household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1")),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", state = ReadState.Deleted),
        )
        "deleted" -> household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), state = ReadState.Deleted),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", state = ReadState.Deleted),
        )
        else -> household(read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1")))
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["unlinked", "deleted", "never recorded"])
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-010 (S-B-124): a Bank Transaction that arrives after the pairing days for a side whose Transfer Counterpart is gone is judged like any other: New and eligible, never Needs Review with only Defer")
    fun aLateSideOfACounterpartGoneIsJudgedLikeAnyOther(how: String) = runTest {
        uploadedLonelyTransfer(counterpartRead = how != "never recorded")
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        slice.clock.advance(Duration.ofDays(5))
        counterpartGone(how)
        compare()
        val late = stored(reserve, "TX-2", LocalDate.of(2026, 10, 19), amount(500), firstSeenAt = slice.clock.instant())

        compare()

        assertEquals(TransactionStatus.New, status(late))
        assertEquals(1, eligible(reserve))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-010 (S-B-124, G-55): the side of a linked send the copy never held, which a first read finds only as the match of a typed transfer, stays unsettled: the late side is Needs Review, never eligible")
    fun aLateSideOfASendTheCopyNeverHeldStaysNeedsReview() = runTest {
        uploadedLonelyTransfer(counterpartRead = false)
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        slice.copyStore.copy.clear()
        slice.clock.advance(Duration.ofDays(5))
        household(
            read("ynab-tp", oct12, amount(-500), entry = EntryKind.TransferSide, link = TransferLink("ynab-tr", "ba-reserve"), matched = "ynab-l"),
            read("ynab-tr", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-tp", "ba-checking")),
        )
        nextReadIsAFirstRead()
        val late = stored(reserve, "TX-2", LocalDate.of(2026, 10, 19), amount(500), firstSeenAt = slice.clock.instant())

        compare()

        assertEquals(TransactionStatus.NeedsReview, status(late))
        assertEquals(0, eligible(reserve))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-003", "BR-004"])
    @DisplayName("BR-004 (S-B-122): a sent leg whose Import Identifier a returned transaction holds is not kept through its other side, which another returned transaction names")
    fun aFirstReadKeepsNoLegThatAnotherTransactionStandsFor() = runTest {
        ready()
        val checking = checking()
        reserve()
        val paid = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        sent(paid, "Checking", SentRecordOutcome.Written, sentAt = slice.clock.instant(), asTransfer = true)
        slice.clock.advance(Duration.ofMinutes(1))
        household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve")),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
        )
        compare()
        household(
            read("ynab-tp", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-tr", "ba-reserve"), matched = "ynab-l"),
            read("ynab-tr", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-tp", "ba-checking"), matched = "ynab-c"),
        )
        nextReadIsAFirstRead()

        compare()

        assertEquals(BudgetAppTransactionState.Deleted, copyState("ynab-l"))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(paid))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-010 (S-B-124): while a transaction for the side is still present, unlinked, the late side stays Needs Review, with Import Anyway and Defer offered")
    fun aLateSideWhoseCounterpartIsStillPresentStaysNeedsReview() = runTest {
        uploadedLonelyTransfer()
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        slice.clock.advance(Duration.ofDays(5))
        household(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1")),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide),
        )
        val late = stored(reserve, "TX-2", LocalDate.of(2026, 10, 19), amount(500), firstSeenAt = slice.clock.instant())

        compare()

        assertEquals(TransactionStatus.NeedsReview, status(late))
        assertTrue(slice.review.sheet(late)!!.choices.containsAll(listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer)))
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["unlinked", "deleted", "never recorded"])
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-005 BR-005 (S-B-124): such a late side, dated within the Matching Date Window of the Transfer Leg that was sent, is no Lonely Transfer towards that leg's Budget Account, where a linked transfer would write a second time; one dated later, as the next month's, is a Lonely Transfer as usual")
    fun aLateSideOfACounterpartGoneIsNoLonelyTransferBack(how: String) = runTest {
        uploadedLonelyTransfer(counterpartRead = how != "never recorded")
        val partner = budgetAccountId("Checking")
        slice.connectionStore.bankAccountList.replaceAll { if (it.name == "Kestrel Reserve") it.copy(transferPartnerBudgetAccountId = partner) else it }
        val reserve = slice.connectionStore.bankAccountList.single { it.name == "Kestrel Reserve" }.id
        counterpartGone(how)
        slice.clock.advance(Duration.ofDays(8))
        val late = stored(reserve, "TX-2", LocalDate.of(2026, 10, 22), amount(500), payee = "ONLINE TRANSFER FROM CHECKING", firstSeenAt = slice.clock.instant())
        val next = stored(reserve, "TX-3", LocalDate.of(2026, 10, 23), amount(500), payee = "ONLINE TRANSFER FROM CHECKING", firstSeenAt = slice.clock.instant())

        compare()

        assertEquals(TransactionStatus.New, status(late))
        assertNull(transaction(late).transferId)
        assertEquals(TransactionStatus.TransferLeg, status(next))
    }
}
