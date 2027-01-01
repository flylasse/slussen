package slussen.persistence

import androidx.room.withTransaction
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.AddOutcome
import slussen.core.port.BankAccountDelivery
import slussen.core.port.BankAccountType
import slussen.core.port.BankChoice
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.ClearingToStore
import slussen.core.port.CoordinatorMode
import slussen.core.port.DataProviderRegistration
import slussen.core.port.DeliveredTransaction
import slussen.core.port.DeliveredTransactions
import slussen.core.port.FetchOutcome
import slussen.core.port.FetchResultOutcome
import slussen.core.port.NewBankAccount
import slussen.core.port.NewFetch
import slussen.core.port.OutcomeToStore
import slussen.core.port.PlanExpired
import slussen.core.port.PlanStored
import slussen.core.port.PlannedEligibleTransaction
import slussen.core.port.SentRecordNotStored
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StartedBy
import slussen.core.port.TransferCounterpartState
import slussen.core.port.UploadKind
import slussen.core.port.UploadPlanItem
import slussen.core.port.UploadPlanState
import slussen.core.port.UploadPlanToStore
import slussen.core.port.UploadWriteKind
import slussen.core.port.ReviewChoice
import slussen.persistence.main.ReviewDecisionEntity
import slussen.persistence.main.SentRecordEntity
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import slussen.testing.ExampleData
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Upload to the Budget App (UC-006) in `slussen.db` on a device or emulator, from the Operator's confirmation on (build-out
 * phase C5b): O-7, O-8, O-14 and O-9 (ADR-002 §3, §4; ADR-007 §6, §8), each read back after a restart of the storage, and
 * each with a failure planted before its commit, after which nothing of it is stored. Invented data only (C-005).
 */
