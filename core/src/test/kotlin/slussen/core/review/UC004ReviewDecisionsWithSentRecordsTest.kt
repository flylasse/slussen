package slussen.core.review

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.comparison.ComparisonStart
import slussen.core.comparison.ReUploadOccurrence
import slussen.core.comparison.SentRecords
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.JournalEventKind
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StableReferenceKind
import slussen.core.port.StoredAccountMapping
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredSentRecord
import slussen.core.port.TransactionStatus
import slussen.core.port.TransferDecision
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.budgetapp.TransferLink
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
 * Review Doubtful Transactions (UC-004) where a Sent Record is stored (build-out phase C3): an unknown outcome waiting for
 * a decision (A10, BR-008) or one that cannot be retried (A13), Already Present naming a Transfer Counterpart (BR-001,
 * BR-002, A4), Transfer Counterpart Changed (A4), the lock of Arrived As Transfer Counterpart (A7, BR-004), the hint of
 * A4 step 1 (W4-12), and the stuck cases of the review of Wave 2 (W2-0 item 1) with Sent Records. Invented data only.
 */
@DisplayName("UC-004: Review Doubtful Transactions, with Sent Records")
class UC004ReviewDecisionsWithSentRecordsTest {
    private val slice = TestSlice()
    private val now: Instant = slice.clock.instant()
    private var nextId = 5000L
    private var nextRecordId = 100L
    private val oct12: LocalDate = LocalDate.of(2026, 10, 12)
    private val oct13: LocalDate = LocalDate.of(2026, 10, 13)
    private val oct14: LocalDate = LocalDate.of(2026, 10, 14)
    private val answers = mutableMapOf<String, List<BudgetAppTransactionRead>>()
    private var cursor = 0

    /** A Budget App that does not refuse a reused Import Identifier (UC-006 BR-007), for A10 and BR-008. */
    private val refusingNothing = ReviewDecisions(
        slice.connectionStore, slice.copyStore, slice.copyStore, slice.coordinator, slice.settings, slice.journal, slice.clock,
        ExampleData.MATCHING_DATE_WINDOW_DAYS, budgetAppRefusesReusedImportIdentifier = false, slice.plugins.cashPositionMoves,
    )

    private suspend fun ready() {
        slice.enterCredentials()
        val listed = ExampleData.budgetsRead().map { budget ->
            BudgetToServe(budget.reference, budget.name, budget.currency, budget.budgetAccounts.map { BudgetAccountToStore(it.reference, it.name, it.balance) })
        }
        slice.connectionStore.serveBudgets(listed, listed.map { it.budgetAppReference }.toSet(), now.minus(Duration.ofDays(3)))
        slice.budgetApp.reader.changesAnswer = { asked -> ReadResult.Answered(ChangeSet(answers[asked.budgetReference].orEmpty(), ChangeCursor("c-${cursor++}"))) }
    }

    private suspend fun budgetAccountId(name: String): Long = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id

    private suspend fun bankAccount(name: String, budgetAccountName: String, transferPartner: String? = null): Long {
        val id = nextId++
        slice.connectionStore.bankAccountList += StoredBankAccount(
            id = id,
            generatedIdentifier = "00000000-0000-4000-8000-%012d".format(id),
            bankId = slice.connectionStore.bankNamed("Kestrel Bank").id,
            providerBankId = null,
            dataProviderId = slice.feedsId,
            fileFormatId = null,
            balanceDataProviderId = null,
            name = name,
            currency = USD,
            type = BankAccountType.Checking,
            startDate = null,
            providerReference = "acct-$id",
            bankAccountFingerprint = null,
            balanceProviderReference = null,
            identifiedAt = now.minus(Duration.ofDays(30)),
            retired = false,
            fundedByBudgetAccountId = null,
            transferPartnerBudgetAccountId = transferPartner?.let { budgetAccountId(it) },
            mapping = StoredAccountMapping(nextId++, id, budgetAccountId(budgetAccountName), null),
            importIdentifierKey = slussen.core.identity.IdentifierKeys.generated("00000000-0000-4000-8000-%012d".format(id)),
        )
        return id
    }

