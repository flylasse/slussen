package slussen.core.upload

import slussen.core.comparison.ComparisonRules
import slussen.core.comparison.ComparisonWindows
import slussen.core.identity.IdentifierKey
import slussen.core.identity.IdentifierKeys
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BudgetAppTransactionState
import slussen.core.port.ComparisonData
import slussen.core.port.EnteredBy
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StableReferenceKind
import slussen.core.port.StoredAccountMapping
import slussen.core.port.StoredBankAccount
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredBudget
import slussen.core.port.StoredBudgetAccount
import slussen.core.port.StoredBudgetAppTransaction
import slussen.core.port.StoredReviewDecision
import slussen.core.port.StoredSentRecord
import slussen.core.port.StoredTransfer
import slussen.core.port.StoredTransferCounterpart
import slussen.core.port.TransactionStatus
import slussen.core.port.TransferCounterpartState
import slussen.core.port.TransferDecision
import slussen.core.port.TransferType
import slussen.core.port.UploadPlanGround
import slussen.core.port.UploadPlanToStore
import slussen.pluginapi.budgetapp.BudgetAppProfile
import slussen.pluginapi.value.Amount
import slussen.testing.ExampleData.USD
import slussen.testing.FakeBudgetApp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * Stored data for O-6's rules (ADR-007 §4) without a Comparison: the statuses are planted as a Comparison left them.
 * Household (Checking 11, Rewards Card 12, Reserve Savings 13) and Care Fund (Health Savings 21), both served; Kestrel
 * Checking (101) mapped to Checking, Kestrel Card (102) to Rewards Card, Kestrel Savings (103) to Reserve Savings, Wren
 * Health (104) to Health Savings, each with its identifier key. Invented data only (C-005).
 */
open class PlanGroundFixture {
    protected val now: Instant = Instant.parse("2026-10-15T12:00:00Z")
    protected val oct14: LocalDate = LocalDate.of(2026, 10, 14)
    protected val oct13: LocalDate = LocalDate.of(2026, 10, 13)
    protected val longAgo: LocalDate = LocalDate.of(2026, 7, 1)

    protected val checking = 11L
    protected val rewards = 12L
    protected val reserve = 13L
    protected val health = 21L
    protected val household = 1L
    protected val care = 2L
    protected val kestrelChecking = 101L
    protected val kestrelCard = 102L
    protected val kestrelSavings = 103L
    protected val wrenHealth = 104L

    protected var budgets = mutableListOf(
        budget(household, "Household", listOf(checking to "Checking", rewards to "Rewards Card", reserve to "Reserve Savings")),
        budget(care, "Care Fund", listOf(health to "Health Savings")),
    )
    protected val bankAccounts = mutableListOf(
        bankAccount(kestrelChecking, "Kestrel Checking", checking),
        bankAccount(kestrelCard, "Kestrel Card", rewards, BankAccountType.CreditCard),
        bankAccount(kestrelSavings, "Kestrel Savings", reserve, BankAccountType.Savings),
        bankAccount(wrenHealth, "Wren Health", health),
    )
    protected val transactions = mutableListOf<StoredBankTransaction>()
    protected val sentRecords = mutableListOf<StoredSentRecord>()
    protected val decisions = mutableListOf<StoredReviewDecision>()
    protected val copy = mutableListOf<StoredBudgetAppTransaction>()
    protected val transfers = mutableListOf<StoredTransfer>()
    protected val counterparts = mutableListOf<StoredTransferCounterpart>()
    protected val linkedTo = mutableMapOf<Long, Long>()
    private var nextId = 1000L

    protected fun budget(id: Long, name: String, accounts: List<Pair<Long, String>>, served: Boolean = true) = StoredBudget(
        id, "budget-$id", name, USD, now.minus(Duration.ofMinutes(1)), served,
        accounts.map { (accountId, accountName) -> StoredBudgetAccount(accountId, id, "ba-$accountId", accountName, false, null, null) },
    )

    protected fun bankAccount(id: Long, name: String, mappedTo: Long?, type: BankAccountType = BankAccountType.Checking, key: IdentifierKey? = keyOf(id)) = StoredBankAccount(
        id = id,
        generatedIdentifier = generated(id),
        bankId = 1,
        providerBankId = null,
        dataProviderId = 1,
        fileFormatId = null,
        balanceDataProviderId = null,
        name = name,
        currency = USD,
        type = type,
        startDate = null,
        providerReference = "acct-$id",
        bankAccountFingerprint = null,
        balanceProviderReference = null,
        identifiedAt = now.minus(Duration.ofDays(60)),
        retired = false,
        fundedByBudgetAccountId = null,
        transferPartnerBudgetAccountId = null,
        mapping = mappedTo?.let { StoredAccountMapping(id + 5000, id, it, null) },
        importIdentifierKey = key,
    )

    private fun generated(id: Long) = "00000000-0000-4000-8000-%012d".format(id)

    protected fun keyOf(bankAccountId: Long): IdentifierKey = IdentifierKeys.generated(generated(bankAccountId))

