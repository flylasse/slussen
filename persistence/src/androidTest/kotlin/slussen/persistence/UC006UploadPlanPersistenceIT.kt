package slussen.persistence

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.comparison.ComparisonRules
import slussen.core.comparison.ComparisonWindows
import slussen.core.port.AddOutcome
import slussen.core.port.BankAccountDelivery
import slussen.core.port.BankAccountType
import slussen.core.port.BankChoice
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetReadToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.CoordinatorMode
import slussen.core.port.DataProviderRegistration
import slussen.core.port.DeliveredTransaction
import slussen.core.port.DeliveredTransactions
import slussen.core.port.FetchOutcome
import slussen.core.port.FetchResultOutcome
import slussen.core.port.NewBankAccount
import slussen.core.port.NewFetch
import slussen.core.port.PlanStored
import slussen.core.port.PlannedEligibleTransaction
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StartedBy
import slussen.core.port.TransactionStatus
import slussen.core.port.UploadKind
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadPlanState
import slussen.core.port.UploadPlanToStore
import slussen.core.port.UploadWriteKind
import slussen.core.upload.PlanTerms
import slussen.core.upload.UploadPlanRules
import slussen.persistence.main.SentRecordEntity
import slussen.persistence.main.UploadPlanEntity
import slussen.persistence.main.UploadPlanItemEntity
import slussen.persistence.main.UploadPlanItemKind
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import slussen.testing.ExampleData
import slussen.testing.FakeBudgetApp
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Upload to the Budget App (UC-006) in `slussen.db` on a device or emulator, up to the Operator's confirmation (build-out
 * phase C5a): O-6 stores a plan with its header line, its Eligible Transactions and its write set and sets the mode Plan
 * Open for it, all read back after a restart of the storage; a replacing plan keeps the cursor of the plan it replaces;
 * the end of a plan before its confirmation; and the restart of ADR-007 §8, also for a plan in restored data whose
 * `upload_plan_id` O-12 emptied. Invented data only (C-005).
 */
