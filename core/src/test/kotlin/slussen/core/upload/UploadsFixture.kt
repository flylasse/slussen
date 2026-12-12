package slussen.core.upload

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import slussen.core.identity.IdentifierKeys
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StableReferenceKind
import slussen.core.port.StoredAccountMapping
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredSentRecord
import slussen.core.port.TransactionStatus
import slussen.pluginapi.budgetapp.BudgetAppProfile
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.value.Amount
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import slussen.testing.FakeBudgetApp
import slussen.testing.TestSlice
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * The set-up the Upload Plan tests on the slice share (UC-006 steps 1 to 3, ADR-007 §2, §3, §5, §8): Household, Summer
 * House and Care Fund served as the Budget App lists them, Kestrel Checking mapped into Household's Checking, scripted
 * reads of the Budget App, and the Uploads of the slice. Invented data only (C-005).
 */
abstract class UploadsFixture(
    profile: BudgetAppProfile = FakeBudgetApp.PROFILE,
    /** Whether the slice has run the start of ADR-007 §8, as the composition root does before any operation. */
    started: Boolean = true,
    /** The process's scope whose time a test of the expiry timer advances; null for the slice's own, which runs at once. */
    protected val timers: TestScope? = null,
    /** What the process's scope does with a failure no caller caught; null for the slice's own scope, which reports it. */
    uncaught: CoroutineExceptionHandler? = null,
) {
    protected val slice = TestSlice(
        budgetAppProfile = profile,
        started = started,
        givenProcessScope = timers ?: uncaught?.let { CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + it) },
    )
    protected val now: Instant = slice.clock.instant()
    protected var nextId = 6000L
    protected val oct14: LocalDate = LocalDate.of(2026, 10, 14)

    /** What the Budget App answers for each Budget, by its reference. */
    protected val answers = mutableMapOf<String, List<BudgetAppTransactionRead>>()
    protected val failing = mutableSetOf<String>()
    protected var refusesCredentials = false
    private var cursor = 0

    /** Every Budget served; every read answers [answers], fails for a Budget in [failing]. */
    protected suspend fun ready(credentials: Boolean = true) {
        if (credentials) slice.enterCredentials()
        val listed = ExampleData.budgetsRead().map { budget ->
            BudgetToServe(budget.reference, budget.name, budget.currency, budget.budgetAccounts.map { BudgetAccountToStore(it.reference, it.name, it.balance) })
        }
        slice.connectionStore.serveBudgets(listed, setOf("budget-household", "budget-summer", "budget-care"), now.minus(Duration.ofDays(3)))
        slice.budgetApp.reader.changesAnswer = { asked ->
            when {
                refusesCredentials -> ReadResult.CredentialsRefused
                asked.budgetReference in failing -> ReadResult.TransientFailure(FailureKind.ServiceUnavailable)
                else -> ReadResult.Answered(ChangeSet(answers[asked.budgetReference].orEmpty(), ChangeCursor("c-${cursor++}")))
            }
        }
    }

    protected suspend fun budget(name: String) = slice.connectionStore.budgets().single { it.name == name }

    protected suspend fun budgetAccountId(name: String): Long = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id

    protected suspend fun household(): Long = budget("Household").id

    /** A Bank Account with its `P:` key, mapped to the Budget Account [mappedTo]. */
    protected suspend fun bankAccount(name: String, mappedTo: String, type: BankAccountType = BankAccountType.Checking): Long {
        val id = nextId++
        val generated = "00000000-0000-4000-8000-%012d".format(id)
        slice.connectionStore.bankAccountList += StoredBankAccount(
            id = id,
            generatedIdentifier = generated,
            bankId = slice.connectionStore.bankNamed("Kestrel Bank").id,
            providerBankId = null,
            dataProviderId = slice.feedsId,
            fileFormatId = null,
            balanceDataProviderId = null,
            name = name,
            currency = USD,
            type = type,
            startDate = null,
            providerReference = "acct-$id",
            bankAccountFingerprint = null,
            balanceProviderReference = null,
            identifiedAt = now.minus(Duration.ofDays(30)),
            retired = false,
            fundedByBudgetAccountId = null,
            transferPartnerBudgetAccountId = null,
            mapping = StoredAccountMapping(nextId++, id, budgetAccountId(mappedTo), null),
            importIdentifierKey = IdentifierKeys.generated(generated),
        )
        return id
    }

    /** A Bank Transaction a Fetch stored, not compared yet; [reference] null for one without a Stable Reference. */
    protected suspend fun stored(bankAccountId: Long, reference: String?, amount: Long, date: LocalDate = oct14): StoredBankTransaction {
        val id = nextId++
        val key = slice.connectionStore.bankAccountList.single { it.id == bankAccountId }.importIdentifierKey
        val input = if (reference != null) {
            ImportIdentifierInput.WithStableReference(key, "example-feeds", reference)
        } else {
            ImportIdentifierInput.WithStableReference(key, "example-feeds", "derived-$id")
        }
        val transaction = StoredBankTransaction(
            id = id,
            bankAccountId = bankAccountId,
            stableReference = reference,
            referenceKind = if (reference != null) StableReferenceKind.Supplied else StableReferenceKind.None,
            occurrenceNumber = 1,
            importIdentifier = ImportIdentifierProtocol.importIdentifier(input),
            bookedDate = date,
            amount = Amount(amount),
            currency = USD,
            payee = "PLANTED-PAYEE",
            memo = null,
            firstSeenAt = now.minus(Duration.ofHours(1)),
            status = null,
            transferId = null,
        )
        slice.importStatusStore.bankTransactions += transaction
        return transaction
    }

    protected fun sent(transaction: StoredBankTransaction, budgetAccountId: Long, outcome: SentRecordOutcome): StoredSentRecord =
        StoredSentRecord(transaction.id, budgetAccountId, false, outcome, transaction.importIdentifier, 0, now.minus(Duration.ofDays(2)), null, nextId++)
            .also { slice.copyStore.sentRecords += it }

    protected fun status(transaction: StoredBankTransaction): TransactionStatus? =
        slice.importStatusStore.bankTransactions.single { it.id == transaction.id }.status

    protected fun readsOf(budgetReference: String) = slice.budgetApp.reader.changeReads.filter { it.budgetReference == budgetReference }

    /** Kestrel Checking with one New transaction of Corner Grocer, ready to prepare. */
    protected suspend fun oneNew(): StoredBankTransaction {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        return stored(checking, "grocer-1", -42_500)
    }

    protected suspend fun prepared(scope: UploadScope? = null): Preparation.Prepared =
        slice.uploads.prepare(scope ?: UploadScope.WholeBudget(household())) as? Preparation.Prepared
            ?: error("The invented plan of this test was not prepared.")
}
