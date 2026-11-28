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
        ExampleData.MATCHING_DATE_WINDOW_DAYS, budgetAppRefusesReusedImportIdentifier = false,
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
        )
        return id
    }

    private fun identifier(reference: String) =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference("example-feeds", reference))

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
            ExampleData.MATCHING_DATE_WINDOW_DAYS, budgetAppRefusesReusedImportIdentifier = false, notListed = { slice.comparisonNotices.budgetAccountsNotListed() },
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
}
