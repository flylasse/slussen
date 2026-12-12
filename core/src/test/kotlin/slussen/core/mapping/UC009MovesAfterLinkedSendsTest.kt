package slussen.core.mapping

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.comparison.ComparisonStart
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.SentRecordOutcome
import slussen.core.port.SentThrough
import slussen.core.port.StableReferenceKind
import slussen.core.port.StoredAccountMapping
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredSentRecord
import slussen.core.port.TransactionStatus
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import slussen.testing.ExampleData.amount
import slussen.testing.TestSlice
import java.time.Duration
import java.time.LocalDate

/**
 * Manage Account Mappings (UC-009) after a Transfer Leg was sent as a linked transfer through another Bank Account
 * (build-out phase C3; BR-003 as amended by S-B-71, W4-08): the send counts for the Account Mapping whose Budget Account
 * its Transfer names for the other side, whether or not its Transfer Counterpart is recorded. Invented data only.
 */
@DisplayName("UC-009: Manage Account Mappings, after a linked send")
class UC009MovesAfterLinkedSendsTest {
    private var slice = TestSlice()
    private val now = slice.clock.instant()
    private var nextId = 5000L

    private suspend fun budgetAccountId(name: String): Long = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id

    private suspend fun bankAccount(name: String, budgetAccountName: String, transferPartner: String? = null): Long {
        val id = nextId++
        slice.connectionStore.bankAccountList += StoredBankAccount(
            id, "00000000-0000-4000-8000-%012d".format(id), slice.connectionStore.bankNamed("Kestrel Bank").id, null, slice.feedsId, null, null,
            name, USD, BankAccountType.Checking, null, "acct-$id", null, null, now.minus(Duration.ofDays(30)), false, null,
            transferPartner?.let { budgetAccountId(it) }, StoredAccountMapping(nextId++, id, budgetAccountId(budgetAccountName), null),
            importIdentifierKey = slussen.core.identity.IdentifierKeys.generated("00000000-0000-4000-8000-%012d".format(id)),
        )
        return id
    }