@DisplayName("UC-006: Upload to the Budget App, the Upload, on the device")
class UC006UploadWritingPersistenceIT {
    private val now = Instant.parse("2026-10-15T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val usd = CurrencyCode("USD")
    private val oct14 = LocalDate.of(2026, 10, 14)

    @BeforeEach
    fun fresh() = DeviceFiles.wipe()

    private class Injected : RuntimeException("A failure injected before the commit (ADR-002 §3).")

    private fun SlussenStorage.close() {
        main.close(); device.close(); journal.close()
    }

    /** Runs [operation] inside a transaction that fails right after it, before the commit. */
    private suspend fun SlussenStorage.failingBeforeTheCommit(operation: suspend () -> Unit) {
        val failure = runCatching { main.withTransaction { operation(); throw Injected() } }.exceptionOrNull()
        assertTrue(failure is Injected, "$failure")
    }

    /** What the Upload operations change, for a comparison before and after a failed one. */
    private suspend fun SlussenStorage.everything(): List<Any?> = listOf(
        main.uploads().sentRecords(), main.uploads().plans(), main.uploads().transferCounterparts(), main.coordinator().state(),
        main.connections().mappings(),
    )

    /** The ids of Household, Checking, Reserve Savings, Kestrel Checking and its Bank Transaction TX-1. */
    private data class Household(val budget: Long, val checking: Long, val reserve: Long, val bankAccount: Long, val transaction: Long)

    private suspend fun household(storage: SlussenStorage): Household {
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
        val checking = budget.budgetAccounts.single { it.name == "Checking" }.id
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
                budgetAccountId = checking,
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
        return Household(
            budget.id, checking, budget.budgetAccounts.single { it.name == "Reserve Savings" }.id, added.bankAccountId,
            storage.fetches.bankTransactionsOf(added.bankAccountId).single().id,
        )
    }

    /** A plan of one send of TX-1 to Checking, as [kind], stored by O-6 with the mode Plan Open for it. */
    private suspend fun prepared(storage: SlussenStorage, at: Household, kind: UploadWriteKind = UploadWriteKind.Create): Long =
        planOf(storage, at, listOf(send(at, kind = kind)))

    /** A send of TX-1 at [position] to [budgetAccountId], as [kind]; a retry of [reused] when given, as O-6 states one. */
    private fun send(
        at: Household,
        budgetAccountId: Long = at.checking,
        kind: UploadWriteKind = UploadWriteKind.Create,
        position: Int = 1,
        reused: SentRecordEntity? = null,
    ) = UploadPlanItem(
        position = position, kind = kind, storedBankTransaction = at.transaction, budgetAccountId = budgetAccountId,
        importIdentifier = reused?.importIdentifier ?: "SL:invented:0", occurrence = reused?.occurrence ?: 0, bookedDate = oct14,
        amount = Amount(-50000), payeeSent = "ONLINE TRANSFER", memoSent = null, cleared = false,
        transferBudgetAccountId = at.reserve.takeIf { kind == UploadWriteKind.LinkedTransfer },
        clearCounterpart = (kind == UploadWriteKind.LinkedTransfer).takeIf { kind == UploadWriteKind.LinkedTransfer },
        reusedSentRecordId = reused?.id, reusedOutcome = reused?.outcome?.let { text -> SentRecordOutcome.entries.single { it.text == text } },
        reusedSentAt = reused?.sentAt,
    )

    /** A plan of [items] stored by O-6, from the mode Normal, with the mode Plan Open for it. */
    private suspend fun planOf(storage: SlussenStorage, at: Household, items: List<UploadPlanItem>): Long {
        val plan = UploadPlanToStore(
            budgetId = at.budget, bankAccountId = null, preparedAt = now, expiresAt = now.plusSeconds(900),
            newCount = items.count { it.reusedSentRecordId == null }, matchCount = 0,
            counterpartCount = 0, totalInflow = Amount(0), totalOutflow = Amount(50000),
            eligible = listOf(PlannedEligibleTransaction(at.transaction, UploadKind.New, clearCounterpart = false)),
            items = items,
        )
        return (storage.uploads.preparePlan(at.budget, null) { plan } as PlanStored.Prepared).plan.id
    }

    /** A first send of TX-1 to Checking answered [outcome] and its Upload ended (O-7, O-8, O-9): the Sent Record a retry reuses. */
    private suspend fun sentOnce(storage: SlussenStorage, at: Household, outcome: OutcomeToStore): SentRecordEntity {
        val planId = prepared(storage, at)
        storage.uploads.confirmPlan(planId, now, true)
        storage.uploads.recordOutcomes(planId, at.checking, listOf(outcome))
        storage.uploads.finishUpload(planId)
        return storage.main.uploads().sentRecordsOfPlan(planId).single()
    }

    /** Sets the outcome of Sent Record [id] as a damaged or concurrent write would, without a raise of state_version. */
    private fun SlussenStorage.setOutcomeBehindTheBack(id: Long, outcome: SentRecordOutcome) {
        main.openHelper.writableDatabase.execSQL("UPDATE sent_record SET outcome = ? WHERE id = ?", arrayOf<Any>(outcome.text, id))
    }

    private suspend fun stateVersion(storage: SlussenStorage): Long = checkNotNull(storage.main.coordinator().stateVersion())

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("BR-006 (O-7): the Sent Record Not Yet Known, first_sent_at, the plan Confirmed and the mode Uploading are stored in one transaction, read back after a restart of the storage")
    fun o7StoresTheSentRecordBeforeTheSend() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        val version = stateVersion(storage)

        storage.uploads.confirmPlan(planId, now, refusesReusedImportIdentifier = true)
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        val record = restarted.main.uploads().sentRecordsOfPlan(planId).single()
        assertEquals(SentRecordOutcome.NotYetKnown.text, record.outcome)
        assertEquals(at.checking, record.budgetAccountId)
        assertEquals(now, record.sentAt)
        assertEquals(UploadPlanState.Confirmed, restarted.uploads.plan(planId)?.state)
        assertEquals(CoordinatorMode.Uploading, restarted.coordinator.mode())
        assertEquals(now, restarted.main.connections().mappingOf(at.bankAccount)?.firstSentAt)
        assertTrue(stateVersion(restarted) > version)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A7: Sent Record Cannot Be Stored", businessRules = ["BR-006"])
    @DisplayName("A7 (O-7): a failure planted before the commit stores nothing: no Sent Record, no first_sent_at, the plan awaits confirmation in Plan Open")
    fun o7FailingBeforeTheCommitStoresNothing() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        val before = storage.everything()

        storage.failingBeforeTheCommit { storage.uploads.confirmPlan(planId, now, refusesReusedImportIdentifier = true) }

        assertEquals(before, storage.everything())
        assertEquals(CoordinatorMode.PlanOpen, storage.coordinator.mode())
        assertNull(storage.main.connections().mappingOf(at.bankAccount)?.firstSentAt)
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A5: Plan Expired or Something Changed", businessRules = ["BR-003", "BR-004"])
    @DisplayName("A5 (O-7): past the expiry, or after state_version changed, O-7 refuses and stores nothing")
    fun o7RefusesAnExpiredOrChangedPlan() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        val before = storage.everything()

        assertThrows(PlanExpired::class.java) { runBlocking { storage.uploads.confirmPlan(planId, now.plusSeconds(900), true) } }
        assertEquals(before, storage.everything())
        storage.main.coordinator().raiseStateVersion()
        val changed = storage.everything()
        assertThrows(SentRecordNotStored::class.java) { runBlocking { storage.uploads.confirmPlan(planId, now, true) } }
        assertEquals(changed, storage.everything())
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006", "BR-012"])
    @DisplayName("Step 9 (O-8): an outcome is stored in one transaction; a failure planted before its commit leaves the send Not Yet Known; a new send answered NotSent loses its Sent Record, and the first_sent_at its O-7 set is empty again (S-B-129)")
    fun o8StoresEachOutcome() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        storage.uploads.confirmPlan(planId, now, true)
        val before = storage.everything()

        storage.failingBeforeTheCommit { storage.uploads.recordOutcomes(planId, at.checking, listOf(OutcomeToStore.Written(1, "ref-1"))) }
        assertEquals(before, storage.everything())

        storage.uploads.recordOutcomes(planId, at.checking, listOf(OutcomeToStore.NotSent(1)))
        assertTrue(storage.main.uploads().sentRecordsOfPlan(planId).isEmpty())
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        assertTrue(restarted.main.uploads().sentRecords().isEmpty())
        assertNull(restarted.main.connections().mappingOf(at.bankAccount)?.firstSentAt)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("Step 9 (O-8): Written is stored with the Budget App's reference, read back after a restart of the storage")
    fun o8StoresWritten() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        storage.uploads.confirmPlan(planId, now, true)

        storage.uploads.recordOutcomes(planId, at.checking, listOf(OutcomeToStore.Written(1, "ref-1")))
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        val record = restarted.main.uploads().sentRecordsOfPlan(planId).single()
        assertEquals(SentRecordOutcome.Written.text, record.outcome)
        assertEquals("ref-1", record.budgetAppReference)
        assertEquals(listOf(planId), listOfNotNull(restarted.uploads.latestConfirmed(at.budget)?.plan?.id))
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-009", "BR-010"])
    @DisplayName("Step 10 (O-14): a new Transfer Counterpart is stored Cleared with the leg's Sent Record; a failure planted before the commit stores none")
    fun o14StoresTheClearing() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at, UploadWriteKind.LinkedTransfer)
        storage.uploads.confirmPlan(planId, now, true)
        storage.uploads.recordOutcomes(planId, at.checking, listOf(OutcomeToStore.Written(1, "ref-1")))
        val clearing = ClearingToStore.NewCounterpart(planId, 1, at.reserve, "cp-1", cleared = true, at = now)
        val before = storage.everything()