    protected fun identifier(bankAccountId: Long, reference: String): String {
        val key = bankAccounts.firstOrNull { it.id == bankAccountId }?.importIdentifierKey ?: keyOf(bankAccountId)
        return ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(key, "example-feeds", reference))
    }

    protected fun reUploadIdentifier(own: String, occurrence: Int): String =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.ReUpload(own, occurrence))

    /** A stored Bank Transaction with the status a Comparison gave it. */
    protected fun transaction(
        bankAccountId: Long,
        amount: Long,
        status: TransactionStatus?,
        date: LocalDate = oct14,
        payee: String? = "PLANTED-PAYEE",
        memo: String? = null,
        transferId: Long? = null,
    ): StoredBankTransaction {
        val id = nextId++
        val reference = "ref-$id"
        return StoredBankTransaction(
            id, bankAccountId, reference, StableReferenceKind.Supplied, 1, identifier(bankAccountId, reference), date,
            Amount(amount), USD, payee, memo, now.minus(Duration.ofDays(1)), status, transferId,
        ).also { transactions += it }
    }

    protected fun sent(
        transaction: StoredBankTransaction,
        budgetAccountId: Long,
        outcome: SentRecordOutcome,
        occurrence: Int = 0,
        sentAsTransfer: Boolean = false,
        sentAt: Instant = now.minus(Duration.ofDays(2)),
    ): StoredSentRecord {
        val importIdentifier = if (occurrence == 0) transaction.importIdentifier else reUploadIdentifier(transaction.importIdentifier, occurrence)
        return StoredSentRecord(transaction.id, budgetAccountId, sentAsTransfer, outcome, importIdentifier, occurrence, sentAt, null, nextId++)
            .also { sentRecords += it }
    }

    protected fun decided(transaction: StoredBankTransaction, choice: ReviewChoice, at: Instant = now.minus(Duration.ofDays(1))) {
        decisions += StoredReviewDecision(transaction.id, choice, null, at)
    }

    protected fun held(transaction: StoredBankTransaction, budgetAccountId: Long, state: BudgetAppTransactionState, importIdentifier: String = transaction.importIdentifier) {
        val id = nextId++
        copy += StoredBudgetAppTransaction(
            id, budgetAccountId, "tx-$id", transaction.bookedDate, transaction.amount, null, null, importIdentifier, EnteredBy.Slussen,
            null, null, false, false, state,
        )
    }

    protected fun transfer(outflow: Long?, inflow: Long, amount: Long, decision: TransferDecision = TransferDecision.Confirmed): StoredTransfer =
        StoredTransfer(nextId++, outflow, inflow, Amount(amount), TransferType.BankTransfer, guessed = false, decision = decision, decidedAt = now)
            .also { transfers += it }

    protected fun counterpart(record: StoredSentRecord, budgetAccountId: Long, state: TransferCounterpartState, settledBy: Long?): StoredTransferCounterpart =
        StoredTransferCounterpart(nextId++, record.id, budgetAccountId, "cp-${nextId}", state, null, settledBy).also { counterparts += it }

    protected fun profile(
        refuses: Boolean = true,
        linked: Boolean = true,
        clearedMarker: Boolean = true,
        payeeMax: Int = 200,
        memoMax: Int = 500,
    ): BudgetAppProfile = FakeBudgetApp.PROFILE.copy(
        refusesReusedImportIdentifier = refuses,
        supportsLinkedTransfers = linked,
        supportsClearedMarker = clearedMarker,
        payeeMaxLength = payeeMax,
        memoMaxLength = memoMax,
    )

    /** O-6's rules for [budgetId] (or [bankAccountId] of it) on the planted data, as O-6 reads it. */
    protected fun plan(
        budgetId: Long = household,
        bankAccountId: Long? = null,
        profile: BudgetAppProfile = profile(),
        uploadAsCleared: Boolean = true,
        notListed: Set<Long> = emptySet(),
    ): UploadPlanToStore? {
        val terms = PlanTerms(budgetId, bankAccountId, profile, uploadAsCleared, uploadPlanMinutes = 10, preparedAt = now, notListed = notListed)
        return UploadPlanRules.plan(UploadPlanGround(dataOf(budgetId), linkedTo.toMap()), terms)
    }

    /**
     * The Transaction Statuses the Comparison's own rules give the planted data of [budgetId] today, written over the
     * planted ones, as O-5 stores them before O-6 reads them (UC-003 steps 2-4).
     */
    protected fun compared(budgetId: Long = household) {
        val windows = ComparisonWindows(
            uploadWindowDays = 7, fileUploadWindowDays = 60, matchingDateWindowDays = 10, transferPairingDays = 5, lonelyTransferGraceDays = 6,
            today = LocalDate.of(2026, 10, 15),
        )
        val statuses = ComparisonRules.conclude(dataOf(budgetId), windows).statuses
        transactions.replaceAll { transaction -> statuses[transaction.id]?.let { transaction.copy(status = it) } ?: transaction }
    }

    protected fun dataOf(budgetId: Long): ComparisonData {
        val ofBudget = budgets.single { it.id == budgetId }
        return ComparisonData(
            budgets = listOf(ofBudget),
            bankAccounts = bankAccounts.toList(),
            bankTransactions = transactions.toList(),
            budgetAppTransactions = copy.filter { held -> ofBudget.budgetAccounts.any { it.id == held.budgetAccountId } },
            transfers = transfers.toList(),
            transferDescriptions = emptyList(),
            reviewDecisions = decisions.toList(),
            sentRecords = sentRecords.toList(),
            elsewhere = budgets.filter { it.id != budgetId },
            elsewhereCopy = copy.filter { held -> ofBudget.budgetAccounts.none { it.id == held.budgetAccountId } },
            transferCounterparts = counterparts.toList(),
        )
    }

    protected fun UploadPlanToStore.itemOf(transaction: StoredBankTransaction) = items.singleOrNull { it.storedBankTransaction == transaction.id }
}
