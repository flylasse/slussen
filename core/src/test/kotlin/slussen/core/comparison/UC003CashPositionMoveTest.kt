package slussen.core.comparison

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.JournalEventKind
import slussen.core.port.ReviewChoice
import slussen.core.port.StoredReviewDecision
import slussen.core.port.TransactionStatus
import slussen.core.port.TransferDecision
import slussen.core.review.ReviewOutcome
import slussen.core.status.NotYetUploaded
import slussen.core.status.StatusReason
import slussen.core.transfer.TransferChoice
import slussen.core.upload.Preparation
import slussen.core.upload.UploadScope
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.EveryStatusScenario
import slussen.testing.ExampleData.amount
import slussen.testing.TestSlice
import java.time.Duration
import java.time.LocalDate

/**
 * UC-003 BR-022, A8 (S-B-132): a line the Data Provider's part knows as a move within the Bank Account's own cash position
 * is Cash Position Move: shown with its reason, never uploaded, no Transfer Leg. The part of this test is a fake that
 * knows `REINVESTMENT ` lines of the invented Aurora Custody. Every name, amount and identifier is invented (C-005).
 */
@DisplayName("UC-003: Compare With the Budget App, Cash Position Move")
class UC003CashPositionMoveTest {
    private val slice = TestSlice()
    private val scenario = EveryStatusScenario(slice)
    private val oct13: LocalDate = LocalDate.of(2026, 10, 13)
    private val oct14: LocalDate = LocalDate.of(2026, 10, 14)

    private fun partKnowsReinvestments() {
        slice.feeds.cashPositionMoves = { bank, payee, amount ->
            bank == "Aurora Custody" && payee.orEmpty().startsWith("REINVESTMENT ") && amount.thousandths < 0
        }
    }

    /** A Bank Account Kestrel Feeds names the Bank [providerBank] for, or none; the Operator calls its Bank Kestrel Bank. */
    private suspend fun bankAccount(name: String, budgetAccount: String, providerBank: String?, startDate: LocalDate? = null): Long {
        val id = scenario.addBankAccount(name, budgetAccount, BankAccountType.Savings, startDate = startDate)
        val bankId = providerBank?.let { slice.connectionStore.bankNamed(it).id }
        slice.connectionStore.bankAccountList.replaceAll { if (it.id == id) it.copy(providerBankId = bankId) else it }
        return id
    }

    private fun status(id: Long): TransactionStatus? = slice.importStatusStore.bankTransactions.single { it.id == id }.status

    private fun transferId(id: Long): Long? = slice.importStatusStore.bankTransactions.single { it.id == id }.transferId

    private suspend fun compare() {
        assertTrue(slice.comparison.readAgain() is ComparisonStart.Ran)
    }