    /** Kestrel Checking paid 500.00 to Reserve Savings, its Transfer Partner, sent as a linked transfer with [outcome]. Returns Kestrel Reserve. */
    private suspend fun linkedSend(outcome: SentRecordOutcome): Long {
        slice.enterCredentials()
        val listed = ExampleData.budgetsRead().map { budget ->
            BudgetToServe(budget.reference, budget.name, budget.currency, budget.budgetAccounts.map { BudgetAccountToStore(it.reference, it.name, it.balance) })
        }
        slice.connectionStore.serveBudgets(listed, listed.map { it.budgetAppReference }.toSet(), now.minus(Duration.ofDays(3)))
        val checking = bankAccount("Kestrel Checking", "Checking", transferPartner = "Reserve Savings")
        val reserve = bankAccount("Kestrel Reserve", "Reserve Savings")
        val leg = nextId++
        slice.importStatusStore.bankTransactions += StoredBankTransaction(
            leg, checking, "TX-1", StableReferenceKind.Supplied, 1,
            ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(null, "example-feeds", "TX-1")),
            LocalDate.of(2026, 10, 12), amount(-500), USD, "ONLINE TRANSFER TO RESERVE", null, now.minus(Duration.ofHours(1)), null, null,
        )
        assertEquals(true, slice.comparison.readAgain() is ComparisonStart.Ran)
        assertEquals(TransactionStatus.TransferLeg, slice.importStatusStore.bankTransactions.single { it.id == leg }.status)
        slice.copyStore.sentRecords += StoredSentRecord(leg, budgetAccountId("Checking"), sentAsTransfer = true, outcome = outcome, sentAt = now, id = 300)
        return reserve
    }

    @Test
    @UseCase(id = "UC-009", scenario = "A8: Move an Account Mapping or Map a Bank Account Again", businessRules = ["BR-003"])
    @DisplayName("BR-003 (S-B-71 as amended, W4-08): a linked send through another Bank Account counts for the Account Mapping its Transfer names for the other side, whether or not a Transfer Counterpart is recorded: moving that mapping asks first, for an unknown outcome too")
    fun aLinkedSendLocksTheMappingOfItsOtherSide() = runTest {
        listOf(SentRecordOutcome.Written, SentRecordOutcome.Unknown, SentRecordOutcome.NotYetKnown, SentRecordOutcome.AlreadyPresent).forEach { outcome ->
            slice = TestSlice()
            val reserve = linkedSend(outcome)
            assertEquals(SentThrough(1, 0), slice.mappings.moveSheet(reserve)!!.sentThrough, outcome.text)
            assertEquals(MoveOutcome.ToConfirm(SentThrough(1, 0)), slice.mappings.move(reserve, budgetAccountId("Rewards Card")), outcome.text)
            assertEquals(MoveOutcome.ToConfirm(SentThrough(1, 0)), slice.mappings.remove(reserve), outcome.text)
        }
    }

    @Test
    @UseCase(id = "UC-009", scenario = "A8: Move an Account Mapping or Map a Bank Account Again", businessRules = ["BR-003"])
    @DisplayName("BR-003: a linked send the Budget App rejected was not written and locks nothing on the other side")
    fun aRejectedLinkedSendLocksNothing() = runTest {
        val reserve = linkedSend(SentRecordOutcome.Rejected)

        assertEquals(SentThrough.NONE, slice.mappings.moveSheet(reserve)!!.sentThrough)
        assertEquals(MoveOutcome.Stored(statusesGiven = true), slice.mappings.move(reserve, budgetAccountId("Rewards Card")))
    }

    @Test
    @UseCase(id = "UC-009", scenario = "A8: Move an Account Mapping or Map a Bank Account Again", businessRules = ["BR-015"])
    @DisplayName("BR-015 (S-B-89, audit finding 1(c)): a move clears, in its own storage operation, every Import Anyway of the Bank Account's Bank Transactions not sent, since it was decided under another mapping; a Defer is kept")
    fun aMoveClearsTheImportAnywayOfTransactionsNotSent() = runTest {
        val reserve = linkedSend(SentRecordOutcome.Rejected)
        val decided = nextId++
        val deferred = nextId++
        listOf(decided, deferred).forEach { id ->
            slice.importStatusStore.bankTransactions += StoredBankTransaction(
                id, reserve, "TX-$id", StableReferenceKind.Supplied, 1,
                ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(null, "example-feeds", "TX-$id")),
                LocalDate.of(2026, 10, 13), amount(-7), USD, "PLANTED-PAYEE", null, now.minus(Duration.ofHours(1)), null, null,
            )
        }
        slice.copyStore.reviewDecisions += slussen.core.port.StoredReviewDecision(decided, slussen.core.port.ReviewChoice.ImportAnyway, null, now)
        slice.copyStore.reviewDecisions += slussen.core.port.StoredReviewDecision(deferred, slussen.core.port.ReviewChoice.Defer, null, now)

        assertEquals(MoveOutcome.Stored(statusesGiven = true), slice.mappings.move(reserve, budgetAccountId("Rewards Card")))

        assertEquals(listOf(deferred), slice.copyStore.reviewDecisions.map { it.storedBankTransaction })
    }

    @Test
    @UseCase(id = "UC-009", scenario = "A8: Move an Account Mapping or Map a Bank Account Again", businessRules = ["BR-003"])
    @DisplayName("BR-003 (S-B-91): a linked send the Operator set aside counts in no lock of the other side's Account Mapping")
    fun aSetAsideLinkedSendLocksNothing() = runTest {
        val reserve = linkedSend(SentRecordOutcome.OperatorSetAside)

        assertEquals(SentThrough.NONE, slice.mappings.moveSheet(reserve)!!.sentThrough)
    }

    @Test
    @UseCase(id = "UC-009", scenario = "A8: Move an Account Mapping or Map a Bank Account Again", businessRules = ["BR-015"])
    @DisplayName("BR-015, UC-004 BR-005 (review of C3's third round, item 4): each Import Anyway a move clears is recorded in the Decision Journal with its Bank Account and Import Identifier, never a payee or memo")
    fun aMoveJournalsTheImportAnywayItClears() = runTest {
        val reserve = linkedSend(SentRecordOutcome.Rejected)
        val decided = nextId++
        val identifier = ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(null, "example-feeds", "TX-$decided"))
        slice.importStatusStore.bankTransactions += StoredBankTransaction(
            decided, reserve, "TX-$decided", StableReferenceKind.Supplied, 1, identifier,
            LocalDate.of(2026, 10, 13), amount(-7), USD, "PLANTED-PAYEE", "PLANTED-MEMO", now.minus(Duration.ofHours(1)), null, null,
        )
        slice.copyStore.reviewDecisions += slussen.core.port.StoredReviewDecision(decided, slussen.core.port.ReviewChoice.ImportAnyway, null, now)
        val journaled = slice.journalRecorder.entries.size

        slice.mappings.move(reserve, budgetAccountId("Rewards Card"))

        val cleared = slice.journalRecorder.entries.drop(journaled).filter { it.eventKind == slussen.core.port.JournalEventKind.OperatorDecision }
        assertEquals(1, cleared.size, "${slice.journalRecorder.entries.drop(journaled)}")
        assertEquals(identifier, cleared.single().importIdentifier)
        assertTrue("Import Anyway" in cleared.single().details && "cleared" in cleared.single().details, cleared.single().details)
        assertFalse("PLANTED" in cleared.single().details, cleared.single().details)
    }
}