        storage.failingBeforeTheCommit { storage.uploads.recordClearing(clearing) }
        assertEquals(before, storage.everything())

        storage.uploads.recordClearing(clearing)
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        val counterpart = restarted.main.uploads().transferCounterparts().single()
        assertEquals(TransferCounterpartState.Cleared.text, counterpart.state)
        assertEquals(restarted.main.uploads().sentRecordsOfPlan(planId).single().id, counterpart.sentRecordId)
        assertEquals(SentRecordOutcome.Written.text, restarted.main.uploads().sentRecordsOfPlan(planId).single().outcome)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-005", "BR-007"])
    @DisplayName("Step 12 (O-9): the sends still Not Yet Known become Unknown and the mode Normal in one transaction; a failure planted before the commit changes nothing")
    fun o9EndsTheUpload() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        storage.uploads.confirmPlan(planId, now, true)
        val before = storage.everything()

        storage.failingBeforeTheCommit { storage.uploads.finishUpload(planId) }
        assertEquals(before, storage.everything())

        assertEquals(1, storage.uploads.finishUpload(planId))
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        assertEquals(SentRecordOutcome.Unknown.text, restarted.main.uploads().sentRecordsOfPlan(planId).single().outcome)
        assertEquals(CoordinatorMode.Normal, restarted.coordinator.mode())
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-019"])
    @DisplayName("ADR-007 §8, S-B-121: the restart in Uploading names the plan it cut short, makes its send Unknown and the mode Normal and sets the Comparison marker, in one commit; the plan stays Confirmed")
    fun restartInUploading() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        storage.uploads.confirmPlan(planId, now, true)
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        val restart = restarted.uploads.restart()