@DisplayName("UC-006: Upload to the Budget App, the Upload Plan, on the device")
class UC006UploadPlanPersistenceIT {
    private val now = Instant.parse("2026-10-15T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val usd = CurrencyCode("USD")
    private val oct14 = LocalDate.of(2026, 10, 14)
    private val windows = ComparisonWindows(
        uploadWindowDays = 7, fileUploadWindowDays = 60, matchingDateWindowDays = 10, transferPairingDays = 5, lonelyTransferGraceDays = 6,
        today = LocalDate.of(2026, 10, 15),
    )

    @BeforeEach
    fun fresh() = DeviceFiles.wipe()

    private fun SlussenStorage.close() {
        main.close(); device.close(); journal.close()
    }

    /** Household with Checking and Reserve Savings, served; Kestrel Checking mapped to Checking with TX-1 stored. Returns (budget, bank account, TX-1). */
    private suspend fun household(storage: SlussenStorage): Triple<Long, Long, Long> {
        val profile = ExampleData.feedsProfile
        val feeds = storage.registry.reconcile(
            listOf(
                DataProviderRegistration(
                    profile.name, profile.sourceKey, profile.givesStableReference, profile.needsBankConsent,
                    profile.defaultFetchCooldownMinutes, profile.requestLimit,
                ),
            ),
            emptyList(),
        ).dataProviders.single().id
        storage.connections.serveBudgets(
            listOf(
                BudgetToServe(
                    "budget-household", "Household", usd,
                    listOf(BudgetAccountToStore("ba-checking", "Checking", Amount(4140050)), BudgetAccountToStore("ba-reserve", "Reserve Savings", Amount(12000000))),
                ),
            ),
            setOf("budget-household"),
            now.minusSeconds(86400),
        )
        val budget = storage.connections.budgets().single()
        // Only an Import Identifier made with the Bank Account's identifier key is ever planned (ADR-008 §2a).
        val key = slussen.core.identity.IdentifierKeys.generated("6f1c2a4e-0b7d-4c1e-9a55-2f8e3b1c0d4a")
        val added = storage.connections.addBankAccount(
            NewBankAccount(
                generatedIdentifier = "6f1c2a4e-0b7d-4c1e-9a55-2f8e3b1c0d4a",
                bank = BankChoice.Named("Kestrel Bank"),
                providerBankId = null,
                dataProviderId = feeds,
                fileFormatId = null,
                balanceDataProviderId = null,
                balanceProviderReference = null,
                name = "Kestrel Checking",
                currency = usd,
                type = BankAccountType.Checking,
                providerReference = "acct-4410",
                bankAccountFingerprint = null,
                identifiedAt = now.minusSeconds(86400),
                startDate = null,
                budgetAccountId = budget.budgetAccounts.single { it.name == "Checking" }.id,
                importIdentifierKey = key,
            ),
        ) as AddOutcome.Added
        val fetch = storage.fetches.recordFetch(NewFetch(feeds, now.minusSeconds(3600), StartedBy.Operator, FetchOutcome.Fetched), keep = 60)
        storage.fetches.storeBankAccountDelivery(
            BankAccountDelivery(
                fetch, added.bankAccountId, FetchResultOutcome.Fetched, 1, balance = null,
                transactions = DeliveredTransactions(
                    "example-feeds", key, now.minusSeconds(3600), listOf(DeliveredTransaction("TX-1", oct14, Amount(-50000), usd, "KESTREL GROCERY", null)), emptyList(),
                ),
            ),
        )
        return Triple(budget.id, added.bankAccountId, storage.fetches.bankTransactionsOf(added.bankAccountId).single().id)
    }

    /** The Household read once at cursor "1" and compared, so that TX-1 is New. */
    private suspend fun compared(storage: SlussenStorage, budget: Long) {
        storage.comparisons.applyChangeSet(BudgetReadToStore(budget, null, emptyList(), ChangeCursor("1"), emptyMap(), now))
        storage.comparisons.applyComparison(setOf(budget)) { data -> ComparisonRules.conclude(data, windows) }
    }

    private fun terms(budget: Long) = PlanTerms(
        budgetId = budget, bankAccountId = null, profile = FakeBudgetApp.PROFILE, uploadAsCleared = false, uploadPlanMinutes = 15,
        preparedAt = now, notListed = emptySet(),
    )

    /** A plan of one ordinary item for [transaction] to [account], worked out without the rules. */
    private fun oneItem(budget: Long, transaction: Long, account: Long) = UploadPlanToStore(
        budgetId = budget, bankAccountId = null, preparedAt = now, expiresAt = now.plusSeconds(900), newCount = 1, matchCount = 0,
        counterpartCount = 0, totalInflow = Amount(0), totalOutflow = Amount(50000),
        eligible = listOf(PlannedEligibleTransaction(transaction, UploadKind.New, clearCounterpart = false)),
        items = listOf(
            UploadPlanItem(
                position = 1, kind = UploadWriteKind.Create, storedBankTransaction = transaction, budgetAccountId = account,
                importIdentifier = "SL:invented:0", occurrence = 0, bookedDate = oct14, amount = Amount(-50000), payeeSent = "KESTREL GROCERY",
                memoSent = null, cleared = false,
            ),
        ),
    )

    private suspend fun stateVersion(storage: SlussenStorage): Long = checkNotNull(storage.main.coordinator().stateVersion())

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002", "BR-003"])
    @DisplayName("BR-002, BR-003 (O-6): the plan worked out by the rules is stored Awaiting Confirmation with its header line holding state_version and the Budget's cursor, its Eligible Transactions and its items, the mode Plan Open for it, all read back after a restart of the storage; no state_version is raised")
    fun aPlanIsStoredWithItsHeaderAndItems() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, bankAccount, transaction) = household(storage)
        compared(storage, budget)
        assertEquals(TransactionStatus.New, storage.fetches.bankTransactionsOf(bankAccount).single().status)
        val version = stateVersion(storage)

        val stored = storage.uploads.preparePlan(budget, replacing = null) { ground -> UploadPlanRules.plan(ground, terms(budget)) }

