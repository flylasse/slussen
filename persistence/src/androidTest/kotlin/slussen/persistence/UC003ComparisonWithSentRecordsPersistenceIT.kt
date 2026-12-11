package slussen.persistence

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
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
import slussen.core.port.ComparisonConclusions
import slussen.core.port.DataProviderRegistration
import slussen.core.port.DeliveredTransaction
import slussen.core.port.DeliveredTransactions
import slussen.core.port.FetchOutcome
import slussen.core.port.FetchResultOutcome
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.NewBankAccount
import slussen.core.port.NewFetch
import slussen.core.port.ReviewDecisionWrite
import slussen.core.port.MappingStored
import slussen.core.port.ReviewChoice
import slussen.core.port.StoredReviewDecision
import slussen.core.port.ReviewRuling
import slussen.core.port.SentRecordChange
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StartedBy
import slussen.core.port.TransactionStatus
import slussen.core.port.TransferCounterpartState
import slussen.core.port.UploadPlanState
import slussen.persistence.main.FirstUploadMatchingEntity
import slussen.persistence.main.SentRecordEntity
import slussen.persistence.main.UploadPlanEntity
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.budgetapp.TransferLink
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import slussen.testing.ExampleData
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Compare With the Budget App (UC-003) in `slussen.db` on a device or emulator with Sent Records planted, as the Uploads
 * of Wave 4 will write them (build-out phase C3): O-5 settles a send its Budget Account holds and records its Transfer
 * Counterpart (BR-017), counts a Written send by its Sent Record until a read after the send (BR-004), records
 * `compared_at` only when it is given (BR-019), stores a listed Budget it holds no record of as not served (BR-019), the
 * Operator's "It is in the Budget App" (UC-004 A13), and all of it after a restart. Invented data only (C-005).
 */