        assertEquals(planId, restart.interruptedPlan)
        assertEquals(1, restart.unknownSends)
        assertEquals(UploadPlanState.Confirmed, restarted.uploads.plan(planId)?.state)
        assertEquals(CoordinatorMode.Normal, restarted.coordinator.mode())
        // S-B-121: the statuses are given again from stored data at this start (ADR-007 §3a).
        assertEquals(true, restarted.main.budgetAppCopy().comparisonPending())
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006"])
    @DisplayName("BR-006 (O-7): a retry updates the reused Sent Record, its id kept, to Not Yet Known for this plan, and inserts none")
    fun o7UpdatesTheReusedRecord() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val first = sentOnce(storage, at, OutcomeToStore.Unknown(1))
        val planId = planOf(storage, at, listOf(send(at, reused = first)))
        val later = now.plusSeconds(60)

        storage.uploads.confirmPlan(planId, later, refusesReusedImportIdentifier = true)
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        val record = restarted.main.uploads().sentRecords().single()
        assertEquals(first.id, record.id)
        assertEquals(SentRecordOutcome.NotYetKnown.text, record.outcome)
        assertEquals(planId, record.uploadPlanId)
        assertEquals(later, record.sentAt)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A7: Sent Record Cannot Be Stored", businessRules = ["BR-006"])
    @DisplayName("A7 (O-7 step 2): a retry whose Sent Record's outcome is no longer the one captured at preparation is refused, and nothing is stored")
    fun o7RefusesAReusedRecordThatChanged() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val first = sentOnce(storage, at, OutcomeToStore.Rejected(1))
        val planId = planOf(storage, at, listOf(send(at, reused = first)))
        storage.setOutcomeBehindTheBack(first.id, SentRecordOutcome.Written)
        val before = storage.everything()

        assertThrows(SentRecordNotStored::class.java) { runBlocking { storage.uploads.confirmPlan(planId, now, true) } }

        assertEquals(before, storage.everything())
        assertEquals(CoordinatorMode.PlanOpen, storage.coordinator.mode())
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006"])
    @DisplayName("S-B-106 (O-7): to a Budget App that does not refuse a reused Import Identifier, an unknown send is sent again only on an Import Anyway decided after that send")
    fun o7ResendsAnUnknownSendOnlyOnALaterImportAnyway() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val first = sentOnce(storage, at, OutcomeToStore.Unknown(1))
        val decisions = storage.main.reviewDecisions()

