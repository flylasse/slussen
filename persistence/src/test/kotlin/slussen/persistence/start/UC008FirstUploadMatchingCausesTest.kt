package slussen.persistence.start

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slussen.core.connection.BudgetsRead
import slussen.core.connection.PairOutcome
import slussen.core.fetch.FetchStart
import slussen.core.fileimport.FileImportOutcome
import slussen.core.firstupload.CompareOutcome
import slussen.core.firstupload.ConfirmOutcome
import slussen.core.firstupload.FirstUploadMatchingStep
import slussen.core.identity.IdentifierKey
import slussen.core.identity.IdentifierKeys
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BankChoice
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.TransactionStatus
import slussen.core.settings.StartOverOutcome
import slussen.core.settings.StartOverResult
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.fileformat.ConversionResult
import slussen.pluginapi.fileformat.ReferenceKind
import slussen.pluginapi.fileformat.StandardImportFile
import slussen.pluginapi.fileformat.StandardImportTransaction
import slussen.pluginapi.provider.BankAccountResult
import slussen.pluginapi.provider.DeliveredBankAccount
import slussen.pluginapi.provider.FetchResponse
import slussen.pluginapi.provider.ProviderTransaction
import slussen.pluginapi.provider.SourceOutcome
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import slussen.testing.ExampleData.amount
import slussen.testing.MutableClock
import slussen.testing.TestSlice
import java.io.File
import java.time.Duration
import java.time.LocalDate

/**
 * Each cause of a First Upload Matching (UC-006 BR-017, UC-008 A9, BR-009; ADR-002 §6), from its start through the
 * Comparison to the confirmation, as far as a JVM test runs it: the start sequence of ADR-002 §6 on real files classifies
 * the start (a new installation, a restore from a device backup, the last good copy, Start Over), O-12 opens the First
 * Upload Matching on the core's fakes with what that start leaves, and the Budget App holds Slussen's earlier Uploads:
 * Kestrel Checking's, under the `P:` key its Data Provider gives again (ADR-008 §2a), are Already In Budget App by their
 * Import Identifiers; Harbor HSA's, a File Format Bank Account added again with a new `G:` key, are found by resemblance
 * and held for review (UC-003 BR-008); and four cases each of which only one rule of the matching holds back (review
 * C4 item 6): an earlier Upload in a Budget not served (BR-019), one in another Budget Account than the mapping now
 * names, its date moved in the Budget App beyond the Matching Date Window (BR-003), a Typed Entry (BR-006), and a File
 * Format Bank Account with a `B:` key mapped elsewhere than its earlier Upload (ADR-008 §2a, BR-003). Nothing the Budget
 * App already holds is New, nothing is uploaded before the confirmation, and nothing is written to the Budget App. Every
 * name, amount and identifier is invented (C-005).
 */
@DisplayName("UC-008: Check Import Status, A9 First Upload Matching after each cause")
class UC008FirstUploadMatchingCausesTest {
    @TempDir
    lateinit var root: File

    private val files by lazy { StartFiles(File(root, "databases").apply { mkdirs() }, File(root, "no_backup").apply { mkdirs() }) }
    private val readable = DatabaseCheck { !it.readText().startsWith("GARBAGE") }
    private val oct14 = LocalDate.of(2026, 10, 14)

    /** The key O-15 gives Kestrel Checking, which Kestrel Feeds identifies by its reference: derived again from the same Source. */
    private val checkingKey = IdentifierKey("P:13:example-feeds9:acct-4410")

    /** The `G:` key Harbor HSA had on the installation that uploaded it, which no later installation derives again. */
    private val earlierHsaKey = IdentifierKeys.generated("0f8c2b6e-9a41-4d3c-8e57-2b9d6a1c4f80")

    private val hsaLine = StandardImportTransaction("ref:2026-10-14:-42000", ReferenceKind.Derived, oct14, amount(-42), USD, "HARBOR PHARMACY", null, true)

    /** The `B:` key of Harbor HSA Two, a File Format Bank Account with its balance from Kestrel Feeds' acct-7702, written out from ADR-008 §2a. */
    private val hsaTwoKey = IdentifierKey("B:13:example-feeds9:acct-7702")

    private val hsaTwoLine = StandardImportTransaction("ref:2026-10-14:-55000", ReferenceKind.Derived, oct14, amount(-55), USD, "HARBOR CLINIC", null, true)