    /** The Bank Transactions an Upload Plan of Household, prepared now, would write. */
    private suspend fun planned(): Set<Long> {
        val household = slice.connectionStore.budgets().single { it.name == "Household" }.id
        // The scenario stores Import Identifiers of version 1, which no plan holds (ADR-008 §2a); every one gets its own of version 2, the lines put back too.
        val keys = slice.connectionStore.bankAccountList.associate { it.id to it.importIdentifierKey }
        slice.importStatusStore.bankTransactions.replaceAll {
            it.copy(importIdentifier = ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(keys.getValue(it.bankAccountId), "example-feeds", "TX-${it.id}")))
        }
        val prepared = slice.uploads.prepare(UploadScope.WholeBudget(household))
        assertTrue(prepared is Preparation.Prepared, "$prepared")
        return (prepared as Preparation.Prepared).items.mapNotNull { it.storedBankTransaction }.toSet()
    }

    private suspend fun counts(): NotYetUploaded {
        val household = slice.connectionStore.budgets().single { it.name == "Household" }.id
        return slice.status.workspace(household).summary.notYetUploaded
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A8: Cash Position Move", businessRules = ["BR-001", "BR-014", "BR-022"], requirements = ["NFR-002"])
    @DisplayName("A8, BR-022: a dividend put back into the Bank Account's own cash is Cash Position Move, still shown with that reason and never eligible; the dividend itself is New; the same text at another Bank, or where the Data Provider names no Bank, is an ordinary Bank Transaction")
    fun aReinvestmentIsShownAndNeverUploaded() = runTest {
        partKnowsReinvestments()
        scenario.serve()
        val custody = bankAccount("Aurora Health", "Reserve Savings", "Aurora Custody")
        val dividend = scenario.store("dividend", custody, oct14, amount(4, 500), "DIVIDEND RECEIVED EXAMPLE CASH FUND")
        val putBack = scenario.store("put-back", custody, oct14, amount(-4, 500), "REINVESTMENT EXAMPLE CASH FUND")
        val elsewhere = scenario.store("elsewhere", bankAccount("Kestrel Checking", "Checking", "Kestrel Bank"), oct14, amount(-7), "REINVESTMENT EXAMPLE CASH FUND")
        val unnamed = scenario.store("unnamed", bankAccount("Joint", "Checking", null), oct13, amount(-8), "REINVESTMENT EXAMPLE CASH FUND")
        scenario.answerHousehold(emptyList())

        compare()

        assertEquals(TransactionStatus.New, status(dividend))
        assertEquals(TransactionStatus.CashPositionMove, status(putBack))
        assertEquals(TransactionStatus.New, status(elsewhere))
        assertEquals(TransactionStatus.New, status(unnamed))
        assertEquals(NotYetUploaded(3, 0), counts())
        val lines = slice.bankAccountTransactions.of(custody).weeks.flatMap { it.lines }
        assertEquals(setOf(dividend, putBack), lines.map { it.key.id }.toSet())
        val line = lines.single { it.key.id == putBack }
        assertEquals(StatusReason.CashPositionMove, line.reason)
        assertEquals(false, line.eligible)
        // The Upload Plan itself holds the dividend and the two ordinary ones, never the line put back.
        assertEquals(setOf(dividend, elsewhere, unnamed), planned())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A8: Cash Position Move", businessRules = ["BR-022"])
    @DisplayName("BR-022: the status reaches a Bank Transaction stored and compared before the part knew the line, at the next Comparison, and the change is in the Decision Journal")
    fun oneStoredEarlierGetsTheStatusToo() = runTest {
        scenario.serve()
        val putBack = scenario.store("put-back", bankAccount("Aurora Health", "Reserve Savings", "Aurora Custody"), oct14, amount(-4, 500), "REINVESTMENT EXAMPLE CASH FUND")
        scenario.answerHousehold(emptyList())
        compare()
        assertEquals(TransactionStatus.New, status(putBack))

        partKnowsReinvestments()
        compare()

        assertEquals(TransactionStatus.CashPositionMove, status(putBack))
        assertTrue(slice.journalRecorder.entries.any { it.eventKind == JournalEventKind.StatusChanged && "Cash Position Move" in it.details })
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A8: Cash Position Move", businessRules = ["BR-022"])
    @DisplayName("BR-022 (S-B-133): lines into and out of the core account, stored as New or as a Transfer Leg before the part knew them, become Cash Position Move at the next Comparison and leave the Upload Plan, one that comes in too, and pair with nothing; the contribution and the payment behind them stay")
    fun movesIntoAndOutOfTheCoreAccountStoredEarlier() = runTest {
        scenario.serve()
        val custody = bankAccount("Aurora Health", "Reserve Savings", "Aurora Custody")
        val checking = bankAccount("Kestrel Checking", "Checking", "Kestrel Bank")
        val contribution = scenario.store("contribution", custody, oct14, amount(50), "CONTRIBUTION")
        val into = scenario.store("into", custody, oct14, amount(-50), "PURCHASE INTO CORE ACCOUNT")
        val payment = scenario.store("payment", custody, oct13, amount(-12), "EXAMPLE PHARMACY")
        val from = scenario.store("from", custody, oct13, amount(12), "REDEMPTION FROM CORE ACCOUNT")
        val fromAlone = scenario.store("from-alone", custody, oct13, amount(9), "REDEMPTION FROM CORE ACCOUNT")
        val transferOut = scenario.store("transfer-out", checking, oct13, amount(-12), "INTERNET TRANSFER")
        scenario.answerHousehold(emptyList())
        compare()
        assertEquals(TransactionStatus.New, status(into))
        assertEquals(TransactionStatus.New, status(fromAlone))
        assertEquals(TransactionStatus.TransferLeg, status(from))

        slice.feeds.cashPositionMoves = { bank, payee, _ ->
            bank == "Aurora Custody" && payee in setOf("PURCHASE INTO CORE ACCOUNT", "REDEMPTION FROM CORE ACCOUNT")
        }
        compare()

        assertEquals(listOf(TransactionStatus.CashPositionMove), listOf(into, from, fromAlone).map(::status).distinct())
        assertEquals(listOf(TransactionStatus.New), listOf(contribution, payment, transferOut).map(::status).distinct())
        assertNull(transferId(from))
        assertEquals(setOf(contribution, payment, transferOut), planned())
        val shown = slice.bankAccountTransactions.of(custody).weeks.flatMap { it.lines }.associateBy { it.key.id }
        assertEquals(setOf(contribution, into, payment, from, fromAlone), shown.keys)
        assertEquals(listOf(StatusReason.CashPositionMove), listOf(into, from, fromAlone).map { shown.getValue(it).reason }.distinct())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A8: Cash Position Move", businessRules = ["BR-001", "BR-003", "BR-022"])
    @DisplayName("BR-001, BR-022: Cash Position Move comes after Already In Budget App and before Before Start Date, Too Old and In The Future; a line of a Bank Account fed by Transaction Files is not judged by a Data Provider's part")
    fun itsPlaceInTheOrder() = runTest {
        partKnowsReinvestments()
        scenario.serve()
        val custody = bankAccount("Aurora Health", "Reserve Savings", "Aurora Custody", startDate = LocalDate.of(2026, 10, 2))
        val text = "REINVESTMENT EXAMPLE CASH FUND"
        val sent = scenario.store("sent", custody, oct14, amount(-1), text)
        val beforeStart = scenario.store("before-start", custody, LocalDate.of(2026, 10, 1), amount(-2), text)
        val tooOld = scenario.store("too-old", custody, LocalDate.of(2026, 10, 3), amount(-3), text)
        val future = scenario.store("future", custody, LocalDate.of(2026, 10, 16), amount(-4), text)
        val fromFiles = bankAccount("Aurora Files", "Checking", "Aurora Custody")
        slice.connectionStore.bankAccountList.replaceAll {
            if (it.id == fromFiles) it.copy(dataProviderId = null, fileFormatId = slice.plugins.fileFormats.single().id, balanceDataProviderId = slice.feedsId) else it
        }
        val ofFile = scenario.store("of-file", fromFiles, oct14, amount(-5), text)
        scenario.answerHousehold(listOf(scenario.read("y-1", oct14, amount(-1), "Example", account = "ba-reserve", importIdentifier = scenario.identifier("sent"))))

        compare()

        assertEquals(TransactionStatus.AlreadyInBudgetApp, status(sent))
        assertEquals(listOf(TransactionStatus.CashPositionMove), listOf(beforeStart, tooOld, future).map(::status).distinct())
        assertEquals(TransactionStatus.New, status(ofFile))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A8: Cash Position Move", businessRules = ["BR-022"])
    @DisplayName("UC-004 BR-006, UC-003 BR-022: a Cash Position Move offers no Review Decision; one taken before is kept and can be cleared, and does not make it eligible")
    fun noReviewDecisionUploadsIt() = runTest {
        partKnowsReinvestments()
        scenario.serve()
        val custody = bankAccount("Aurora Health", "Reserve Savings", "Aurora Custody")
        val putBack = scenario.store("put-back", custody, oct14, amount(-4, 500), "REINVESTMENT EXAMPLE CASH FUND")
        val ordinary = scenario.store("ordinary", custody, oct13, amount(9), "CONTRIBUTION")
        val decided = scenario.store("decided", custody, oct13, amount(-5), "REINVESTMENT EXAMPLE CASH FUND", reference = null)
        slice.copyStore.reviewDecisions += StoredReviewDecision(decided, ReviewChoice.ImportAnyway, null, slice.clock.instant())
        scenario.answerHousehold(emptyList())
        compare()

        assertEquals(TransactionStatus.CashPositionMove, status(putBack))
        assertEquals(TransactionStatus.CashPositionMove, status(decided))
        assertEquals(ReviewOutcome.NotOffered(emptyList()), slice.review.decide(putBack, ReviewChoice.ImportAnyway))
        assertEquals(1, slice.copyStore.reviewDecisions.size)
        assertEquals(NotYetUploaded(1, 0), counts())
        assertEquals(ReviewOutcome.Stored(null, TransactionStatus.CashPositionMove), slice.review.clear(decided))
        assertTrue(slice.copyStore.reviewDecisions.isEmpty())
        slice.copyStore.reviewDecisions += StoredReviewDecision(decided, ReviewChoice.ImportAnyway, null, slice.clock.instant())
        assertEquals(setOf(ordinary), planned())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A8: Cash Position Move", businessRules = ["BR-022"])
    @DisplayName("UC-005 BR-002, UC-003 BR-022: a Cash Position Move is never paired with an equal and opposite Bank Transaction, although that one matches a Bank Transfer Description")
    fun neverATransferLeg() = runTest {
        partKnowsReinvestments()
        scenario.serve()
        val checking = bankAccount("Kestrel Checking", "Checking", "Kestrel Bank")
        val received = scenario.store("received", checking, oct14, amount(4, 500), "INTERNET TRANSFER")
        val putBack = scenario.store("put-back", bankAccount("Aurora Health", "Reserve Savings", "Aurora Custody"), oct14, amount(-4, 500), "REINVESTMENT EXAMPLE CASH FUND")
        scenario.answerHousehold(emptyList())

        compare()

        assertEquals(TransactionStatus.New, status(received))
        assertEquals(TransactionStatus.CashPositionMove, status(putBack))
        assertTrue(slice.copyStore.transfers.isEmpty())
        assertNull(transferId(putBack))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A8: Cash Position Move", businessRules = ["BR-022"])
    @DisplayName("UC-005 BR-002, BR-005: a Cash Position Move does not join a Lonely Transfer the Operator confirmed as its arriving other side")
    fun neverJoinsALonelyTransfer() = runTest {
        partKnowsReinvestments()
        scenario.serve()
        val custody = bankAccount("Aurora Health", "Reserve Savings", "Aurora Custody")
        val checking = bankAccount("Kestrel Checking", "Checking", "Kestrel Bank")
        val reserveAccount = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == "Reserve Savings" }.id
        slice.connectionStore.link(checking, transferPartner = reserveAccount)
        val received = scenario.store("received", checking, oct14, amount(4, 500), "INTERNET TRANSFER")
        scenario.answerHousehold(emptyList())
        compare()
        slice.transferDecisions.decide(received, TransferChoice.Confirm)
        assertEquals(TransferDecision.Confirmed, slice.copyStore.transfers.single().decision)

        val putBack = scenario.store("put-back", custody, oct14, amount(-4, 500), "REINVESTMENT EXAMPLE CASH FUND")
        slice.clock.advance(Duration.ofMinutes(5))
        compare()

        assertEquals(TransactionStatus.CashPositionMove, status(putBack))
        assertNull(transferId(putBack))
        assertEquals(TransactionStatus.TransferLeg, status(received))
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A8: Cash Position Move", businessRules = ["BR-022"])
    @DisplayName("UC-005 BR-002, BR-010: a Transfer detected before the part knew the line is released; one the Operator confirmed stays stored and is in no Upload Plan")
    fun aTransferDetectedEarlier() = runTest {
        scenario.serve()
        val checking = bankAccount("Kestrel Checking", "Checking", "Kestrel Bank")
        val custody = bankAccount("Aurora Health", "Reserve Savings", "Aurora Custody")
        val received = scenario.store("received", checking, oct14, amount(4, 500), "INTERNET TRANSFER")
        val putBack = scenario.store("put-back", custody, oct14, amount(-4, 500), "REINVESTMENT EXAMPLE CASH FUND")
        val confirmed = scenario.store("received-2", checking, oct13, amount(6), "INTERNET TRANSFER")
        val putBackToo = scenario.store("put-back-2", custody, oct13, amount(-6), "REINVESTMENT EXAMPLE CASH FUND")
        scenario.answerHousehold(emptyList())
        compare()
        assertEquals(TransactionStatus.TransferLeg, status(putBack))
        slice.transferDecisions.decide(confirmed, TransferChoice.Confirm)

        partKnowsReinvestments()
        compare()

        assertEquals(TransactionStatus.CashPositionMove, status(putBack))
        assertNull(transferId(putBack))
        assertEquals(TransactionStatus.New, status(received))
        assertEquals(TransactionStatus.CashPositionMove, status(putBackToo))
        assertEquals(transferId(confirmed), transferId(putBackToo))
        assertEquals(NotYetUploaded(1, 0), counts())
        assertEquals(setOf(received), planned())
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A8: Cash Position Move", businessRules = ["BR-022"])
    @DisplayName("UC-005 BR-016, UC-003 BR-022: choosing another Budget Account never pairs with a Cash Position Move; the Transfer becomes a Lonely Transfer towards it, which can be uploaded")
    fun neverTheOtherSideOfAChosenBudgetAccount() = runTest {
        partKnowsReinvestments()
        scenario.serve()
        val checking = bankAccount("Kestrel Checking", "Checking", "Kestrel Bank")
        val putBack = scenario.store("put-back", bankAccount("Aurora Health", "Reserve Savings", "Aurora Custody"), oct14, amount(-4, 500), "REINVESTMENT EXAMPLE CASH FUND")
        val accounts = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.associate { it.name to it.id }
        scenario.addBankAccount("Pinecrest Card", "Rewards Card", BankAccountType.CreditCard)
        slice.connectionStore.link(checking, transferPartner = accounts.getValue("Rewards Card"))
        val received = scenario.store("received", checking, oct14, amount(4, 500), "INTERNET TRANSFER")
        scenario.answerHousehold(emptyList())
        compare()
        assertEquals(TransactionStatus.TransferLeg, status(received))

        slice.transferDecisions.decide(received, TransferChoice.ChooseBudgetAccount(accounts.getValue("Reserve Savings"), keep = false))

        assertEquals(TransferDecision.BudgetAccountChosen, slice.copyStore.transfers.single().decision)
        assertNull(transferId(putBack))
        assertEquals(TransactionStatus.CashPositionMove, status(putBack))
        assertEquals(TransactionStatus.TransferLeg, status(received))
        assertEquals(setOf(received), planned())
    }
}