@DisplayName("UC-003: Compare With the Budget App, with Sent Records, on the device")
class UC003ComparisonWithSentRecordsPersistenceIT {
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
                importIdentifierKey = slussen.core.identity.IdentifierKeys.generated("6f1c2a4e-0b7d-4c1e-9a55-2f8e3b1c0d4a"),
            ),
        ) as AddOutcome.Added
        val fetch = storage.fetches.recordFetch(NewFetch(feeds, now.minusSeconds(3600), StartedBy.Operator, FetchOutcome.Fetched), keep = 60)
        storage.fetches.storeBankAccountDelivery(
            BankAccountDelivery(
                fetch, added.bankAccountId, FetchResultOutcome.Fetched, 1, balance = null,
                transactions = DeliveredTransactions(
                    "example-feeds", null, now.minusSeconds(3600), listOf(DeliveredTransaction("TX-1", oct14, Amount(-50000), usd, "ONLINE TRANSFER", null)), emptyList(),
                ),
            ),
        )
        return Triple(budget.id, added.bankAccountId, storage.fetches.bankTransactionsOf(added.bankAccountId).single().id)
    }

    /** A confirmed Upload Plan of [budget] and one Sent Record of [transaction] to Checking, planted as the Uploads will write them; returns its id. */
    private suspend fun sent(
        storage: SlussenStorage,
        budget: Long,
        transaction: Long,
        outcome: SentRecordOutcome,
        sentAt: Instant,
        asTransfer: Boolean = false,
        account: String = "Checking",
        budgetAppReference: String? = null,
    ): Long {
        val uploads = storage.main.uploads()
        val plan = uploads.insertPlan(
            UploadPlanEntity(
                budgetId = budget, bankAccountId = null, preparedAt = sentAt, expiresAt = sentAt.plusSeconds(600), newCount = 1, matchCount = 0,
                counterpartCount = 0, totalInflow = 0, totalOutflow = 50_000, state = UploadPlanState.Confirmed.text,
            ),
        )
        val identifier = storage.fetches.bankTransactionsOf(storage.connections.bankAccounts().single().id).single { it.id == transaction }.importIdentifier
        val sentTo = storage.connections.budgets().single { it.id == budget }.budgetAccounts.single { it.name == account }.id
        return uploads.insertSentRecord(
            SentRecordEntity(
                bankTransaction = transaction, uploadPlanId = plan, budgetAccountId = sentTo, importIdentifier = identifier, occurrence = 0,
                bookedDate = oct14, amount = -50_000, sentAsTransfer = asTransfer, sentAt = sentAt, outcome = outcome.text, budgetAppReference = budgetAppReference,
            ),
        )
    }

    private fun read(reference: String, amount: Long, importIdentifier: String? = null, account: String = "ba-checking", link: TransferLink? = null, entry: EntryKind? = null) =
        BudgetAppTransactionRead(
            reference, account, oct14, Amount(amount), "Corner Grocer", null, importIdentifier, entry ?: if (importIdentifier == null) EntryKind.Typed else EntryKind.Imported,
            link, ReadState.Present, cleared = false, approved = false,
        )

    private fun stateVersion(storage: SlussenStorage): Long =
        storage.main.openHelper.readableDatabase.query("SELECT state_version FROM coordinator_state WHERE id = 1").use { it.moveToFirst(); it.getLong(0) }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-017"])
    @DisplayName("BR-017, A6 (O-5): a linked send whose outcome is unknown that its Budget Account holds is settled as Written with the Budget App's identifier and its Transfer Counterpart recorded from the stored link, raising state_version, and both are read back after a restart")
    fun aSendFoundIsSettledWithItsCounterpart() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, _, transaction) = household(storage)
        val identifier = storage.fetches.bankTransactionsOf(storage.connections.bankAccounts().single().id).single().importIdentifier
        val record = sent(storage, budget, transaction, SentRecordOutcome.Unknown, now.minusSeconds(600), asTransfer = true)
        storage.comparisons.applyChangeSet(
            BudgetReadToStore(
                budget, null,
                listOf(
                    read("ynab-l", -50000, importIdentifier = identifier, link = TransferLink("ynab-c", "ba-reserve")),
                    read("ynab-c", 50000, account = "ba-reserve", link = TransferLink("ynab-l", "ba-checking"), entry = EntryKind.TransferSide),
                ),
                ChangeCursor("1"), emptyMap(), now,
            ),
        )
        val before = stateVersion(storage)

        storage.comparisons.applyComparison(setOf(budget)) { data -> ComparisonRules.conclude(data, windows) }
        assertTrue(stateVersion(storage) > before)
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        val settled = restarted.main.uploads().sentRecord(record)!!
        assertEquals(SentRecordOutcome.Written.text, settled.outcome)
        assertEquals("ynab-l", settled.budgetAppReference)
        val counterpart = restarted.main.uploads().transferCounterpartOf(record)!!
        assertEquals("ynab-c", counterpart.budgetAppReference)
        assertEquals(TransferCounterpartState.Uncleared.text, counterpart.state)
        assertEquals(TransactionStatus.AlreadyInBudgetApp, restarted.fetches.bankTransactionsOf(restarted.connections.bankAccounts().single().id).single().status)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004"])
    @DisplayName("BR-004 (O-5): a Written send that no read made after it confirmed counts by its Sent Record, Already In Budget App, also when the statuses are given again from the stored copy; a read after it that does not hold it makes it Deleted In Budget App")
    fun aWrittenSendCountsByItsSentRecordUntilALaterRead() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, checking, transaction) = household(storage)
        storage.comparisons.applyChangeSet(BudgetReadToStore(budget, null, emptyList(), ChangeCursor("1"), emptyMap(), now.minusSeconds(3000)))
        sent(storage, budget, transaction, SentRecordOutcome.Written, now.minusSeconds(600))

        storage.comparisons.applyComparison(setOf(budget)) { data -> ComparisonRules.conclude(data, windows) }
        assertEquals(TransactionStatus.AlreadyInBudgetApp, storage.fetches.bankTransactionsOf(checking).single().status)

        storage.comparisons.applyChangeSet(BudgetReadToStore(budget, ChangeCursor("1"), emptyList(), ChangeCursor("2"), emptyMap(), now))
        storage.comparisons.applyComparison(setOf(budget)) { data -> ComparisonRules.conclude(data, windows) }
        assertEquals(TransactionStatus.DeletedInBudgetApp, storage.fetches.bankTransactionsOf(checking).single().status)
        storage.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("BR-019 (O-5): compared_at of an open First Upload Matching is filled in the commit of a Comparison that passes it, and never by one that passes none")
    fun comparedAtIsFilledOnlyWhenGiven() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, _, _) = household(storage)
        storage.main.firstUploadMatching().insert(FirstUploadMatchingEntity(cause = FirstUploadMatchingCause.NewInstallation.text, openedAt = now.minusSeconds(7200), comparedAt = null, confirmedAt = null))
        storage.comparisons.applyChangeSet(BudgetReadToStore(budget, null, emptyList(), ChangeCursor("1"), emptyMap(), now))

        storage.comparisons.applyComparison(setOf(budget)) { data -> ComparisonRules.conclude(data, windows) }
        assertNull(storage.firstUploadMatching.openChecks().single().comparedAt)
        assertTrue(storage.comparisons.comparisonDataOf(setOf(budget)).firstUploadMatchingOpen)

        storage.comparisons.applyComparison(setOf(budget), now) { data -> ComparisonConclusions(ComparisonRules.conclude(data, windows).statuses) }
        storage.close()
        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        assertEquals(now, restarted.firstUploadMatching.openChecks().single().comparedAt)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("BR-019 (S-B-83, S-B-88): a listed Budget slussen.db holds no record of is stored as not served with its Budget Accounts, and a Budget Account a stored Budget gained is stored, not mapped, once; what is stored is left as it is")
    fun aListedBudgetIsStoredAsNotServed() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        household(storage)
        val listed = listOf(
            BudgetToServe("budget-household", "Household", usd, listOf(BudgetAccountToStore("ba-checking", "Checking", Amount(1)), BudgetAccountToStore("ba-new", "New Checking", Amount(0)))),
            BudgetToServe("budget-old", "Old Household", usd, listOf(BudgetAccountToStore("ba-old", "Old Checking", Amount(0)))),
        )

        assertEquals(3, storage.connections.keepListedBudgets(listed, now))
        assertEquals(0, storage.connections.keepListedBudgets(listed, now))

        val budgets = storage.connections.budgets().associateBy { it.name }
        assertEquals(false, budgets.getValue("Old Household").served)
        assertEquals(listOf("Old Checking"), budgets.getValue("Old Household").budgetAccounts.map { it.name })
        assertEquals(true, budgets.getValue("Household").served)
        assertEquals(Amount(4140050), budgets.getValue("Household").budgetAccounts.single { it.name == "Checking" }.balance)
        assertTrue(budgets.getValue("Household").budgetAccounts.any { it.name == "New Checking" })
        assertTrue(storage.connections.bankAccounts().none { it.mapping?.budgetAccountId == budgets.getValue("Household").budgetAccounts.single { a -> a.name == "New Checking" }.id })
        storage.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-017"])
    @DisplayName("UC-004 A13 (O-13): the Operator's \"It is in the Budget App\" records the Sent Record whose outcome is unknown as Already Present, and only from the outcome the rule read")
    fun theOperatorsAlreadyPresentIsStored() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, _, transaction) = household(storage)
        val record = sent(storage, budget, transaction, SentRecordOutcome.Unknown, now.minusSeconds(600))
        storage.comparisons.applyChangeSet(BudgetReadToStore(budget, null, emptyList(), ChangeCursor("1"), emptyMap(), now))
        storage.comparisons.applyComparison(setOf(budget)) { data -> ComparisonRules.conclude(data, windows) }

        storage.reviews.decide(setOf(budget)) { data ->
            val unknown = data.sentRecords.single()
            ReviewRuling(ReviewDecisionWrite(transaction, null, ComparisonRules.conclude(data, windows), sentRecordChange = SentRecordChange(unknown, SentRecordOutcome.OperatorConfirmed)), Unit)
        }
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        assertEquals(SentRecordOutcome.OperatorConfirmed.text, restarted.main.uploads().sentRecord(record)!!.outcome)
        assertNull(restarted.main.reviewDecisions().of(transaction))
        restarted.close()
    }

    // ---- The review of C3's third round (item 7): what the rules of S-B-88 to S-B-101 store, on the device ------------

    private suspend fun identifierOf(storage: SlussenStorage): String =
        storage.fetches.bankTransactionsOf(storage.connections.bankAccounts().single().id).single().importIdentifier

    private suspend fun reserveOf(storage: SlussenStorage, budget: Long): Long =
        storage.connections.budgets().single { it.id == budget }.budgetAccounts.single { it.name == "Reserve Savings" }.id

    @Test
    @UseCase(id = "UC-003", scenario = "A4: Review Decision No Longer Holds", businessRules = ["BR-009"])
    @DisplayName("UC-004 BR-006 (O-13, S-B-89): an Import Anyway against a reason that says never New keeps the Budget App Transaction it rests on in chosen_budget_app_reference, read back after a restart")
    fun anImportAnywayKeepsItsTransactionOnTheDevice() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, _, transaction) = household(storage)
        storage.comparisons.applyChangeSet(
            BudgetReadToStore(budget, null, listOf(read("ynab-9", -50000, importIdentifier = identifierOf(storage), account = "ba-reserve")), ChangeCursor("1"), emptyMap(), now),
        )
        storage.comparisons.applyComparison(setOf(budget)) { data -> ComparisonRules.conclude(data, windows) }

        storage.reviews.decide(setOf(budget)) { data ->
            val decision = StoredReviewDecision(transaction, ReviewChoice.ImportAnyway, null, now, ruledOn = "ynab-9")
            ReviewRuling(ReviewDecisionWrite(transaction, decision, ComparisonRules.conclude(data.copy(reviewDecisions = listOf(decision)), windows)), Unit)
        }
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        val stored = restarted.comparisons.comparisonDataOf(setOf(budget)).reviewDecisions.single()
        assertEquals(ReviewChoice.ImportAnyway, stored.choice)
        assertEquals("ynab-9", stored.ruledOn)
        assertNull(stored.chosen)
        assertEquals(TransactionStatus.New, restarted.fetches.bankTransactionsOf(restarted.connections.bankAccounts().single().id).single().status)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-017"])
    @DisplayName("BR-017 (O-5, S-B-90): a send its Budget Account does not hold, held present in another, is settled as Written there: settleSentRecord writes that Budget Account, read back after a restart")
    fun aSendMovedByHandIsSettledThereOnTheDevice() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, _, transaction) = household(storage)
        val record = sent(storage, budget, transaction, SentRecordOutcome.Unknown, now.minusSeconds(600))
        storage.comparisons.applyChangeSet(
            BudgetReadToStore(budget, null, listOf(read("ynab-m", -50000, importIdentifier = identifierOf(storage), account = "ba-reserve")), ChangeCursor("1"), emptyMap(), now),
        )

        storage.comparisons.applyComparison(setOf(budget)) { data -> ComparisonRules.conclude(data, windows) }
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        val settled = restarted.main.uploads().sentRecord(record)!!
        assertEquals(SentRecordOutcome.Written.text, settled.outcome)
        assertEquals("ynab-m", settled.budgetAppReference)
        assertEquals(reserveOf(restarted, budget), settled.budgetAccountId)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-017"])
    @DisplayName("BR-017 (O-5, S-B-90 as amended after the review of C3's third round, item 3): a send is never settled onto a Budget Account and Import Identifier another Sent Record holds; it stays unsettled and O-5 commits")
    fun aSendIsNotSettledOntoAnotherSentRecordOnTheDevice() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, checking, transaction) = household(storage)
        val lost = sent(storage, budget, transaction, SentRecordOutcome.Unknown, now.minusSeconds(600))
        val other = sent(storage, budget, transaction, SentRecordOutcome.Written, now.minusSeconds(900), account = "Reserve Savings", budgetAppReference = "ynab-r")
        storage.comparisons.applyChangeSet(
            BudgetReadToStore(budget, null, listOf(read("ynab-r", -50000, importIdentifier = identifierOf(storage), account = "ba-reserve")), ChangeCursor("1"), emptyMap(), now),
        )

        storage.comparisons.applyComparison(setOf(budget)) { data -> ComparisonRules.conclude(data, windows) }

        assertEquals(SentRecordOutcome.Unknown.text, storage.main.uploads().sentRecord(lost)!!.outcome)
        assertEquals(storage.main.uploads().sentRecord(lost)!!.budgetAccountId, storage.connections.bankAccounts().single { it.id == checking }.mapping!!.budgetAccountId)
        assertEquals(reserveOf(storage, budget), storage.main.uploads().sentRecord(other)!!.budgetAccountId)
        storage.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A6: Outcome of an Earlier Send Found", businessRules = ["BR-001", "BR-017"])
    @DisplayName("UC-004 A13, UC-003 BR-001 (O-5, review of C3's third round, item 1): a read that finds a set-aside send settles it as Written and removes the Re-upload of \"It is not\" in the same commit")
    fun aSetAsideSendFoundIsSettledOnTheDevice() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, _, transaction) = household(storage)
        val record = sent(storage, budget, transaction, SentRecordOutcome.OperatorSetAside, now.minusSeconds(600))
        storage.reviews.decide(setOf(budget)) { data ->
            val reUpload = StoredReviewDecision(transaction, ReviewChoice.ReUpload, null, now.minusSeconds(300))
            ReviewRuling(ReviewDecisionWrite(transaction, reUpload, ComparisonConclusions(emptyMap())), Unit)
        }
        storage.comparisons.applyChangeSet(
            BudgetReadToStore(budget, null, listOf(read("ynab-s", -50000, importIdentifier = identifierOf(storage))), ChangeCursor("1"), emptyMap(), now),
        )

        storage.comparisons.applyComparison(setOf(budget)) { data -> ComparisonRules.conclude(data, windows) }
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        assertEquals(SentRecordOutcome.Written.text, restarted.main.uploads().sentRecord(record)!!.outcome)
        assertNull(restarted.main.reviewDecisions().of(transaction))
        assertEquals(TransactionStatus.AlreadyInBudgetApp, restarted.fetches.bankTransactionsOf(restarted.connections.bankAccounts().single().id).single().status)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-003", scenario = "A4: Review Decision No Longer Holds", businessRules = ["BR-009"])
    @DisplayName("UC-009 BR-015 (O-13): a move clears, in its own transaction, the Import Anyway of a Bank Transaction not sent, which importAnywayNotSent names beforehand for the Decision Journal")
    fun aMoveClearsTheImportAnywayOnTheDevice() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val (budget, checking, transaction) = household(storage)
        storage.reviews.decide(setOf(budget)) { _ ->
            ReviewRuling(ReviewDecisionWrite(transaction, StoredReviewDecision(transaction, ReviewChoice.ImportAnyway, null, now), ComparisonConclusions(emptyMap())), Unit)
        }
        assertEquals(listOf(identifierOf(storage)), storage.mappings.importAnywayNotSent(checking))

        assertEquals(MappingStored.Stored, storage.mappings.move(checking, reserveOf(storage, budget), confirmed = null))

        assertNull(storage.main.reviewDecisions().of(transaction))
        assertEquals(emptyList<String>(), storage.mappings.importAnywayNotSent(checking))
        storage.close()
    }
}
