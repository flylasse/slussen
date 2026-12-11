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
    private suspend fun prepared(storage: SlussenStorage, at: Household, kind: UploadWriteKind = UploadWriteKind.Create): Long {
        val item = UploadPlanItem(
            position = 1, kind = kind, storedBankTransaction = at.transaction, budgetAccountId = at.checking,
            importIdentifier = "SL:invented:0", occurrence = 0, bookedDate = oct14, amount = Amount(-50000), payeeSent = "ONLINE TRANSFER",
            memoSent = null, cleared = false,
            transferBudgetAccountId = at.reserve.takeIf { kind == UploadWriteKind.LinkedTransfer },
            clearCounterpart = (kind == UploadWriteKind.LinkedTransfer).takeIf { kind == UploadWriteKind.LinkedTransfer },
        )
        val plan = UploadPlanToStore(
            budgetId = at.budget, bankAccountId = null, preparedAt = now, expiresAt = now.plusSeconds(900), newCount = 1, matchCount = 0,
            counterpartCount = 0, totalInflow = Amount(0), totalOutflow = Amount(50000),
            eligible = listOf(PlannedEligibleTransaction(at.transaction, UploadKind.New, clearCounterpart = false)),
            items = listOf(item),
        )
        return (storage.uploads.preparePlan(at.budget, null) { plan } as PlanStored.Prepared).plan.id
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
    @DisplayName("Step 9 (O-8): an outcome is stored in one transaction; a failure planted before its commit leaves the send Not Yet Known; a new send answered NotSent loses its Sent Record")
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
    @DisplayName("ADR-007 §8: the restart in Uploading names the plan it cut short, makes its send Unknown and the mode Normal; the plan stays Confirmed")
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
        restarted.close()
    }
}
