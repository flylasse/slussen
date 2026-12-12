package slussen.core.firstupload

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.connection.BudgetsRead
import slussen.core.identity.IdentifierKeys
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.JournalEventKind
import slussen.core.port.NumberSetting
import slussen.core.port.StableReferenceKind
import slussen.core.port.StoredAccountMapping
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.TransactionStatus
import slussen.pluginapi.budgetapp.BudgetAccountRead
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.BudgetRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.ReadState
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
 * The set-up both First Upload Matching test classes share (UC-008 A9; UC-003 BR-016, BR-019): Household, Summer House
 * and Care Fund as the Budget App lists them, Kestrel Checking mapped into Household, scripted reads of the Budget App,
 * and Start First Upload Matching of the slice. Invented data only (C-005).
 */
abstract class FirstUploadMatchingFixture {
    protected val slice = TestSlice()
    protected val now: Instant = slice.clock.instant()
    protected var nextId = 6000L
    protected val oct12: LocalDate = LocalDate.of(2026, 10, 12)
    protected val oct13: LocalDate = LocalDate.of(2026, 10, 13)

    /** What the Budget App answers for each Budget, by its reference, to a read with a cursor and to one without. */
    protected val answers = mutableMapOf<String, List<BudgetAppTransactionRead>>()
    protected val firstReadAnswers = mutableMapOf<String, List<BudgetAppTransactionRead>>()
    protected val failing = mutableSetOf<String>()
    protected var cursor = 0

    protected val start = slice.startFirstUploadMatching

    /** Household, Summer House and Care Fund served; every read answers [answers], a first read [firstReadAnswers] when given. */
    protected suspend fun ready(served: Set<String> = setOf("budget-household", "budget-summer", "budget-care"), credentials: Boolean = true) {
        if (credentials) slice.enterCredentials()
        val listed = ExampleData.budgetsRead().map { budget ->
            BudgetToServe(budget.reference, budget.name, budget.currency, budget.budgetAccounts.map { BudgetAccountToStore(it.reference, it.name, it.balance) })
        }
        slice.connectionStore.serveBudgets(listed, served, now.minus(Duration.ofDays(3)))
        slice.budgetApp.reader.changesAnswer = { asked ->
            if (asked.budgetReference in failing) {
                ReadResult.TransientFailure(FailureKind.ServiceUnavailable)
            } else {
                val held = if (asked.since == null) firstReadAnswers[asked.budgetReference] ?: answers[asked.budgetReference] else answers[asked.budgetReference]
                ReadResult.Answered(ChangeSet(held.orEmpty(), ChangeCursor("c-${cursor++}")))
            }
        }
    }

    protected suspend fun budgetAccountId(name: String): Long = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id

    protected suspend fun budget(name: String) = slice.connectionStore.budgets().single { it.name == name }

    /** Kestrel Checking, added with its `P:` key and mapped to Checking. */
    protected suspend fun checking(): Long {
        val id = nextId++
        slice.connectionStore.bankAccountList += StoredBankAccount(
            id = id,
            generatedIdentifier = "00000000-0000-4000-8000-%012d".format(id),
            bankId = slice.connectionStore.bankNamed("Kestrel Bank").id,
            providerBankId = null,
            dataProviderId = slice.feedsId,
            fileFormatId = null,
            balanceDataProviderId = null,
            name = "Kestrel Checking",
            currency = USD,
            type = BankAccountType.Checking,
            startDate = null,
            providerReference = "acct-4410",
            bankAccountFingerprint = null,
            balanceProviderReference = null,
            identifiedAt = now.minus(Duration.ofDays(30)),
            retired = false,
            fundedByBudgetAccountId = null,
            transferPartnerBudgetAccountId = null,
            mapping = StoredAccountMapping(nextId++, id, budgetAccountId("Checking"), null),
            importIdentifierKey = IdentifierKeys.generated("00000000-0000-4000-8000-%012d".format(id)),
        )
        return id
    }

    protected suspend fun identifier(bankAccountId: Long, reference: String): String {
        val key = slice.connectionStore.bankAccountList.single { it.id == bankAccountId }.importIdentifierKey
        return ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(key, "example-feeds", reference))
    }

    /** A Bank Transaction a Fetch stored, not compared yet. */
    protected suspend fun stored(bankAccountId: Long, reference: String, date: LocalDate, amount: Amount): Long {
        val id = nextId++
        slice.importStatusStore.bankTransactions += StoredBankTransaction(
            id = id,
            bankAccountId = bankAccountId,
            stableReference = reference,
            referenceKind = StableReferenceKind.Supplied,
            occurrenceNumber = 1,
            importIdentifier = identifier(bankAccountId, reference),
            bookedDate = date,
            amount = amount,
            currency = USD,
            payee = "PLANTED-PAYEE",
            memo = null,
            firstSeenAt = now.minus(Duration.ofHours(1)),
            status = null,
            transferId = null,
        )
        return id
    }

    protected fun status(id: Long): TransactionStatus? = slice.importStatusStore.bankTransactions.single { it.id == id }.status

    protected fun read(
        reference: String,
        date: LocalDate,
        amount: Amount,
        account: String = "ba-checking",
        importIdentifier: String? = null,
        state: ReadState = ReadState.Present,
    ) = BudgetAppTransactionRead(
        reference, account, date, amount, "Corner Grocer", null, importIdentifier,
        if (importIdentifier == null) EntryKind.Typed else EntryKind.Imported, null, state, cleared = false, approved = false,
    )

    protected fun elsewhereBudget() = BudgetRead("budget-old", "Old Household", USD, listOf(BudgetAccountRead("ba-old", "Old Checking", amount(0))))

    protected fun readsOf(budgetReference: String) = slice.budgetApp.reader.changeReads.filter { it.budgetReference == budgetReference }

    protected suspend fun toConfirm(): FirstUploadMatchingStep.ToConfirm =
        assertInstanceOf(FirstUploadMatchingStep.ToConfirm::class.java, assertInstanceOf(CompareOutcome.Compared::class.java, start.compare()).step)

}