        val plan = (stored as PlanStored.Prepared).plan
        assertEquals(UploadPlanState.AwaitingConfirmation, plan.state)
        assertEquals(version, stateVersion(storage))
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        assertEquals(CoordinatorMode.PlanOpen, restarted.coordinator.mode())
        assertEquals(plan.id, restarted.coordinator.openPlanId())
        assertEquals(plan, restarted.uploads.openPlan())
        val header = requireNotNull(restarted.uploads.headerOf(plan.id))
        assertEquals(version, header.stateVersion)
        assertEquals(ChangeCursor("1"), header.changeCursor)
        val item = restarted.uploads.itemsOf(plan.id).single()
        assertEquals(1, item.position)
        assertEquals(transaction, item.storedBankTransaction)
        assertEquals(UploadWriteKind.Create, item.kind)
        assertEquals(0, item.occurrence)
        assertEquals(Amount(-50000), item.amount)
        assertEquals(listOf(transaction), restarted.uploads.eligibleOf(plan.id).map { it.storedBankTransaction })
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-003"])
    @DisplayName("A3 (ADR-007 §5): a replacing plan is stored in one transaction with the replaced one Cancelled, keeping the cursor the replaced plan's header captured; O-6 without the plan to replace, or from a mode that is not Normal, stores nothing")
    fun aReplacingPlanKeepsTheOldCursor() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, _, transaction) = household(storage)
        compared(storage, budget)
        val checking = storage.connections.budgets().single().budgetAccounts.single { it.name == "Checking" }.id
        val first = (storage.uploads.preparePlan(budget, null) { oneItem(budget, transaction, checking) } as PlanStored.Prepared).plan
        assertEquals(PlanStored.NotAdmitted, storage.uploads.preparePlan(budget, null) { oneItem(budget, transaction, checking) })
        storage.comparisons.applyChangeSet(BudgetReadToStore(budget, ChangeCursor("1"), emptyList(), ChangeCursor("2"), emptyMap(), now))

        val second = (storage.uploads.preparePlan(budget, replacing = first.id) { oneItem(budget, transaction, checking) } as PlanStored.Prepared).plan

        assertEquals(UploadPlanState.Cancelled, storage.uploads.plan(first.id)?.state)
        assertEquals(ChangeCursor("1"), storage.uploads.headerOf(second.id)?.changeCursor)
        assertEquals(second.id, storage.coordinator.openPlanId())
        assertEquals(PlanStored.NotAdmitted, storage.uploads.preparePlan(budget, replacing = first.id) { oneItem(budget, transaction, checking) })

        assertEquals(PlanStored.NothingToPlan, storage.uploads.preparePlan(budget, replacing = second.id) { null })
        assertEquals(UploadPlanState.Cancelled, storage.uploads.plan(second.id)?.state)
        assertEquals(CoordinatorMode.Normal, storage.coordinator.mode())
        assertNull(storage.coordinator.openPlanId())
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-003", "BR-019"])
    @DisplayName("A2, A4 (ADR-007 §5): a plan ends Cancelled or Expired with the mode Normal in one transaction, only while the mode is Plan Open for it and it awaits confirmation")
    fun aPlanEndsOnce() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, _, transaction) = household(storage)
        val checking = storage.connections.budgets().single().budgetAccounts.single { it.name == "Checking" }.id
        val plan = (storage.uploads.preparePlan(budget, null) { oneItem(budget, transaction, checking) } as PlanStored.Prepared).plan

        assertFalse(storage.uploads.endPlan(plan.id + 1, UploadPlanState.Cancelled))
        assertTrue(storage.uploads.endPlan(plan.id, UploadPlanState.Expired))
        assertFalse(storage.uploads.endPlan(plan.id, UploadPlanState.Cancelled))

        assertEquals(UploadPlanState.Expired, storage.uploads.plan(plan.id)?.state)
        assertEquals(CoordinatorMode.Normal, storage.coordinator.mode())
        assertNull(storage.uploads.openPlan())
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A4: Plan Expires Before Confirmation", businessRules = ["BR-019"])
    @DisplayName("BR-019 (ADR-007 §8: the restart expires every plan awaiting confirmation, also one in restored data whose upload_plan_id was emptied, makes every Not Yet Known send Unknown with state_version raised, and leaves the mode Normal)")
    fun theRestartEndsWhatWasOpen() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, _, transaction) = household(storage)
        val checking = storage.connections.budgets().single().budgetAccounts.single { it.name == "Checking" }.id
        val uploads = storage.main.uploads()
        val restored = uploads.insertPlan(
            UploadPlanEntity(
                budgetId = budget, bankAccountId = null, preparedAt = now, expiresAt = now.plusSeconds(900), newCount = 1, matchCount = 0,
                counterpartCount = 0, totalInflow = 0, totalOutflow = 50_000, state = UploadPlanState.AwaitingConfirmation.text,
            ),
        )
        val confirmed = uploads.insertPlan(
            UploadPlanEntity(
                budgetId = budget, bankAccountId = null, preparedAt = now, expiresAt = now.plusSeconds(900), newCount = 1, matchCount = 0,
                counterpartCount = 0, totalInflow = 0, totalOutflow = 50_000, state = UploadPlanState.Confirmed.text,
            ),
        )
        val record = uploads.insertSentRecord(
            SentRecordEntity(
                bankTransaction = transaction, uploadPlanId = confirmed, budgetAccountId = checking, importIdentifier = "SL:invented:0", occurrence = 0,
                bookedDate = oct14, amount = -50_000, sentAsTransfer = false, sentAt = now, outcome = SentRecordOutcome.NotYetKnown.text, budgetAppReference = null,
            ),
        )
        val version = stateVersion(storage)

        val restart = storage.uploads.restart()

        assertEquals(1, restart.expiredPlans)
        assertEquals(1, restart.unknownSends)
        assertTrue(stateVersion(storage) > version)
        assertEquals(UploadPlanState.Expired, storage.uploads.plan(restored)?.state)
        assertEquals(UploadPlanState.Confirmed, storage.uploads.plan(confirmed)?.state)
        assertEquals(SentRecordOutcome.Unknown.text, uploads.sentRecord(record)?.outcome)
        assertEquals(CoordinatorMode.Normal, storage.coordinator.mode())
        // S-B-121: a send left not known sets the Comparison marker in the same commit.
        assertEquals(true, storage.main.budgetAppCopy().comparisonPending())
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("BR-007 (O-6): a send made as a linked transfer is read with the other Budget Account its last plan's linked-transfer line named, for the retry to be sent as it was")
    fun aLinkedSendKnowsItsOtherBudgetAccount() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, _, transaction) = household(storage)
        val accounts = storage.connections.budgets().single().budgetAccounts
        val checking = accounts.single { it.name == "Checking" }.id
        val reserve = accounts.single { it.name == "Reserve Savings" }.id
        val uploads = storage.main.uploads()
        val sentBy = uploads.insertPlan(
            UploadPlanEntity(
                budgetId = budget, bankAccountId = null, preparedAt = now, expiresAt = now.plusSeconds(900), newCount = 1, matchCount = 0,
                counterpartCount = 0, totalInflow = 0, totalOutflow = 50_000, state = UploadPlanState.Confirmed.text,
            ),
        )
        uploads.insertItems(
            listOf(
                UploadPlanItemEntity(uploadPlanId = sentBy, position = UploadPlanItemEntity.HEADER_POSITION, writeKind = UploadPlanItemKind.Header.text, stateVersion = 1),
                UploadPlanItemEntity(
                    uploadPlanId = sentBy, position = 1, writeKind = UploadPlanItemKind.LinkedTransfer.text, bankTransaction = transaction,
                    budgetAccountId = checking, transferBudgetAccountId = reserve,
                ),
            ),
        )
        val record = uploads.insertSentRecord(
            SentRecordEntity(
                bankTransaction = transaction, uploadPlanId = sentBy, budgetAccountId = checking, importIdentifier = "SL:invented:0", occurrence = 0,
                bookedDate = oct14, amount = -50_000, sentAsTransfer = true, sentAt = now, outcome = SentRecordOutcome.Unknown.text, budgetAppReference = null,
            ),
        )
        var linkedTo: Map<Long, Long> = emptyMap()

        storage.uploads.preparePlan(budget, null) { ground -> linkedTo = ground.linkedTo; null }

        assertEquals(mapOf(record to reserve), linkedTo)
        assertEquals(CoordinatorMode.Normal, storage.coordinator.mode())
        storage.close()
    }
}
