package slussen.app.ui.upload

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import slussen.app.ui.MainDispatcherExtension
import slussen.app.ui.bankaccount.BankAccountViewModel
import slussen.app.ui.bankaccount.DetailLine
import slussen.app.ui.bankaccount.UnknownOutcomeUi
import slussen.app.ui.budget.BudgetViewModel
import slussen.core.status.TransactionKey
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadState
import slussen.app.ui.UiFixture
import slussen.core.identity.IdentifierKeys
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StableReferenceKind
import slussen.core.port.StoredAccountMapping
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredSentRecord
import slussen.core.port.TransactionStatus
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.ItemOutcome
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import slussen.testing.FakeBudgetApp
import slussen.testing.ScriptedBudgetAppWriter
import java.time.Duration
import java.time.LocalDate

/**
 * The slice on the fakes of `:testing` as the Upload screens see it (UC-006): Household, Summer House and Care Fund
 * served, Kestrel Checking mapped into Household's Checking, scripted reads of the Budget App, and the screens' own
 * view models. Invented data only (C-005).
 */
abstract class UploadScreensFixture {
    protected var fixture = UiFixture()
    protected val slice get() = fixture.slice
    protected val app = ExampleData.BUDGET_APP_NAME
    protected val oct14: LocalDate = LocalDate.of(2026, 10, 14)
    protected var nextId = 7000L
    protected val failing = mutableSetOf<String>()
    protected var refusesCredentials = false

    /** What the Budget App answers for each Budget, by its reference. */
    protected val answers = mutableMapOf<String, List<BudgetAppTransactionRead>>()

    /** Household, Summer House and Care Fund served; every read answers [answers], fails for [failing], or refuses the credentials. */
    protected fun serve() = runBlocking {
        slice.enterCredentials()
        val listed = ExampleData.budgetsRead().map { budget ->
            BudgetToServe(budget.reference, budget.name, budget.currency, budget.budgetAccounts.map { BudgetAccountToStore(it.reference, it.name, it.balance) })
        }
        slice.connectionStore.serveBudgets(listed, setOf("budget-household", "budget-summer", "budget-care"), slice.clock.instant().minus(Duration.ofDays(3)))
        slice.budgetApp.reader.changesAnswer = { asked ->
            when {
                refusesCredentials -> ReadResult.CredentialsRefused
                asked.budgetReference in failing -> ReadResult.TransientFailure(FailureKind.ServiceUnavailable)
                else -> ReadResult.Answered(ChangeSet(answers[asked.budgetReference].orEmpty(), ChangeCursor("c-${nextId++}")))
            }
        }
    }

    protected fun budgetId(name: String): Long = runBlocking { slice.connectionStore.budgets().single { it.name == name }.id }

    protected fun budgetAccountId(name: String): Long = runBlocking { slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id }

    /** A Bank Account with its identifier key, mapped to the Budget Account [mappedTo]. */
    protected fun bankAccount(name: String, mappedTo: String): Long = runBlocking {
        val id = nextId++
        val generated = "00000000-0000-4000-8000-%012d".format(id)
        slice.connectionStore.bankAccountList += StoredBankAccount(
            id = id, generatedIdentifier = generated, bankId = slice.connectionStore.bankNamed("Kestrel Bank").id, providerBankId = null,
            dataProviderId = slice.feedsId, fileFormatId = null, balanceDataProviderId = null, name = name, currency = USD,
            type = BankAccountType.Checking, startDate = null, providerReference = "acct-$id", bankAccountFingerprint = null,
            balanceProviderReference = null, identifiedAt = slice.clock.instant().minus(Duration.ofDays(30)), retired = false,
            fundedByBudgetAccountId = null, transferPartnerBudgetAccountId = null,
            mapping = StoredAccountMapping(nextId++, id, budgetAccountId(mappedTo), null), importIdentifierKey = IdentifierKeys.generated(generated),
        )
        id
    }

    /** A Bank Transaction a Fetch stored, not compared yet; [reference] null for one without a Stable Reference, which needs review. */
    protected fun stored(bankAccountId: Long, reference: String?, amount: Long, payee: String = "Corner Grocer"): StoredBankTransaction {
        val id = nextId++
        val key = slice.connectionStore.bankAccountList.single { it.id == bankAccountId }.importIdentifierKey
        val transaction = StoredBankTransaction(
            id = id, bankAccountId = bankAccountId, stableReference = reference,
            referenceKind = if (reference != null) StableReferenceKind.Supplied else StableReferenceKind.None, occurrenceNumber = 1,
            importIdentifier = ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(key, "example-feeds", reference ?: "derived-$id")),
            bookedDate = oct14, amount = Amount(amount), currency = USD, payee = payee, memo = null,
            firstSeenAt = slice.clock.instant().minus(Duration.ofHours(1)), status = null, transferId = null,
        )
        slice.importStatusStore.bankTransactions += transaction
        return transaction
    }

    protected fun sent(transaction: StoredBankTransaction, budgetAccount: String, outcome: SentRecordOutcome) {
        slice.copyStore.sentRecords += StoredSentRecord(
            transaction.id, budgetAccountId(budgetAccount), false, outcome, transaction.importIdentifier, 0, slice.clock.instant().minus(Duration.ofDays(2)), null, nextId++,
        )
    }

    /** Kestrel Checking in Household's Checking, with Corner Grocer New. */
    protected fun grocer(): StoredBankTransaction {
        serve()
        return stored(bankAccount("Kestrel Checking", "Checking"), "grocer-1", -42_500)
    }

    protected fun screen() = UploadViewModel(fixture.services)

    protected fun budgetTab(name: String = "Household") = BudgetViewModel(fixture.services, budgetId(name)).also { it.load() }.state.value!!

    protected fun bankAccountScreen(id: Long) = BankAccountViewModel(fixture.services, id).also { it.load() }

    protected fun compare() = runBlocking { slice.comparison.readAgain() }

    protected fun UploadViewModel.opened(name: String = "Household", bankAccountId: Long? = null): UploadViewModel =
        also { it.open(budgetId(name), name, bankAccountId) }

    protected fun UploadViewModel.stage(): UploadStage = state.value!!.stage

    protected fun UploadViewModel.awaiting(): UploadStage.Awaiting = stage() as UploadStage.Awaiting

    protected fun openPlan() = runBlocking { slice.uploads.openPlan() }

}