        for (decidedAt in listOf(null, first.sentAt.minusSeconds(1), first.sentAt)) {
            if (decidedAt != null) decisions.store(ReviewDecisionEntity(0, at.transaction, ReviewChoice.ImportAnyway.text, null, null, null, decidedAt))
            val planId = planOf(storage, at, listOf(send(at, reused = first)))
            val before = storage.everything()
            assertThrows(SentRecordNotStored::class.java) { runBlocking { storage.uploads.confirmPlan(planId, now, refusesReusedImportIdentifier = false) } }
            assertEquals(before, storage.everything())
            storage.uploads.endPlan(planId, UploadPlanState.Cancelled)
        }
        decisions.store(ReviewDecisionEntity(0, at.transaction, ReviewChoice.ImportAnyway.text, null, null, null, first.sentAt.plusSeconds(1)))
        val planId = planOf(storage, at, listOf(send(at, reused = first)))

        storage.uploads.confirmPlan(planId, now.plusSeconds(60), refusesReusedImportIdentifier = false)

        assertEquals(SentRecordOutcome.NotYetKnown.text, storage.main.uploads().sentRecord(first.id)?.outcome)
        assertEquals(UploadPlanState.Confirmed, storage.uploads.plan(planId)?.state)
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006"])
    @DisplayName("S-B-85, S-B-129 (O-8): a retry answered NotSent gets back the outcome and the time of sending its item kept from preparation and keeps its Sent Record; an earlier first_sent_at is not touched")
    fun o8NotSentRestoresTheReusedRecord() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val first = sentOnce(storage, at, OutcomeToStore.Rejected(1))
        val planId = planOf(storage, at, listOf(send(at, reused = first)))
        storage.uploads.confirmPlan(planId, now.plusSeconds(60), true)
        assertEquals(now.plusSeconds(60), storage.main.uploads().sentRecord(first.id)?.sentAt)

        storage.uploads.recordOutcomes(planId, at.checking, listOf(OutcomeToStore.NotSent(1)))
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        val record = restarted.main.uploads().sentRecords().single()
        assertEquals(first.id, record.id)
        assertEquals(SentRecordOutcome.Rejected.text, record.outcome)
        assertEquals(at.checking, record.budgetAccountId)
        assertEquals(first.sentAt, record.sentAt)
        assertEquals(first.sentAt, restarted.main.connections().mappingOf(at.bankAccount)?.firstSentAt)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("ADR-002 O-7 step 3: a retry of a Rejected send after a move of its Account Mapping records first_sent_at of the new mapping")
    fun o7RecordsFirstSentOnARejectedRetryAfterAMove() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val first = sentOnce(storage, at, OutcomeToStore.Rejected(1))
        storage.main.openHelper.writableDatabase.execSQL(
            "UPDATE account_mapping SET budget_account_id = ?, first_sent_at = NULL WHERE bank_account_id = ?", arrayOf<Any>(at.reserve, at.bankAccount),
        )
        val planId = planOf(storage, at, listOf(send(at, budgetAccountId = at.reserve, reused = first)))
        val later = now.plusSeconds(60)

        storage.uploads.confirmPlan(planId, later, true)
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        assertEquals(later, restarted.main.connections().mappingOf(at.bankAccount)?.firstSentAt)
        assertEquals(at.reserve, restarted.main.uploads().sentRecord(first.id)?.budgetAccountId)
        // S-B-129: not sent after all, nothing went through the new mapping.
        restarted.uploads.recordOutcomes(planId, at.reserve, listOf(OutcomeToStore.NotSent(1)))
        assertNull(restarted.main.connections().mappingOf(at.bankAccount)?.firstSentAt)
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("S-B-74: the latest confirmed plan is read back until a later plan of the Budget is prepared, then none")
    fun latestConfirmedUntilALaterPlan() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val first = sentOnce(storage, at, OutcomeToStore.Unknown(1))
        assertEquals(first.uploadPlanId, storage.uploads.latestConfirmed(at.budget)?.plan?.id)