    /** A date the Operator moved an earlier Upload to in the Budget App, beyond the Matching Date Window, so that only its Import Identifier finds it. */
    private val moved = oct14.minusDays(40)

    /** Old Household: a Budget the Budget App lists that the data Slussen starts from does not hold (UC-003 BR-019). */
    private val oldHousehold = slussen.pluginapi.budgetapp.BudgetRead(
        "budget-old", "Old Household", USD, listOf(slussen.pluginapi.budgetapp.BudgetAccountRead("ba-old", "Old Checking", amount(0))),
    )

    private fun checkingIdentifier(reference: String) =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(checkingKey, "example-feeds", reference))

    private fun TestSlice.hsaTwoIdentifier() =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(hsaTwoKey, plugins.fileFormats.single().sourceKey, hsaTwoLine.reference))

    private fun TestSlice.hsaIdentifier(key: IdentifierKey) =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(key, plugins.fileFormats.single().sourceKey, hsaLine.reference))

    private fun budgetAppRead(reference: String, account: String, money: Amount, identifier: String?, date: LocalDate = oct14) =
        BudgetAppTransactionRead(
            reference, account, date, money, "PLANTED-PAYEE", null, identifier, if (identifier == null) EntryKind.Typed else EntryKind.Imported, null, ReadState.Present, true, true,
        )

    /** The Budget App holds what an earlier installation, or this one after its backup, uploaded; before that, nothing. */
    private fun TestSlice.budgetAppHolds(earlierUploads: Boolean) {
        budgetApp.reader.readBudgetsAnswer = ReadResult.Answered(ExampleData.budgetsRead() + oldHousehold)
        budgetApp.reader.changesAnswer = { asked ->
            val held = if (!earlierUploads) {
                emptyList()
            } else {
                when (asked.budgetReference) {
                    "budget-household" -> listOf(
                        budgetAppRead("ynab-1", "ba-checking", amount(-64, 180), checkingIdentifier("TX-UPLOADED-1")),
                        budgetAppRead("ynab-2", "ba-checking", amount(-12), checkingIdentifier("TX-UPLOADED-2")),
                        // BR-003: uploaded through a mapping to Reserve Savings that the data started from lacks, its date moved since.
                        budgetAppRead("ynab-moved", "ba-reserve", amount(-31), checkingIdentifier("TX-MOVED"), moved),
                        // BR-006: typed by hand.
                        budgetAppRead("ynab-typed", "ba-checking", amount(-18), null),
                    )
                    "budget-care" -> listOf(
                        budgetAppRead("ynab-hsa", "ba-health", amount(-42), hsaIdentifier(earlierHsaKey)),
                        // ADR-008 §2a, BR-003: Harbor HSA Two's earlier Upload, in another Budget Account than it is mapped to now, its date moved since.
                        budgetAppRead("ynab-hsa-two", "ba-health", amount(-55), hsaTwoIdentifier(), moved),
                    )
                    // BR-019: uploaded into a Budget the data started from does not hold.
                    "budget-old" -> listOf(budgetAppRead("ynab-old", "ba-old", amount(-27), checkingIdentifier("TX-ELSEWHERE")))
                    else -> emptyList()
                }
            }
            ReadResult.Answered(ChangeSet(held, ChangeCursor("k-${asked.budgetReference}-${budgetApp.reader.changeReads.size}")))
        }
    }

    private suspend fun TestSlice.budgetAccountId(name: String): Long = connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id

    /** Credentials, Household and Care Fund served, and Kestrel Checking added from Kestrel Feeds through O-15 itself. */
    private suspend fun TestSlice.checkingInUse(vararg references: String): Long {
        enterCredentials()
        val read = connect.readBudgets() as BudgetsRead.Listed
        connect.chooseBudgets(read.budgets, setOf("budget-household", "budget-care"))
        val bank = connectionStore.bankNamed("Kestrel Bank").id
        offeredStore.replaceOffered(
            feedsId, null, listOf(ExampleData.offered("acct-4410", "CHK", "checking", USD, null, amount(100), bank, clock.instant(), fingerprint = null)),
        )
        val offered = offeredStore.offered().single { it.providerReference == "acct-4410" }.id
        val id = (connect.add(offered, budgetAccountId("Checking"), "Kestrel Checking", BankAccountType.Checking, BankChoice.Known(bank), null) as PairOutcome.Added).bankAccountId
        answerFeeds(*references)
        return id
    }

    private fun TestSlice.answerFeeds(vararg references: String) {
        val all = listOf(
            "TX-UPLOADED-1" to amount(-64, 180), "TX-UPLOADED-2" to amount(-12), "TX-MOVED" to amount(-31), "TX-TYPED" to amount(-18), "TX-ELSEWHERE" to amount(-27),
        )
        val transactions = all.filter { it.first in references }.map { (reference, money) ->
            ProviderTransaction.Interpretable(reference, oct14, money, USD, "Corner Grocer", null, true)
        }
        feeds.fetchAnswer = {
            FetchResponse(
                SourceOutcome.Completed, emptyList(),
                listOf(DeliveredBankAccount("acct-4410", "Kestrel Bank", "CHK", "checking", USD, null, BankAccountResult.Read(transactions, amount(100)))),
            )
        }
    }

    private suspend fun TestSlice.fetchFeeds() {
        clock.advance(Duration.ofMinutes(61))
        assertInstanceOf(FetchStart.Ran::class.java, fetch.fetch(feedsKey, false))
    }

    /** Harbor HSA, added from Transaction Files without a balance (a new `G:` key), and its file with the line uploaded before imported. */
    private suspend fun TestSlice.hsaAddedAndImported(): Long {
        val added = connect.addFromTransactionFiles(
            plugins.fileFormats.single().id, BankAccountType.Savings, BankChoice.Named("Harbor Health Trust"), null,
            budgetAccountId("Health Savings"), "Harbor HSA", null, USD,
        )
        val hsa = assertInstanceOf(PairOutcome.Added::class.java, added).bankAccountId
        fileFormat.answer = { ConversionResult.Converted(StandardImportFile(listOf(hsaLine))) }
        assertInstanceOf(FileImportOutcome.Imported::class.java, fileImport.import(hsa, "an invented file".toByteArray()))
        return hsa
    }

    /** Harbor HSA Two, added from Transaction Files with its balance from Kestrel Feeds (its `B:` key), mapped to Reserve Savings, and its file imported. */
    private suspend fun TestSlice.hsaTwoAddedAndImported(): Long {
        // The Offered Bank Account of its balance, as the last Fetch of Kestrel Feeds left it.
        val bank = connectionStore.bankNamed("Kestrel Bank").id
        offeredStore.replaceOffered(
            feedsId, null,
            listOf(
                ExampleData.offered("acct-4410", "CHK", "checking", USD, null, amount(100), bank, clock.instant(), fingerprint = null),
                ExampleData.offered("acct-7702", "HSA BAL", "savings", USD, null, amount(900), bank, clock.instant(), fingerprint = null),
            ),
        )
        val balance = offeredStore.offered().single { it.providerReference == "acct-7702" }.id
        val added = connect.addFromTransactionFiles(
            plugins.fileFormats.single().id, BankAccountType.Savings, BankChoice.Named("Harbor Health Trust"), balance,
            budgetAccountId("Reserve Savings"), "Harbor HSA Two", null, USD,
        )
        val hsaTwo = assertInstanceOf(PairOutcome.Added::class.java, added).bankAccountId
        assertEquals(hsaTwoKey, connectionStore.bankAccounts().single { it.id == hsaTwo }.importIdentifierKey, "the B: key, derived again from the same Source")
        fileFormat.answer = { ConversionResult.Converted(StandardImportFile(listOf(hsaTwoLine))) }
        assertInstanceOf(FileImportOutcome.Imported::class.java, fileImport.import(hsaTwo, "another invented file".toByteArray()))
        return hsaTwo
    }

    /**
     * From the start that opened the First Upload Matching of [cause] through the Comparison to the confirmation: what the
     * Budget App holds is marked, Harbor HSA's line is held for review, nothing is New or Eligible before or after the
     * Comparison, and the confirmation closes it.
     */
    private suspend fun TestSlice.comparedAndConfirmed(cause: FirstUploadMatchingCause, checking: Long, hsa: Long) {
        val step = assertInstanceOf(FirstUploadMatchingStep.ToConfirm::class.java, assertInstanceOf(CompareOutcome.Compared::class.java, startFirstUploadMatching.compare()).step)

        val statuses = importStatusStore.bankTransactions.associate { it.importIdentifier to it.status }
        assertEquals(TransactionStatus.AlreadyInBudgetApp, statuses[checkingIdentifier("TX-UPLOADED-1")])
        assertEquals(TransactionStatus.AlreadyInBudgetApp, statuses[checkingIdentifier("TX-UPLOADED-2")])
        assertEquals(listOf(TransactionStatus.NeedsReview), importStatusStore.bankTransactionsOf(hsa).map { it.status }, "held for review by resemblance (UC-003 BR-008)")
        assertEquals(TransactionStatus.NeedsReview, statuses[checkingIdentifier("TX-ELSEWHERE")], "BR-019: its earlier Upload is in a Budget not served")
        assertEquals(TransactionStatus.NeedsReview, statuses[checkingIdentifier("TX-MOVED")], "BR-003: held only in another Budget Account")
        assertEquals(TransactionStatus.NeedsReview, statuses[checkingIdentifier("TX-TYPED")], "BR-006: a Typed Entry waits while First Upload Matching is open")
        val hsaTwo = connectionStore.bankAccounts().single { it.name == "Harbor HSA Two" }.id
        assertEquals(listOf(TransactionStatus.NeedsReview), importStatusStore.bankTransactionsOf(hsaTwo).map { it.status }, "ADR-008 §2a, BR-003: the B: key finds its earlier Upload in another Budget Account")
        assertTrue(importStatusStore.bankTransactions.none { it.status == TransactionStatus.New }, "nothing the Budget App holds is New")
        assertTrue(importStatusStore.transactionCounts().filter { it.bankAccountId in setOf(checking, hsa) }.all { it.eligible == 0 })
        assertEquals(2, step.budgets.single { it.name == "Household" }.alreadyInBudgetApp)
        assertEquals(1, step.budgets.single { it.name == "Care Fund" }.waitingForDecision)
        assertTrue(firstUploadMatching.uploadsWait(), "UC-006 BR-017: nothing is uploaded before the confirmation")

        val confirmed = assertInstanceOf(ConfirmOutcome.Confirmed::class.java, startFirstUploadMatching.confirm())
        assertEquals(listOf(cause), confirmed.causes)
        assertFalse(firstUploadMatching.uploadsWait())
        assertEquals(0, budgetApp.writer.calls, "nothing is written to the Budget App")
    }

    /** A restored backup or a last good copy: the data as it was saved, before the later Uploads, with a stored cursor. */
    private suspend fun TestSlice.savedBeforeTheLaterUploads(): Long {
        val checking = checkingInUse("TX-UPLOADED-1")
        budgetAppHolds(earlierUploads = false)
        fetchFeeds()
        assertEquals(listOf(TransactionStatus.New), importStatusStore.bankTransactionsOf(checking).map { it.status })
        return checking
    }

    /** After a start from data saved before the later Uploads: the Budget App holds them, and Harbor HSA, added after the save, is added again. */
    private suspend fun TestSlice.afterTheStartFromSavedData(cause: FirstUploadMatchingCause, checking: Long) {
        firstUploadMatchingStore.openCheck(cause, clock.instant())
        assertTrue(copyStore.cursors.isEmpty(), "ADR-002 §6 step 5: no stored cursor is read from")
        assertEquals(ConfirmOutcome.NotCompared, startFirstUploadMatching.confirm())
        budgetAppHolds(earlierUploads = true)
        val reads = budgetApp.reader.changeReads.size
        answerFeeds("TX-UPLOADED-1", "TX-UPLOADED-2", "TX-MOVED", "TX-TYPED", "TX-ELSEWHERE")
        fetchFeeds()
        assertTrue(budgetApp.reader.changeReads.drop(reads).all { it.since == null }, "the next read of every Budget is a first read over the read period")
        val hsa = hsaAddedAndImported()
        hsaTwoAddedAndImported()
        comparedAndConfirmed(cause, checking, hsa)
    }

    /** A new installation or Start Over: empty data, the same Bank Accounts added again, the Budget App holding the earlier Uploads. */
    private suspend fun TestSlice.afterAStartFromEmptyData(cause: FirstUploadMatchingCause) {
        firstUploadMatchingStore.openCheck(cause, clock.instant())
        val checking = checkingInUse("TX-UPLOADED-1", "TX-UPLOADED-2", "TX-MOVED", "TX-TYPED", "TX-ELSEWHERE")
        assertEquals(checkingKey, connectionStore.bankAccounts().single { it.id == checking }.importIdentifierKey, "derived again from the same Source")
        budgetAppHolds(earlierUploads = true)
        fetchFeeds()
        val hsa = hsaAddedAndImported()
        hsaTwoAddedAndImported()
        comparedAndConfirmed(cause, checking, hsa)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A new installation, from its start through the Comparison to the confirmation: Uploads under a key derived again are Already In Budget App, one under a G: key is held for review, nothing is New")
    fun aNewInstallation() = runTest {
        val outcome = StartSequence(files, readable, readable, readable, MutableClock()).run()
        assertEquals(FirstUploadMatchingCause.NewInstallation, outcome.firstUploadMatchingCause)

        TestSlice(startKind = outcome.kind).afterAStartFromEmptyData(outcome.firstUploadMatchingCause!!)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("A restore from a device backup, from its start through the Comparison to the confirmation: the Uploads made after the backup are found, by Import Identifier or by resemblance, and none is New")
    fun aRestoreFromADeviceBackup() = runTest {
        val slice = TestSlice()
        val checking = slice.savedBeforeTheLaterUploads()
        files.main.writeText("slussen.db restored by Android, without installation.id")

        val outcome = StartSequence(files, readable, readable, readable, MutableClock()).run()
        assertEquals(FirstUploadMatchingCause.RestoredBackup, outcome.firstUploadMatchingCause)

        slice.afterTheStartFromSavedData(outcome.firstUploadMatchingCause!!, checking)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-009"])
    @DisplayName("A start from the last good copy, from its start through the Comparison to the confirmation: the Uploads made after the copy are found, by Import Identifier or by resemblance, and none is New")
    fun aStartFromTheLastGoodCopy() = runTest {
        files.main.writeText("good transactions")
        StartSequence(files, readable, readable, readable, MutableClock()).run()
        StartSequence(files, readable, readable, readable, MutableClock()).finish()
        val slice = TestSlice()
        val checking = slice.savedBeforeTheLaterUploads()
        files.main.writeText("GARBAGE bytes")

        val outcome = StartSequence(files, readable, readable, readable, MutableClock()).run()
        assertEquals(FirstUploadMatchingCause.LastGoodCopy, outcome.firstUploadMatchingCause)

        slice.afterTheStartFromSavedData(outcome.firstUploadMatchingCause!!, checking)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A9: Operator Confirms First Upload Matching", businessRules = ["BR-009"])
    @DisplayName("Start Over (UC-010 A12), from Start Over itself and the start that deletes through the Comparison to the confirmation: Uploads under a key derived again are Already In Budget App, one under a G: key is held for review, nothing is New")
    fun startOver() = runTest {
        val old = TestSlice()
        old.checkingInUse("TX-UPLOADED-1")
        old.budgetAppHolds(earlierUploads = false)
        old.fetchFeeds()
        files.main.writeText("the old slussen.db")
        files.installationId.writeText("old-installation")
        startOverRecorded(old)

        val outcome = StartSequence(files, readable, readable, readable, MutableClock()).run()
        assertTrue(outcome.startedOver)
        assertEquals(FirstUploadMatchingCause.NewInstallation, outcome.firstUploadMatchingCause)
        assertFalse(files.main.exists())

        TestSlice(startKind = outcome.kind).also { it.random.nextBytes(ByteArray(64)) }.afterAStartFromEmptyData(outcome.firstUploadMatchingCause!!)
    }

    /** ADR-002 §3 O-17 steps 1-3: Start Over itself, recorded in the start intent on real files. */
    private suspend fun TestScope.startOverRecorded(old: TestSlice) {
        val restarted = CompletableDeferred<StartOverResult>()
        val answered = CompletableDeferred<StartOverOutcome>()
        backgroundScope.launch {
            answered.complete(old.startOverWith(store = FileStartOverStore(files)) { false }.startOver(restart = { restarted.complete(it); awaitCancellation() }))
        }
        select<Unit> {
            restarted.onAwait { }
            answered.onAwait { }
        }
        assertTrue(restarted.isCompleted, "Start Over was recorded and the process ended")
    }
}
