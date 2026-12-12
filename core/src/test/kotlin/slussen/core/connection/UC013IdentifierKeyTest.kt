package slussen.core.connection

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.fetch.FetchStart
import slussen.core.fileimport.FileImportOutcome
import slussen.core.identity.BankAccountFingerprint
import slussen.core.identity.IdentifierKey
import slussen.core.identity.IdentifierKeys
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BankChoice
import slussen.core.port.StoredBankAccount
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
import slussen.pluginapi.value.BankAccountNumber
import slussen.pluginapi.value.CurrencyCode
import slussen.testing.ExampleData
import slussen.testing.ExampleData.EUR
import slussen.testing.ExampleData.USD
import slussen.testing.ExampleData.amount
import slussen.testing.TestSlice
import java.time.Duration
import java.time.LocalDate

/**
 * Connect Budgets and Bank Accounts (UC-013): the identifier key a Bank Account gets as it is added (S-B-100; ADR-008
 * §2a; ADR-002 §3 O-15), through the core's entry functions on the fakes of `:testing`: `N:` and the fingerprint of the
 * number it is added with, else `P:` and its Data Provider's Source Key and reference, else `G:` and its generated
 * identifier; a key another Bank Account holds is replaced by the last form. The same Bank Account added again from the
 * same Source and number, on a new installation or after Start Over (which starts as one, UC-010 A12), gets the same key
 * and so the same Import Identifiers; a `G:` key is not derived again. Invented data only (C-005).
 */
@DisplayName("UC-013: Connect Budgets and Bank Accounts, the identifier key")
class UC013IdentifierKeyTest {
    private val number = "US44 1000 2000 4410"
    private val saverNumber = "US44 1000 2000 7731"
    private val oct14: LocalDate = LocalDate.of(2026, 10, 14)

    private suspend fun TestSlice.ready() {
        enterCredentials()
        val read = connect.readBudgets() as BudgetsRead.Listed
        connect.chooseBudgets(read.budgets, setOf("budget-household", "budget-summer", "budget-care"))
    }

    private fun fingerprintOf(number: String) = BankAccountFingerprint.of(ExampleData.feedsProfile.sourceKey, "Kestrel Bank", BankAccountNumber(number))

    private fun delivered(reference: String, name: String, number: String?, kind: String = "checking", vararg transactions: ProviderTransaction) = DeliveredBankAccount(
        providerReference = reference,
        bankReference = "Kestrel Bank",
        name = name,
        kind = kind,
        currency = USD,
        number = number?.let(::BankAccountNumber),
        result = BankAccountResult.Read(transactions.toList(), amount(100)),
    )

    private fun bought(reference: String) = ProviderTransaction.Interpretable(reference, oct14, amount(-20), USD, "Corner Grocer", null, true)

    /** Kestrel Feeds delivers Kestrel Checking (with its number), the Rewards card (without one) and Reserve Saver (with one). */
    private fun TestSlice.answerFeeds(vararg checkingTransactions: ProviderTransaction) {
        feeds.fetchAnswer = {
            FetchResponse(
                SourceOutcome.Completed,
                emptyList(),
                listOf(
                    delivered("acct-4410", "CHK", number, "checking", *checkingTransactions),
                    delivered("acct-1182", "Pinecrest Rewards Visa", null, "credit card"),
                    delivered("acct-7731", "Reserve Saver", saverNumber, "savings"),
                ),
            )
        }
    }

    /** A Fetch of Kestrel Feeds, after the Fetch Cooldown of the last one has ended. */
    private suspend fun TestSlice.fetchFeeds() {
        clock.advance(Duration.ofMinutes(61))
        assertInstanceOf(FetchStart.Ran::class.java, fetch.fetch(feedsKey, false))
    }

    private suspend fun TestSlice.budgetAccountId(name: String): Long = connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id

    private suspend fun TestSlice.offeredId(reference: String): Long = offeredStore.offered().single { it.providerReference == reference }.id

    /** Steps 10-13 with what is proposed: the Offered Bank Account [reference] added and mapped to [budgetAccount]. */
    private suspend fun TestSlice.add(reference: String, budgetAccount: String): StoredBankAccount {
        val proposal = (connect.propose(offeredId(reference), budgetAccountId(budgetAccount)) as PairOutcome.Proposed).proposal
        val added = connect.add(
            proposal.offeredBankAccountId, proposal.budgetAccountId, proposal.proposedName, proposal.proposedType,
            proposal.proposedBank?.let { BankChoice.Known(it.bankId) } ?: BankChoice.Named("Kestrel Bank"), null,
        )
        return connectionStore.bankAccounts().single { it.id == assertInstanceOf(PairOutcome.Added::class.java, added).bankAccountId }
    }