        planOf(storage, at, listOf(send(at, reused = first)))

        assertNull(storage.uploads.latestConfirmed(at.budget))
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006", "BR-010"])
    @DisplayName("ADR-002 §3: O-8 and O-14 raise state_version whenever they change a row, and leave it when they change none")
    fun o8AndO14RaiseTheStateVersion() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at, UploadWriteKind.LinkedTransfer)
        storage.uploads.confirmPlan(planId, now, true)

        var version = stateVersion(storage)
        storage.uploads.recordOutcomes(planId, at.checking, listOf(OutcomeToStore.Written(1, "ref-1")))
        assertTrue(stateVersion(storage) > version, "O-8 changed a Sent Record")
        version = stateVersion(storage)
        storage.uploads.recordOutcomes(planId, at.checking, listOf(OutcomeToStore.Unknown(1)))
        assertEquals(version, stateVersion(storage), "O-8 changed no row: the send is settled already")
        storage.uploads.recordClearing(ClearingToStore.NewCounterpart(planId, 1, at.reserve, "cp-1", cleared = false, at = now))
        assertTrue(stateVersion(storage) > version, "O-14 stored a Transfer Counterpart")
        version = stateVersion(storage)
        val counterpart = storage.main.uploads().transferCounterparts().single()
        storage.uploads.recordClearing(ClearingToStore.Cleared(counterpart.id, now))
        assertTrue(stateVersion(storage) > version, "O-14 marked it Cleared")
        version = stateVersion(storage)
        storage.uploads.recordClearing(ClearingToStore.Cleared(counterpart.id, now))
        assertEquals(version, stateVersion(storage), "O-14 changed no row: it is Cleared already")
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A7: Sent Record Cannot Be Stored", businessRules = ["BR-006"])
    @DisplayName("A7 (C5b review): O-7 refuses a plan with two items that send one Bank Transaction, and stores nothing")
    fun o7RefusesTwoSendsOfOneBankTransaction() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = planOf(storage, at, listOf(send(at), send(at, budgetAccountId = at.reserve, position = 2)))
        val before = storage.everything()

        assertThrows(SentRecordNotStored::class.java) { runBlocking { storage.uploads.confirmPlan(planId, now, true) } }

        assertEquals(before, storage.everything())
        assertEquals(CoordinatorMode.PlanOpen, storage.coordinator.mode())
        storage.close()
    }

    // ---- ADR-005 §7, E-05: each commit of the Upload protocol with a failure planted before it, and the process ended between them ----
    // A process that ends leaves what its committed transactions wrote (`synchronous = FULL`, the rollback journal
    // truncated at each commit; ADR-002 §4): here the storage is closed between two operations and opened again as the
    // next start opens it. The checklist of the build-out plan (§7) adds a real `am force-stop` on the phone.

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002", "BR-005"])
    @DisplayName("E-05 (O-6): a plan whose preparation fails before its commit stores nothing: no plan, no item, the mode Normal and state_version unchanged")
    fun o6FailingBeforeTheCommitStoresNothing() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val before = storage.everything()

        storage.failingBeforeTheCommit { prepared(storage, at) }

        assertEquals(before, storage.everything())
        assertEquals(CoordinatorMode.Normal, storage.coordinator.mode())
        assertNull(storage.uploads.openPlan())
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A3: Decision Changed While the Plan Awaits Confirmation", businessRules = ["BR-005"])
    @DisplayName("E-05 (O-6, A3): a replacing plan that fails before its commit leaves the replaced plan awaiting confirmation in Plan Open, and stores no second plan")
    fun aReplacingO6FailingBeforeTheCommitKeepsTheOldPlan() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        val before = storage.everything()

        storage.failingBeforeTheCommit { storage.uploads.preparePlan(at.budget, planId) { null } }

        assertEquals(before, storage.everything())
        assertEquals(planId, storage.uploads.openPlan()?.id)
        assertEquals(UploadPlanState.AwaitingConfirmation, storage.uploads.plan(planId)?.state)
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A2: Operator Cancels or Leaves the Upload Plan", businessRules = ["BR-019"])
    @DisplayName("E-05 (A2, A4): a cancel or an expiry of the plan that fails before its commit leaves it awaiting confirmation in Plan Open")
    fun aPlanEndFailingBeforeTheCommitKeepsThePlan() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        val before = storage.everything()

        storage.failingBeforeTheCommit { storage.uploads.endPlan(planId, UploadPlanState.Cancelled) }
        storage.failingBeforeTheCommit { storage.uploads.endPlan(planId, UploadPlanState.Expired) }

        assertEquals(before, storage.everything())
        assertEquals(CoordinatorMode.PlanOpen, storage.coordinator.mode())
        storage.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-019"])
    @DisplayName("E-05 (ADR-007 §8): the restart's own transaction failing before its commit changes nothing; the next start makes the send Unknown and the mode Normal")
    fun theRestartFailingBeforeItsCommitIsDoneAtTheNextStart() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        storage.uploads.confirmPlan(planId, now, true)
        val before = storage.everything()

        storage.failingBeforeTheCommit { storage.uploads.restart() }
        assertEquals(before, storage.everything())
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        assertEquals(planId, restarted.uploads.restart().interruptedPlan)
        assertEquals(SentRecordOutcome.Unknown.text, restarted.main.uploads().sentRecordsOfPlan(planId).single().outcome)
        assertEquals(CoordinatorMode.Normal, restarted.coordinator.mode())
        assertEquals(true, restarted.main.budgetAppCopy().comparisonPending())
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006", "BR-019"])
    @DisplayName("E-05: the process ended after an outcome was stored (O-8) and before the Upload ended (O-9): the next start keeps Written with its reference, makes nothing Unknown and the mode Normal")
    fun endedAfterO8KeepsTheOutcome() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at)
        storage.uploads.confirmPlan(planId, now, true)
        storage.uploads.recordOutcomes(planId, at.checking, listOf(OutcomeToStore.Written(1, "ref-1")))
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        val restart = restarted.uploads.restart()

        assertEquals(planId, restart.interruptedPlan)
        assertEquals(0, restart.unknownSends)
        val record = restarted.main.uploads().sentRecordsOfPlan(planId).single()
        assertEquals(SentRecordOutcome.Written.text, record.outcome)
        assertEquals("ref-1", record.budgetAppReference)
        assertEquals(CoordinatorMode.Normal, restarted.coordinator.mode())
        restarted.close()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A11: Marking a Transfer Counterpart Cleared Fails", businessRules = ["BR-010"])
    @DisplayName("E-05: the process ended after the clearing was stored (O-14) and before the Upload ended (O-9): the next start keeps the counterpart Cleared and the leg Written")
    fun endedAfterO14KeepsTheClearing() = runBlocking {
        val storage = SlussenStorage.open(DeviceFiles.context, clock)
        val at = household(storage)
        val planId = prepared(storage, at, UploadWriteKind.LinkedTransfer)
        storage.uploads.confirmPlan(planId, now, true)
        storage.uploads.recordOutcomes(planId, at.checking, listOf(OutcomeToStore.Written(1, "ref-1")))
        storage.uploads.recordClearing(ClearingToStore.NewCounterpart(planId, 1, at.reserve, "cp-1", cleared = true, at = now))
        storage.close()

        val restarted = SlussenStorage.open(DeviceFiles.context, clock)
        restarted.uploads.restart()

        assertEquals(TransferCounterpartState.Cleared.text, restarted.main.uploads().transferCounterparts().single().state)
        assertEquals(SentRecordOutcome.Written.text, restarted.main.uploads().sentRecordsOfPlan(planId).single().outcome)
        assertEquals(CoordinatorMode.Normal, restarted.coordinator.mode())
        restarted.close()
    }
}