    private fun identifier(reference: String) =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(null, "example-feeds", reference))

    private fun stored(bankAccountId: Long, reference: String?, date: LocalDate, amount: Amount, payee: String = "PLANTED-PAYEE", memo: String? = null): Long {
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
            memo = memo,
            firstSeenAt = slice.clock.instant().minus(Duration.ofHours(1)),
            status = null,
            transferId = null,
        )
        return id
    }

    private fun transaction(id: Long) = slice.importStatusStore.bankTransactions.single { it.id == id }

    private fun status(id: Long): TransactionStatus? = transaction(id).status

    private suspend fun sent(
        transaction: Long,
        budgetAccountName: String,
        outcome: SentRecordOutcome,
        asTransfer: Boolean = false,
        sentAt: Instant = slice.clock.instant().minus(Duration.ofHours(2)),
        occurrence: Int = 0,
    ): StoredSentRecord {
        val own = transaction(transaction).importIdentifier
        val record = StoredSentRecord(
            transaction, budgetAccountId(budgetAccountName), asTransfer, outcome,
            importIdentifier = if (occurrence == 0) own else ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.ReUpload(own, occurrence)),
            occurrence = occurrence, sentAt = sentAt, id = nextRecordId++,
        )
        slice.copyStore.sentRecords += record
        return record
    }

    private fun read(
        reference: String,
        date: LocalDate,
        amount: Amount,
        account: String = "ba-checking",
        importIdentifier: String? = null,
        entry: EntryKind = if (importIdentifier == null) EntryKind.Typed else EntryKind.Imported,
        state: ReadState = ReadState.Present,
        link: TransferLink? = null,
    ) = BudgetAppTransactionRead(reference, account, date, amount, "Corner Grocer", null, importIdentifier, entry, link, state, cleared = false, approved = false)

    private suspend fun compare() = (slice.comparison.readAgain() as ComparisonStart.Ran).report

    private suspend fun eligible(bankAccountId: Long): Int = slice.importStatusStore.transactionCounts().single { it.bankAccountId == bankAccountId }.eligible

    private suspend fun sheet(id: Long, review: ReviewDecisions = slice.review): ReviewSheet = review.sheet(id)!!

    // ---- A10, BR-008: an unknown outcome that waits for the Operator --------------------------------------------------

    @Test
    @UseCase(id = "UC-004", scenario = "A10: Unknown Outcome Waits for a Decision", businessRules = ["BR-001", "BR-008"])
    @DisplayName("A10, BR-008: with a Budget App that does not refuse a reused Import Identifier, Outcome Unknown offers Import Anyway and Defer; either is stored and the Bank Transaction stays Outcome Unknown; it is not locked")
    fun anUnknownOutcomeWaitsForTheOperator() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Unknown)
        compare()
        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))

        val shown = sheet(bought, refusingNothing)
        assertFalse(shown.locked)
        assertEquals(listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer), shown.choices)
        assertEquals(ReviewOutcome.Stored(ReviewChoice.ImportAnyway, TransactionStatus.OutcomeUnknown), refusingNothing.decide(bought, ReviewChoice.ImportAnyway))
        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))
        assertEquals(ReviewOutcome.Stored(ReviewChoice.Defer, TransactionStatus.OutcomeUnknown), refusingNothing.decide(bought, ReviewChoice.Defer))
        // With a Budget App that refuses a reused Import Identifier it is retried on its own and offers no choice.
        assertTrue(sheet(bought).choices.isEmpty())
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A10: Unknown Outcome Waits for a Decision", businessRules = ["BR-004", "BR-008"])
    @DisplayName("BR-004 (W2-0 item 1c): a Transfer Leg sent as a linked transfer whose outcome is unknown can be decided although its Transfer Decision is locked")
    fun anUnknownLinkedTransferLegCanBeDecided() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")
        bankAccount("Kestrel Reserve", "Reserve Savings")
        val leg = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        assertEquals(TransactionStatus.TransferLeg, status(leg))
        sent(leg, "Checking", SentRecordOutcome.Unknown, asTransfer = true)
        compare()
        assertEquals(TransactionStatus.OutcomeUnknown, status(leg))

        val shown = sheet(leg, refusingNothing)
        assertFalse(shown.locked)
        assertEquals(listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer), shown.choices)
        assertEquals(ReviewOutcome.Stored(ReviewChoice.Defer, TransactionStatus.OutcomeUnknown), refusingNothing.decide(leg, ReviewChoice.Defer))
    }

    // ---- A13: an unknown outcome that cannot be retried ----------------------------------------------------------------

    /** Kestrel Checking's send to Checking is unknown, and Household is no longer served: it cannot be retried. */
    private suspend fun unknownThatCannotBeRetried(): Pair<Long, StoredSentRecord> {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        compare()
        val record = sent(bought, "Checking", SentRecordOutcome.Unknown)
        slice.mappings.move(checking, budgetAccountId("Health Savings"), confirmed = slussen.core.port.SentThrough(1, 0))
        slice.connectionStore.budgetList.replaceAll { if (it.name == "Household") it.copy(served = false) else it }
        compare()
        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))
        return bought to record
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13 step 1, BR-001 (W4-R1 item 7c): an Outcome Unknown whose Budget is not served cannot be retried: its sheet offers \"It is in the Budget App\" and \"It is not\", and no other choice")
    fun anUnknownOutcomeThatCannotBeRetriedOffersTwoChoices() = runTest {
        val (bought, _) = unknownThatCannotBeRetried()

        val shown = sheet(bought)

        assertTrue(shown.cannotBeRetried)
        assertTrue(shown.choices.isEmpty())
        assertFalse(shown.locked)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001", "BR-005"])
    @DisplayName("A13 step 2: \"It is in the Budget App\" records the Sent Record as Already Present and journals the decision; the Bank Transaction is never eligible again")
    fun itIsInTheBudgetAppRecordsAlreadyPresent() = runTest {
        val (bought, record) = unknownThatCannotBeRetried()
        val journaled = slice.journalRecorder.entries.size

        val outcome = slice.review.decideUnknownOutcome(bought, inTheBudgetApp = true)

        assertTrue(outcome is ReviewOutcome.Stored, "$outcome")
        assertEquals(SentRecordOutcome.OperatorConfirmed, slice.copyStore.sentRecords.single { it.id == record.id }.outcome)
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertEquals(0, eligible(transaction(bought).bankAccountId))
        val entry = slice.journalRecorder.entries.drop(journaled).single { it.eventKind == JournalEventKind.OperatorDecision }
        assertTrue(entry.details.contains("It is in the Budget App"), entry.details)
        // Review C3 item 2 (S-B-88): the Operator's word counts by its Sent Record whatever a later read shows; nothing that would write it is offered.
        // A First Upload Matching makes the next Comparison read Household, which holds nothing of the send.
        slice.firstUploadMatchingStore.open(slussen.core.port.FirstUploadMatchingCause.LastGoodCopy, slice.clock.instant())
        slice.clock.advance(Duration.ofMinutes(5))
        val reads = slice.budgetApp.reader.changeReads.count { it.budgetReference == "budget-household" }
        compare()
        assertEquals(reads + 1, slice.budgetApp.reader.changeReads.count { it.budgetReference == "budget-household" })
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        val shown = sheet(bought)
        assertTrue(shown.locked)
        assertTrue(shown.choices.isEmpty())
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001", "BR-003"])
    @DisplayName("A13 step 2: \"It is not\" stores Re-upload, which makes the Bank Transaction New for the current Account Mapping under the next occurrence; once that send is unknown too, it is Outcome Unknown again, never New twice")
    fun itIsNotStoresAReUploadUsedOnce() = runTest {
        val (bought, _) = unknownThatCannotBeRetried()

        assertEquals(ReviewOutcome.Stored(ReviewChoice.ReUpload, TransactionStatus.New), slice.review.decideUnknownOutcome(bought, inTheBudgetApp = false))

        assertEquals(TransactionStatus.New, status(bought))
        val careFund = slice.connectionStore.budgets().single { it.name == "Care Fund" }.id
        val own = transaction(bought).importIdentifier
        assertEquals(
            ReUploadOccurrence.Next(1, ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.ReUpload(own, 1))),
            SentRecords.nextReUploadOccurrence(bought, slice.copyStore.comparisonDataOf(setOf(careFund))),
        )
        slice.clock.advance(Duration.ofMinutes(5))
        sent(bought, "Health Savings", SentRecordOutcome.Unknown, sentAt = slice.clock.instant(), occurrence = 1)
        compare()
        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13 step 1, BR-001: an Outcome Unknown whose Budget Account the Budget App's latest list no longer holds cannot be retried, known to the process that read the list (G-45); its sheet names that Budget Account")
    fun anUnknownOutcomeToABudgetAccountNoLongerListedCannotBeRetried() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Unknown)
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(
            ExampleData.budgetsRead().map { budget ->
                if (budget.reference == "budget-household") budget.copy(budgetAccounts = budget.budgetAccounts.filterNot { it.reference == "ba-checking" }) else budget
            },
        )

        compare()

        val shown = sheet(bought)
        assertTrue(shown.cannotBeRetried)
        assertEquals("Checking", shown.sentToBudgetAccountName)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A10: Unknown Outcome Waits for a Decision", businessRules = ["BR-001", "BR-008"])
    @DisplayName("BR-001 (review C3 items 7, 10): deciding takes the same knowledge of Budget Accounts not listed as the sheet: with a Budget App that does not refuse a reused Import Identifier, Import Anyway on an unknown send to a Budget Account no longer listed is not offered and stores nothing")
    fun decidingKnowsTheBudgetAccountsNotListed() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Unknown)
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(
            ExampleData.budgetsRead().map { budget ->
                if (budget.reference == "budget-household") budget.copy(budgetAccounts = budget.budgetAccounts.filterNot { it.reference == "ba-checking" }) else budget
            },
        )
        compare()
        val knowing = ReviewDecisions(
            slice.connectionStore, slice.copyStore, slice.copyStore, slice.coordinator, slice.settings, slice.journal, slice.clock,
            ExampleData.MATCHING_DATE_WINDOW_DAYS, budgetAppRefusesReusedImportIdentifier = false, slice.plugins.cashPositionMoves, notListed = { slice.comparisonNotices.budgetAccountsNotListed() },
        )
        assertTrue(sheet(bought, knowing).choices.isEmpty())

        assertTrue(knowing.decide(bought, ReviewChoice.ImportAnyway) is ReviewOutcome.NotOffered)
        assertTrue(slice.copyStore.reviewDecisions.isEmpty())
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13, UC-005 BR-009 (S-B-88, review C3 item 5): a linked send the Operator set aside with \"It is not\" counts for no Transfer Counterpart: its other side, Arrived As Transfer Counterpart before, is Transfer Counterpart Changed and can be decided")
    fun aLinkedSendSetAsideCountsForNoCounterpart() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val leg = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        sent(leg, "Checking", SentRecordOutcome.Unknown, asTransfer = true, sentAt = slice.clock.instant())
        val arrived = stored(reserve, "TX-2", oct13, amount(500))
        slice.clock.advance(Duration.ofMinutes(1))
        compare()
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(arrived))
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(
            ExampleData.budgetsRead().map { budget ->
                if (budget.reference == "budget-household") budget.copy(budgetAccounts = budget.budgetAccounts.filterNot { it.reference == "ba-checking" }) else budget
            },
        )
        compare()
        assertTrue(sheet(leg).cannotBeRetried)

        assertEquals(ReviewOutcome.Stored(ReviewChoice.ReUpload, TransactionStatus.New), slice.review.decideUnknownOutcome(leg, inTheBudgetApp = false))

        assertEquals(TransactionStatus.TransferCounterpartChanged, status(arrived))
        assertEquals(listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer), sheet(arrived).choices)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13: an Outcome Unknown that can still be retried, its Budget served, offers neither choice, and the two are refused with nothing stored")
    fun aRetriableUnknownOutcomeOffersNoA13Choice() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        val record = sent(bought, "Checking", SentRecordOutcome.Unknown)
        compare()

        assertFalse(sheet(bought).cannotBeRetried)
        assertTrue(slice.review.decideUnknownOutcome(bought, inTheBudgetApp = true) is ReviewOutcome.NotOffered)
        assertEquals(record, slice.copyStore.sentRecords.single())
        assertTrue(slice.copyStore.reviewDecisions.isEmpty())
    }

    // ---- BR-001, A4: the late side of a Transfer, named as its counterpart ----------------------------------------------

    /** A Lonely Transfer from Kestrel Checking was uploaded; its counterpart "ynab-c" lies in Reserve Savings, and a late 500.00 arrived there. */
    private suspend fun lateSide(): Pair<Long, Long> {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val leg = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        sent(leg, "Checking", SentRecordOutcome.Written, asTransfer = true, sentAt = slice.clock.instant())
        slice.clock.advance(Duration.ofDays(30))
        answers["budget-household"] = listOf(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve")),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
        )
        val late = stored(reserve, "TX-2", LocalDate.of(2026, 11, 12), amount(500))
        compare()
        assertEquals(TransactionStatus.NeedsReview, status(late))
        return leg to late
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A4: Transaction Needs Review or Its Transfer Counterpart Changed", businessRules = ["BR-001", "BR-002"])
    @DisplayName("BR-001, A4 (W4-R1 item 8): a Bank Transaction that could be a side not settled of a Transfer offers Already Present among its Transfer Counterparts besides Import Anyway and Defer; naming one settles it: Already In Budget App, and the counterpart records it")
    fun alreadyPresentNamesTheTransferCounterpart() = runTest {
        val (_, late) = lateSide()

        val shown = sheet(late)
        assertEquals(listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer, ReviewChoice.AlreadyPresent), shown.choices)
        assertEquals(listOf("ynab-c"), shown.resembling.map { it.budgetAppReference })

        assertEquals(ReviewOutcome.Stored(ReviewChoice.AlreadyPresent, TransactionStatus.AlreadyInBudgetApp), slice.review.decide(late, ReviewChoice.AlreadyPresent, "ynab-c"))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(late))
        compare()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(late))
        assertEquals(late, slice.copyStore.transferCounterparts.single().settledByBankTransaction)
        assertEquals(0, eligible(transaction(late).bankAccountId))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A4: Transaction Needs Review or Its Transfer Counterpart Changed", businessRules = ["BR-001"])
    @DisplayName("BR-001, A4: Import Anyway on such a Bank Transaction makes it New and eligible, the Operator's word that it is not the other side")
    fun importAnywayOnALateSide() = runTest {
        val (_, late) = lateSide()

        assertEquals(ReviewOutcome.Stored(ReviewChoice.ImportAnyway, TransactionStatus.New), slice.review.decide(late, ReviewChoice.ImportAnyway))

        assertEquals(1, eligible(transaction(late).bankAccountId))
    }

    // ---- A7, BR-004: Arrived As Transfer Counterpart is locked -----------------------------------------------------------

    @Test
    @UseCase(id = "UC-004", scenario = "A7: Transaction Already Uploaded", businessRules = ["BR-004"])
    @DisplayName("A7, BR-004: a Transfer Leg that is Arrived As Transfer Counterpart has its Review Decision locked, with no choice")
    fun arrivedAsTransferCounterpartIsLocked() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val leg = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        sent(leg, "Checking", SentRecordOutcome.Written, asTransfer = true, sentAt = slice.clock.instant())
        val arrived = stored(reserve, "TX-2", oct13, amount(500))
        slice.clock.advance(Duration.ofMinutes(1))
        answers["budget-household"] = listOf(read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve")))
        compare()
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(arrived))

        val shown = sheet(arrived)
        assertTrue(shown.locked)
        assertTrue(shown.choices.isEmpty())
        assertEquals(ReviewOutcome.Locked, slice.review.decide(arrived, ReviewChoice.ImportAnyway))
    }

    // ---- A4 step 1 (W4-12, S-B-73): the hint of a transaction already sent ------------------------------------------------

    @Test
    @UseCase(id = "UC-004", scenario = "A4: Transaction Needs Review or Its Transfer Counterpart Changed", businessRules = ["BR-001"])
    @DisplayName("A4 step 1 (W4-12): a Needs Review Bank Transaction that differs from one already sent of the same Bank Account only in its payee or memo, or only in its date within the Matching Date Window, names that one; a different amount names none")
    fun theReviewSheetNamesATransactionAlreadySentThatItCouldRepeat() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val sentOne = stored(checking, "TX-1", oct12, amount(-20), payee = "HARBOR PHARMACY")
        sent(sentOne, "Checking", SentRecordOutcome.Written)
        val reworded = stored(checking, null, oct12, amount(-20), payee = "HARBOR PHARMACY #12")
        val moved = stored(checking, null, oct14, amount(-20), payee = "HARBOR PHARMACY")
        val other = stored(checking, null, oct12, amount(-21), payee = "HARBOR PHARMACY")
        answers["budget-household"] = listOf(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1")))
        compare()

        assertEquals(sentOne, sheet(reworded).sentLookalike?.storedBankTransaction)
        assertEquals(sentOne, sheet(moved).sentLookalike?.storedBankTransaction)
        assertNull(sheet(other).sentLookalike)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A4: Transaction Needs Review or Its Transfer Counterpart Changed", businessRules = ["BR-001"])
    @DisplayName("A4 step 1, UC-010 BR-012 (S-B-113, proposed): the hint reads the Matching Date Window in effect: raised above the declared value, a transaction 12 days from one already sent names that one; at the declared value it names none")
    fun theHintReadsTheWindowInEffect() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val sentOne = stored(checking, "TX-1", oct14.minusDays(12), amount(-20), payee = "HARBOR PHARMACY")
        sent(sentOne, "Checking", SentRecordOutcome.Written)
        val moved = stored(checking, null, oct14, amount(-20), payee = "HARBOR PHARMACY")
        answers["budget-household"] = listOf(read("ynab-1", oct14.minusDays(12), amount(-20), importIdentifier = identifier("TX-1")))
        compare()
        assertNull(sheet(moved).sentLookalike)

        slice.settings.settings = slice.settings.settings.copy(matchingDateWindowDays = slice.plugins.budgetApp.profile.matchingDateWindowDays + 4)

        assertEquals(sentOne, sheet(moved).sentLookalike?.storedBankTransaction)
    }

    // ---- W2-0 item 1, with Sent Records planted ----------------------------------------------------------------------

    @Test
    @UseCase(id = "UC-004", scenario = "A5: Re-upload a Deleted Transaction", businessRules = ["BR-004", "BR-009"])
    @DisplayName("W2-0 item 1a: a linked Transfer Leg uploaded and then deleted in the Budget App offers Re-upload; re-uploaded it is New and eligible as its own Budget Account's transaction, the Transfer stays, and its other leg is never uploaded beside its counterpart")
    fun aDeletedLinkedLegIsReUploadedAsItsOwn() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val paid = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        val received = stored(reserve, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        compare()
        sent(paid, "Checking", SentRecordOutcome.Written, asTransfer = true, sentAt = slice.clock.instant())
        slice.clock.advance(Duration.ofMinutes(1))
        answers["budget-household"] = listOf(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve"), state = ReadState.Deleted),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
        )
        compare()
        assertEquals(TransactionStatus.DeletedInBudgetApp, status(paid))
        assertFalse(sheet(paid).locked)

        assertEquals(ReviewOutcome.Stored(ReviewChoice.ReUpload, TransactionStatus.New), slice.review.decide(paid, ReviewChoice.ReUpload))

        assertEquals(1, eligible(checking))
        assertEquals(0, eligible(reserve))
        assertEquals(TransactionStatus.ArrivedAsTransferCounterpart, status(received))
        assertEquals(transaction(paid).transferId, transaction(received).transferId)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A6: Change or Clear an Earlier Decision", businessRules = ["BR-004", "BR-009"])
    @DisplayName("W2-0 item 1b: after Split, the Transfer Leg uploaded as ordinary is locked and the other one, Needs Review, is decided as an ordinary Bank Transaction and becomes eligible on its own")
    fun aSplitLegNotSentIsDecidedAlone() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val paid = stored(checking, null, oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        val received = stored(reserve, "TX-2", oct13, amount(500), payee = "ONLINE TRANSFER FROM CHECKING")
        compare()
        val transfer = slice.copyStore.transfers.single()
        slice.copyStore.transfers[0] = transfer.copy(decision = TransferDecision.Split, decidedAt = now)
        sent(received, "Reserve Savings", SentRecordOutcome.Written, sentAt = slice.clock.instant())
        slice.clock.advance(Duration.ofMinutes(1))
        answers["budget-household"] = listOf(read("ynab-2", oct13, amount(500), account = "ba-reserve", importIdentifier = identifier("TX-2")))
        compare()
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(received))
        assertEquals(TransactionStatus.NeedsReview, status(paid))
        assertTrue(sheet(received).locked)
        assertFalse(sheet(paid).locked)

        assertEquals(ReviewOutcome.Stored(ReviewChoice.ImportAnyway, TransactionStatus.New), slice.review.decide(paid, ReviewChoice.ImportAnyway))
        assertEquals(1, eligible(checking))
    }

    private fun assertNotEquals(unexpected: Any?, actual: Any?) = org.junit.jupiter.api.Assertions.assertNotEquals(unexpected, actual)

    // ---- S-B-88 to S-B-101: the reasons that say never New, A12, A13's answers and their withdrawal ------------------------

    /** A Bank Transaction resembling Slussen's own Imports [imports] that no Bank Transaction and no Sent Record holds. */
    private suspend fun resemblingUnknownImports(vararg imports: BudgetAppTransactionRead): Long {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        answers["budget-household"] = imports.toList()
        compare()
        assertEquals(TransactionStatus.NeedsReview, status(bought))
        return bought
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A1: Import Anyway", businessRules = ["BR-001", "BR-006"])
    @DisplayName("BR-001, BR-006, A1 (S-B-89): against one reason that says never New resting on one Budget App Transaction, Import Anyway is offered and keeps that transaction; it holds at every later Comparison, never cycling back to review")
    fun anImportAnywayKeepsTheTransactionItsReasonRestsOn() = runTest {
        val bought = resemblingUnknownImports(read("ynab-1", oct13, amount(-20), importIdentifier = identifier("EARLIER-INSTALLATION-1")))
        val shown = sheet(bought)
        assertEquals(listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer), shown.choices)
        assertTrue(shown.why is slussen.core.status.StatusReason.HeldForReview, "${shown.why}")

        assertEquals(ReviewOutcome.Stored(ReviewChoice.ImportAnyway, TransactionStatus.New), slice.review.decide(bought, ReviewChoice.ImportAnyway))

        assertEquals("ynab-1", slice.copyStore.reviewDecisions.single().ruledOn)
        compare()
        compare()
        assertEquals(TransactionStatus.New, status(bought))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A1: Import Anyway", businessRules = ["BR-001", "BR-006"])
    @DisplayName("BR-001 (review of S-B-88..101 item 3): one reason that rests on two Budget App Transactions offers Already Present, choosing one of them, and Defer, never Import Anyway")
    fun oneReasonOnTwoTransactionsOffersNoImportAnyway() = runTest {
        val bought = resemblingUnknownImports(
            read("ynab-1", oct13, amount(-20), importIdentifier = identifier("EARLIER-1")),
            read("ynab-2", oct14, amount(-20), importIdentifier = identifier("EARLIER-2")),
        )

        val shown = sheet(bought)

        assertEquals(listOf(ReviewChoice.Defer, ReviewChoice.AlreadyPresent), shown.choices)
        assertEquals(setOf("ynab-1", "ynab-2"), shown.resembling.map { it.budgetAppReference }.toSet())
        assertTrue(slice.review.decide(bought, ReviewChoice.ImportAnyway) is ReviewOutcome.NotOffered)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A1: Import Anyway", businessRules = ["BR-001", "BR-006"])
    @DisplayName("BR-001 (review item 3): two reasons that say never New offer Already Present and Defer, never Import Anyway; an Import Anyway kept on one of them no longer holds once the other applies (UC-003 A4)")
    fun twoReasonsOfferNoImportAnyway() = runTest {
        val bought = resemblingUnknownImports(read("ynab-1", oct13, amount(-20), importIdentifier = identifier("EARLIER-1")))
        slice.review.decide(bought, ReviewChoice.ImportAnyway)
        answers["budget-household"] = listOf(
            read("ynab-1", oct13, amount(-20), importIdentifier = identifier("EARLIER-1")),
            read("ynab-9", oct12, amount(-20), account = "ba-reserve", importIdentifier = identifier("TX-1")),
        )

        compare()

        assertEquals(TransactionStatus.DecisionNoLongerHolds, status(bought))
        assertFalse(ReviewChoice.ImportAnyway in sheet(bought).choices)
        assertFalse(ReviewChoice.ReUpload in sheet(bought).choices)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A4: Transaction Needs Review or Its Transfer Counterpart Changed", businessRules = ["BR-001", "BR-006"])
    @DisplayName("Audit of Wave 4 finding 1(b) (S-B-89): a Bank Account without Stable References: the late other side of an uploaded Lonely Transfer whose counterpart is not in the copy is shown with that reason, not \"no Stable Reference\", and Import Anyway is not offered")
    fun aLateSideWithoutAStableReferenceShowsItsOwnReason() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val leg = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        sent(leg, "Checking", SentRecordOutcome.Written, asTransfer = true, sentAt = slice.clock.instant())
        slice.clock.advance(Duration.ofDays(30))
        answers["budget-household"] = listOf(read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve")))
        val late = stored(reserve, null, LocalDate.of(2026, 11, 12), amount(500))
        compare()

        val shown = sheet(late)

        assertEquals(TransactionStatus.NeedsReview, status(late))
        assertEquals(listOf(slussen.core.comparison.NeverNewKind.SideNotSettled), (shown.why as slussen.core.status.StatusReason.HeldForReview).kinds)
        assertEquals(listOf(ReviewChoice.Defer), shown.choices)

        // S-B-124 (A1 finding 3): once the transfer is unlinked there, the side is gone and only its own reason is left, with Import Anyway.
        answers["budget-household"] = listOf(read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1")))
        slice.clock.advance(Duration.ofMinutes(1))
        compare()
        assertTrue(sheet(late).why is slussen.core.status.StatusReason.NoStableReference)
        assertTrue(ReviewChoice.ImportAnyway in sheet(late).choices)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A4: Transaction Needs Review or Its Transfer Counterpart Changed", businessRules = ["BR-001"])
    @DisplayName("BR-001 (S-B-93, audit finding 5): while the linked send of its Transfer is not settled, a late other side offers Defer only")
    fun aLateSideOfAnUnsettledLinkedSendOffersDeferOnly() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val leg = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        sent(leg, "Checking", SentRecordOutcome.Unknown, asTransfer = true, sentAt = slice.clock.instant())
        slice.clock.advance(Duration.ofDays(30))
        answers["budget-household"] = listOf(read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide))
        val late = stored(reserve, "TX-2", LocalDate.of(2026, 11, 12), amount(500))
        compare()

        assertEquals(TransactionStatus.NeedsReview, status(late))
        assertEquals(listOf(ReviewChoice.Defer), sheet(late).choices)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A5: Re-upload a Deleted Transaction", businessRules = ["BR-001", "BR-006"])
    @DisplayName("BR-006 (review item 3): a Re-upload not yet sent stops applying once a reason that says never New applies: Decision No Longer Holds, and Re-upload is not offered while that reason applies")
    fun aReUploadNotYetSentStopsApplyingAgainstANewReason() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        sent(bought, "Checking", SentRecordOutcome.Written)
        answers["budget-household"] = listOf(read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1"), state = ReadState.Deleted))
        compare()
        slice.review.decide(bought, ReviewChoice.ReUpload)
        assertEquals(TransactionStatus.New, status(bought))
        answers["budget-household"] = listOf(
            read("ynab-1", oct12, amount(-20), importIdentifier = identifier("TX-1"), state = ReadState.Deleted),
            read("ynab-7", oct13, amount(-20), importIdentifier = identifier("EARLIER-1")),
        )

        compare()

        assertEquals(TransactionStatus.DecisionNoLongerHolds, status(bought))
        assertFalse(ReviewChoice.ReUpload in sheet(bought).choices)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A12: Budget Owes a Read of Its Read Period", businessRules = ["BR-001"])
    @DisplayName("A12 (S-B-89): while a First Upload Matching is open whose Comparison has not run, no Review Decision is taken and nothing is stored; after its Comparison it is")
    fun noDecisionBeforeTheFirstUploadMatchingsComparison() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val bought = stored(checking, null, oct12, amount(-20))
        compare()
        slice.firstUploadMatchingStore.open(slussen.core.port.FirstUploadMatchingCause.RestoredBackup, slice.clock.instant())

        assertEquals(ReviewOutcome.NotDecidable(Undecidable.FirstUploadMatchingNotCompared), slice.review.decide(bought, ReviewChoice.ImportAnyway))
        assertTrue(slice.copyStore.reviewDecisions.isEmpty())

        compare()
        assertEquals(ReviewOutcome.Stored(ReviewChoice.Defer, TransactionStatus.Deferred), slice.review.decide(bought, ReviewChoice.Defer))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13 step 2 (S-B-91): \"It is not\" records Operator Set Aside and stores Re-upload; the set-aside send's Budget is read no more for it and it counts in no lock")
    fun itIsNotRecordsOperatorSetAside() = runTest {
        val (bought, record) = unknownThatCannotBeRetried()

        slice.review.decideUnknownOutcome(bought, inTheBudgetApp = false)

        assertEquals(SentRecordOutcome.OperatorSetAside, slice.copyStore.sentRecords.single { it.id == record.id }.outcome)
        assertEquals(ReviewChoice.ReUpload, slice.copyStore.reviewDecisions.single().choice)
        val reads = slice.budgetApp.reader.changeReads.count { it.budgetReference == "budget-household" }
        compare()
        assertEquals(reads, slice.budgetApp.reader.changeReads.count { it.budgetReference == "budget-household" })
        assertEquals(TransactionStatus.New, status(bought))
        assertEquals(slussen.core.port.SentThrough.NONE, slice.mappings.moveSheet(transaction(bought).bankAccountId)!!.sentThrough)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13 step 3 (S-B-95): \"It is in the Budget App\" can be withdrawn at any time: the send is Unknown again and A13 offered again")
    fun itIsInCanBeWithdrawn() = runTest {
        val (bought, record) = unknownThatCannotBeRetried()
        slice.review.decideUnknownOutcome(bought, inTheBudgetApp = true)
        assertTrue(sheet(bought).canWithdraw)
        assertEquals(SentRecordOutcome.OperatorConfirmed, sheet(bought).operatorAnswer)

        assertTrue(slice.review.withdrawUnknownOutcome(bought) is ReviewOutcome.Stored)

        assertEquals(SentRecordOutcome.Unknown, slice.copyStore.sentRecords.single { it.id == record.id }.outcome)
        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))
        assertTrue(sheet(bought).cannotBeRetried)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13 step 3, BR-001 (S-B-95): \"It is not\" is withdrawn only while its Re-upload has no Sent Record; clearing that Re-upload is the withdrawal, changing it is not offered, and once it was sent nothing is withdrawn")
    fun itIsNotIsWithdrawnOnlyWhileItsReUploadIsNotSent() = runTest {
        val (bought, record) = unknownThatCannotBeRetried()
        slice.review.decideUnknownOutcome(bought, inTheBudgetApp = false)
        assertTrue(sheet(bought).canWithdraw)
        assertTrue(slice.review.decide(bought, ReviewChoice.Defer) is ReviewOutcome.NotOffered)

        assertTrue(slice.review.clear(bought) is ReviewOutcome.Stored)

        assertEquals(SentRecordOutcome.Unknown, slice.copyStore.sentRecords.single { it.id == record.id }.outcome)
        assertTrue(slice.copyStore.reviewDecisions.isEmpty())
        assertEquals(TransactionStatus.OutcomeUnknown, status(bought))

        slice.review.decideUnknownOutcome(bought, inTheBudgetApp = false)
        slice.clock.advance(Duration.ofMinutes(5))
        sent(bought, "Health Savings", SentRecordOutcome.Unknown, sentAt = slice.clock.instant(), occurrence = 1)
        compare()
        assertFalse(sheet(bought).canWithdraw)
        assertTrue(slice.review.withdrawUnknownOutcome(bought) is ReviewOutcome.NotOffered)
        assertEquals(SentRecordOutcome.OperatorSetAside, slice.copyStore.sentRecords.single { it.id == record.id }.outcome)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13, UC-005 BR-010 (review of S-B-88..101 item 4): a linked send set aside counts for nothing in the late-side rule: a later Bank Transaction of its amount on the other side is not held for it")
    fun aSetAsideLinkedSendHoldsNoLateSide() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val leg = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        sent(leg, "Checking", SentRecordOutcome.Unknown, asTransfer = true, sentAt = slice.clock.instant())
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(
            ExampleData.budgetsRead().map { budget ->
                if (budget.reference == "budget-household") budget.copy(budgetAccounts = budget.budgetAccounts.filterNot { it.reference == "ba-checking" }) else budget
            },
        )
        compare()
        slice.review.decideUnknownOutcome(leg, inTheBudgetApp = false)
        slice.clock.advance(Duration.ofDays(30))
        val later = stored(reserve, "TX-2", LocalDate.of(2026, 11, 12), amount(500))

        compare()

        assertEquals(TransactionStatus.New, status(later))
    }

    // ---- The review of C3's third round: what a read shows wins over "It is not", A13 never without a choice ----------

    /** "It is not" answered for the A13 send of [unknownThatCannotBeRetried], with Household served again and read through Kestrel Reserve. */
    private suspend fun setAsideThenHouseholdReadAgain(): Pair<Long, StoredSentRecord> {
        val (bought, record) = unknownThatCannotBeRetried()
        assertEquals(ReviewOutcome.Stored(ReviewChoice.ReUpload, TransactionStatus.New), slice.review.decideUnknownOutcome(bought, inTheBudgetApp = false))
        slice.connectionStore.budgetList.replaceAll { if (it.name == "Household") it.copy(served = true) else it }
        bankAccount("Kestrel Reserve", "Reserve Savings")
        return bought to record
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001", "BR-003"])
    @DisplayName("A13, UC-003 BR-001 (review of C3's third round, item 1): a read that finds a set-aside send in its Budget Account settles it as Written there: Already In Budget App, the Re-upload of \"It is not\" cleared and journaled, and no Re-upload of it is ever planned, also after it is deleted there")
    fun aReadThatFindsASetAsideSendSettlesIt() = runTest {
        val (bought, record) = setAsideThenHouseholdReadAgain()
        val own = transaction(bought).importIdentifier
        answers["budget-household"] = listOf(read("ynab-s", oct12, amount(-20), importIdentifier = own))
        val journaled = slice.journalRecorder.entries.size

        compare()

        val settled = slice.copyStore.sentRecords.single { it.id == record.id }
        assertEquals(SentRecordOutcome.Written, settled.outcome)
        assertEquals("ynab-s", settled.budgetAppReference)
        assertEquals(budgetAccountId("Checking"), settled.budgetAccountId)
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertTrue(slice.copyStore.reviewDecisions.isEmpty())
        assertTrue(slice.journalRecorder.entries.drop(journaled).any { it.eventKind == JournalEventKind.BudgetAppOutcome && it.importIdentifier == own })
        assertEquals(0, eligible(transaction(bought).bankAccountId))

        answers["budget-household"] = listOf(read("ynab-s", oct12, amount(-20), importIdentifier = own, state = ReadState.Deleted))
        slice.clock.advance(Duration.ofMinutes(5))
        compare()

        assertEquals(TransactionStatus.DeletedInBudgetApp, status(bought))
        assertEquals(0, eligible(transaction(bought).bankAccountId))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13, UC-003 BR-017 (review of C3's third round, item 1): a set-aside send a read finds anywhere in the copy is settled as Written where it is found")
    fun aSetAsideSendFoundElsewhereIsSettledThere() = runTest {
        val (bought, record) = setAsideThenHouseholdReadAgain()
        answers["budget-household"] = listOf(read("ynab-s", oct12, amount(-20), account = "ba-rewards", importIdentifier = transaction(bought).importIdentifier))

        compare()

        val settled = slice.copyStore.sentRecords.single { it.id == record.id }
        assertEquals(SentRecordOutcome.Written, settled.outcome)
        assertEquals(budgetAccountId("Rewards Card"), settled.budgetAccountId)
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
        assertTrue(slice.copyStore.reviewDecisions.isEmpty())
    }

    /** Slussen's own Imports in Health Savings, which no Bank Transaction and no Sent Record holds: [count] of them, one reason that says never New. */
    private fun unknownImportsInHealthSavings(count: Int) {
        answers["budget-care"] = (1..count).map { read("ynab-u$it", oct13, amount(-20), account = "ba-health", importIdentifier = identifier("EARLIER-$it")) }
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13 step 1, BR-001 (review of C3's third round, item 2): while a reason that says never New applies, \"It is not\" is not offered and is refused with nothing stored; \"It is in the Budget App\" is")
    fun itIsNotIsNotOfferedWhileANeverNewReasonApplies() = runTest {
        val (bought, record) = unknownThatCannotBeRetried()
        unknownImportsInHealthSavings(1)
        compare()

        val shown = sheet(bought)
        assertTrue(shown.itIsInOffered)
        assertFalse(shown.itIsNotOffered)
        assertTrue(slice.review.decideUnknownOutcome(bought, inTheBudgetApp = false) is ReviewOutcome.NotOffered)
        assertEquals(record, slice.copyStore.sentRecords.single { it.id == record.id })
        assertTrue(slice.copyStore.reviewDecisions.isEmpty())
        assertTrue(slice.review.decideUnknownOutcome(bought, inTheBudgetApp = true) is ReviewOutcome.Stored)
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001", "BR-006"])
    @DisplayName("A13 step 3, BR-001 (review of C3's third round, item 2): a reason that arises after \"It is not\" and before its Re-upload is sent voids the Re-upload; \"It is in the Budget App\" and the withdrawal are offered, and \"It is in\" records Operator Confirmed and clears the Re-upload")
    fun aReasonAfterItIsNotOffersItIsIn() = runTest {
        val (bought, record) = unknownThatCannotBeRetried()
        slice.review.decideUnknownOutcome(bought, inTheBudgetApp = false)
        unknownImportsInHealthSavings(1)
        compare()
        assertEquals(TransactionStatus.DecisionNoLongerHolds, status(bought))

        val shown = sheet(bought)
        assertTrue(shown.itIsInOffered)
        assertFalse(shown.itIsNotOffered)
        assertTrue(shown.canWithdraw)

        assertTrue(slice.review.decideUnknownOutcome(bought, inTheBudgetApp = true) is ReviewOutcome.Stored)
        assertEquals(SentRecordOutcome.OperatorConfirmed, slice.copyStore.sentRecords.single { it.id == record.id }.outcome)
        assertTrue(slice.copyStore.reviewDecisions.isEmpty())
        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(bought))
    }

    /** One state of A13 ([answers]: the Operator's answers in order, null for "the reason arises here") with [imports] of Slussen's own unknown Imports, as its sheet shows it. */
    private suspend fun a13State(imports: Int, steps: List<String>): ReviewSheet {
        val (bought, _) = unknownThatCannotBeRetried()
        steps.forEach { step ->
            when (step) {
                "reason" -> {
                    unknownImportsInHealthSavings(imports)
                    compare()
                }
                "in" -> slice.review.decideUnknownOutcome(bought, inTheBudgetApp = true)
                "not" -> slice.review.decideUnknownOutcome(bought, inTheBudgetApp = false)
                "withdraw" -> slice.review.withdrawUnknownOutcome(bought)
            }
        }
        return sheet(bought)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13, BR-001 (review of C3's third round, item 2): over the reasons and every order of the answers and their withdrawal, no state of A13 is left without a choice, and \"It is not\" is never offered while a reason applies")
    fun noStateOfA13IsWithoutAChoice() = runTest {
        val orders = listOf(
            listOf("reason"), listOf("reason", "in"), listOf("reason", "not"), listOf("not", "reason"), listOf("in", "reason"),
            listOf("not", "reason", "withdraw"), listOf("in", "reason", "withdraw"), listOf("not", "reason", "in"), listOf("not", "reason", "in", "withdraw"),
            listOf("not", "withdraw", "reason"), listOf("in", "withdraw", "reason"),
        )
        val stuck = mutableListOf<String>()
        listOf(0, 1, 2).forEach { imports ->
            orders.forEach { order ->
                val shown = UC004ReviewDecisionsWithSentRecordsTest().a13State(imports, order)
                val offers = shown.choices.isNotEmpty() || shown.itIsInOffered || shown.itIsNotOffered || shown.canWithdraw || shown.canClear || shown.locked
                if (!offers) stuck += "$imports imports, $order: no choice (${shown.status})"
                if (imports > 0 && order.last() == "reason" && shown.itIsNotOffered) stuck += "$imports imports, $order: \"It is not\" offered against a reason"
            }
        }
        assertEquals(emptyList<String>(), stuck)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A13: Unknown Outcome That Cannot Be Retried", businessRules = ["BR-001"])
    @DisplayName("A13 step 3 (review of C3's third round, item 5): \"It is not\" for a linked send is not withdrawn once a Bank Transaction that could be its other side, no Transfer Leg of it, was sent since the answer")
    fun itIsNotIsNotWithdrawnOnceALateSideWasSentSince() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val leg = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        sent(leg, "Checking", SentRecordOutcome.Unknown, asTransfer = true, sentAt = slice.clock.instant())
        slice.budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(
            ExampleData.budgetsRead().map { budget ->
                if (budget.reference == "budget-household") budget.copy(budgetAccounts = budget.budgetAccounts.filterNot { it.reference == "ba-checking" }) else budget
            },
        )
        compare()
        slice.review.decideUnknownOutcome(leg, inTheBudgetApp = false)
        slice.clock.advance(Duration.ofDays(30))
        val later = stored(reserve, "TX-2", LocalDate.of(2026, 11, 12), amount(500))
        compare()
        assertTrue(sheet(leg).canWithdraw)

        slice.clock.advance(Duration.ofMinutes(5))
        sent(later, "Reserve Savings", SentRecordOutcome.Written, sentAt = slice.clock.instant())

        assertFalse(sheet(leg).canWithdraw)
        assertTrue(slice.review.withdrawUnknownOutcome(leg) is ReviewOutcome.NotOffered)
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A1: Import Anyway", businessRules = ["BR-001", "BR-006"])
    @DisplayName("BR-001, BR-006 (review of C3's third round, item 7): a late side without a Stable Reference whose Transfer Counterpart is in the copy offers Import Anyway, which keeps that counterpart and holds at later Comparisons")
    fun aLateSideWithoutAStableReferenceKeepsItsCounterpart() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val leg = stored(checking, "TX-1", oct12, amount(-500), payee = "ONLINE TRANSFER TO RESERVE")
        compare()
        sent(leg, "Checking", SentRecordOutcome.Written, asTransfer = true, sentAt = slice.clock.instant())
        slice.clock.advance(Duration.ofDays(30))
        answers["budget-household"] = listOf(
            read("ynab-l", oct12, amount(-500), importIdentifier = identifier("TX-1"), link = TransferLink("ynab-c", "ba-reserve")),
            read("ynab-c", oct12, amount(500), account = "ba-reserve", entry = EntryKind.TransferSide, link = TransferLink("ynab-l", "ba-checking")),
        )
        val late = stored(reserve, null, LocalDate.of(2026, 11, 12), amount(500))
        compare()

        val shown = sheet(late)
        assertEquals(listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer, ReviewChoice.AlreadyPresent), shown.choices)
        assertEquals(ReviewOutcome.Stored(ReviewChoice.ImportAnyway, TransactionStatus.New), slice.review.decide(late, ReviewChoice.ImportAnyway))
        assertEquals("ynab-c", slice.copyStore.reviewDecisions.single().ruledOn)
        compare()
        assertEquals(TransactionStatus.New, status(late))
    }

    @Test
    @UseCase(id = "UC-004", scenario = "A4: Transaction Needs Review or Its Transfer Counterpart Changed", businessRules = ["BR-001", "BR-002"])
    @DisplayName("BR-001 (review of C3's third round, decided without asking): for its Import Identifier held only in another Budget Account, Already Present choosing that transaction is offered beside Import Anyway and Defer, and writes nothing")
    fun heldElsewhereOffersAlreadyPresent() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val bought = stored(checking, "TX-1", oct12, amount(-20))
        answers["budget-household"] = listOf(read("ynab-9", oct12, amount(-20), account = "ba-reserve", importIdentifier = identifier("TX-1")))
        compare()
        assertEquals(TransactionStatus.NeedsReview, status(bought))

        assertEquals(listOf(ReviewChoice.ImportAnyway, ReviewChoice.Defer, ReviewChoice.AlreadyPresent), sheet(bought).choices)
        assertEquals(ReviewOutcome.Stored(ReviewChoice.AlreadyPresent, TransactionStatus.AlreadyInBudgetApp), slice.review.decide(bought, ReviewChoice.AlreadyPresent, "ynab-9"))
        assertTrue(slice.copyStore.sentRecords.isEmpty())
    }
}