    /** A4: a Bank Account of the File Format, its balance from the Offered Bank Account [balanceFrom] or none. */
    private suspend fun TestSlice.addFileBankAccount(name: String, budgetAccount: String, balanceFrom: String?, currency: CurrencyCode = USD): StoredBankAccount {
        val added = connect.addFromTransactionFiles(
            plugins.fileFormats.single().id, BankAccountType.Savings, BankChoice.Named("Harbor Health Trust"), balanceFrom?.let { offeredId(it) },
            budgetAccountId(budgetAccount), name, null, currency,
        )
        return connectionStore.bankAccounts().single { it.id == assertInstanceOf(PairOutcome.Added::class.java, added).bankAccountId }
    }

    private fun r(key: IdentifierKey?, reference: String) =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(key, ExampleData.feedsProfile.sourceKey, reference))

    @Test
    @UseCase(id = "UC-013", scenario = "Main Success Scenario", businessRules = ["BR-003"], requirements = ["NFR-020"])
    @DisplayName("Step 13, S-B-100: a Bank Account added from a Data Provider gets the key N: and the fingerprint of its number, or, without a number, P: with the Source Key and the Data Provider's reference; its Import Identifiers are of version 2 with that key")
    fun aBankAccountOfADataProviderGetsItsKey() = runTest {
        val slice = TestSlice()
        slice.ready()
        slice.answerFeeds(bought("TX-1"))
        slice.fetchFeeds()

        val checking = slice.add("acct-4410", "Checking")
        val rewards = slice.add("acct-1182", "Rewards Card")

        assertEquals(IdentifierKey("N:${fingerprintOf(number)}"), checking.importIdentifierKey)
        assertEquals(IdentifierKey("P:13:example-feeds9:acct-1182"), rewards.importIdentifierKey)
        slice.fetchFeeds()
        val stored = slice.importStatusStore.bankTransactionsOf(checking.id).single()
        assertEquals(r(checking.importIdentifierKey, "TX-1"), stored.importIdentifier)
        assertTrue(stored.importIdentifier.startsWith("SLS2-"))
    }

    @Test
    @UseCase(id = "UC-013", scenario = "A4: Bank Account of a File Format", businessRules = ["BR-006"], requirements = ["NFR-020"])
    @DisplayName("A4, S-B-100 (the review of G-47): a Bank Account of a File Format with its balance from a Data Provider takes the key B: with that Data Provider's Source Key and the balance reference; without a balance, G: and its generated identifier; a key another Bank Account of the same File Format holds is replaced by its G: form")
    fun aBankAccountOfAFileFormatGetsItsKey() = runTest {
        val slice = TestSlice()
        slice.ready()
        slice.answerFeeds()
        slice.fetchFeeds()
        val checking = slice.add("acct-4410", "Checking")

        val withBalance = slice.addFileBankAccount("Harbor Saver", "Reserve Savings", balanceFrom = "acct-7731")
        val withoutBalance = slice.addFileBankAccount("Harbor Euro", "Savings", balanceFrom = null, currency = EUR)
        val balanceOfChecking = slice.addFileBankAccount("Harbor Health Savings", "Health Savings", balanceFrom = "acct-4410")
        val sharing = slice.addFileBankAccount("Harbor Second Saver", "Rewards Card", balanceFrom = "acct-7731")

        assertEquals(IdentifierKey("B:13:example-feeds9:acct-7731"), withBalance.importIdentifierKey)
        assertEquals(IdentifierKeys.generated(withoutBalance.generatedIdentifier), withoutBalance.importIdentifierKey)
        assertEquals(IdentifierKey("N:${fingerprintOf(number)}"), checking.importIdentifierKey)
        assertEquals(IdentifierKey("B:13:example-feeds9:acct-4410"), balanceOfChecking.importIdentifierKey, "a form of its own, beside the N: key of Kestrel Checking")
        assertEquals(IdentifierKeys.generated(sharing.generatedIdentifier), sharing.importIdentifierKey, "the key Harbor Saver of the same File Format holds is not given twice")
        val keys = slice.connectionStore.bankAccounts().map { it.importIdentifierKey }
        assertEquals(keys.size, keys.toSet().size, "no two Bank Accounts share a key")
    }

    @Test
    @UseCase(id = "UC-013", scenario = "Main Success Scenario", businessRules = ["BR-003"], requirements = ["NFR-020"])
    @DisplayName("S-B-100 (the review of G-47): a key is replaced by G: only when a Bank Account of the same Source holds it; the same text held by a Bank Account of another Data Provider changes nothing")
    fun aKeyHeldInAnotherSourceIsKept() = runTest {
        val slice = TestSlice()
        slice.ready()
        slice.answerFeeds()
        slice.fetchFeeds()
        val other = slice.connectionStore.bankAccounts().size + 9000L
        slice.connectionStore.bankAccountList += StoredBankAccount(
            other, "00000000-0000-4000-8000-000000009000", slice.connectionStore.bankNamed("Kestrel Bank").id, null,
            slice.plugins.dataProviders.single { it.plugin === slice.wren }.stored.id, null, null, "Wren Checking", USD, BankAccountType.Checking, null,
            "wren-4410", null, null, slice.clock.instant(), false, null, null, null, importIdentifierKey = IdentifierKey("N:${fingerprintOf(number)}"),
        )

        val checking = slice.add("acct-4410", "Checking")

        assertEquals(IdentifierKey("N:${fingerprintOf(number)}"), checking.importIdentifierKey)
    }

    @Test
    @UseCase(id = "UC-013", scenario = "Main Success Scenario", businessRules = ["BR-003"], requirements = ["NFR-020"])
    @DisplayName("S-B-100, FR-074: the same Bank Account added again from the same Source and number on a new installation, or after Start Over, which starts as one, gets the same key, and the same transaction the same Import Identifier, so that First Upload Matching finds the earlier Uploads by it (UC-003 BR-003)")
    fun theSameBankAccountAddedAgainGetsTheSameKey() = runTest {
        val first = TestSlice()
        val again = TestSlice().also { it.random.nextBytes(ByteArray(64)) }
        val stored = listOf(first, again).map { slice ->
            slice.ready()
            slice.answerFeeds(bought("TX-1"))
            slice.fetchFeeds()
            val checking = slice.add("acct-4410", "Checking")
            slice.fetchFeeds()
            checking to slice.importStatusStore.bankTransactionsOf(checking.id).single()
        }

        assertNotEquals(stored[0].first.generatedIdentifier, stored[1].first.generatedIdentifier, "two installations generate two identifiers")
        assertEquals(stored[0].first.importIdentifierKey, stored[1].first.importIdentifierKey)
        assertEquals(stored[0].second.importIdentifier, stored[1].second.importIdentifier)
    }

    @Test
    @UseCase(id = "UC-013", scenario = "A4: Bank Account of a File Format", businessRules = ["BR-006"], requirements = ["NFR-020"])
    @DisplayName("S-B-100, FR-074: a G: key cannot be derived again: a Bank Account of a File Format without a balance added again on a new installation gets another key and its transactions other Import Identifiers; its earlier Uploads are then Slussen's own Imports no Bank Transaction holds, and a resembling Bank Transaction is Needs Review (UC-003 BR-008, UC003ComparisonWithSentRecordsTest)")
    fun aGeneratedKeyIsNotDerivedAgain() = runTest {
        val first = TestSlice()
        val again = TestSlice().also { it.random.nextBytes(ByteArray(64)) }
        val stored = listOf(first, again).map { slice ->
            slice.ready()
            val hsa = slice.addFileBankAccount("Harbor Health Savings", "Health Savings", balanceFrom = null)
            slice.fileFormat.answer = {
                ConversionResult.Converted(
                    StandardImportFile(listOf(StandardImportTransaction("ref:2026-10-14:-20000", ReferenceKind.Derived, oct14, amount(-20), USD, "HARBOR PHARMACY", null, true))),
                )
            }
            assertInstanceOf(FileImportOutcome.Imported::class.java, slice.fileImport.import(hsa.id, "an invented file".toByteArray()))
            hsa to slice.importStatusStore.bankTransactionsOf(hsa.id).single()
        }

        assertNotEquals(stored[0].first.importIdentifierKey, stored[1].first.importIdentifierKey)
        assertTrue(stored.all { (account, _) -> account.importIdentifierKey == IdentifierKeys.generated(account.generatedIdentifier) })
        assertNotEquals(stored[0].second.importIdentifier, stored[1].second.importIdentifier)
    }
}
