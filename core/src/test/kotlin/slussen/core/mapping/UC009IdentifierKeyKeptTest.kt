package slussen.core.mapping

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.connection.BudgetsRead
import slussen.core.connection.PairOutcome
import slussen.core.fetch.FetchStart
import slussen.core.identity.BankAccountFingerprint
import slussen.core.identity.IdentifierKey
import slussen.core.identity.ImportIdentifierInput
import slussen.core.identity.ImportIdentifierProtocol
import slussen.core.port.BankAccountType
import slussen.core.port.BankChoice
import slussen.core.port.StoredBankAccount
import slussen.pluginapi.provider.BankAccountResult
import slussen.pluginapi.provider.DeliveredBankAccount
import slussen.pluginapi.provider.FetchResponse
import slussen.pluginapi.provider.ProviderTransaction
import slussen.pluginapi.provider.SourceOutcome
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.BankAccountNumber
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import slussen.testing.ExampleData.amount
import slussen.testing.TestSlice
import java.time.Duration
import java.time.LocalDate

/**
 * Manage Account Mappings (UC-009) and the identifier key (S-B-100; ADR-008 §2a; the operator's condition of 2026-12-10):
 * the key stored when the Bank Account was added is never written again, by any change of UC-009: identifying it again
 * with another reference and number (A6, A7), a move, a removal and a new Account Mapping (A8, A11), retiring and
 * restoring it (A4, A5), its name, Start Date, type and Bank, Funded By or Transfer Partner (A9, A12-A14). One test per
 * path, through the core's entry functions on the fakes of `:testing`; the Room storage of the same paths is tested on a
 * device in `UC009IdentifierKeyKeptPersistenceIT`, and no production code but O-15 and the Migration writes the column
 * (`IdentifierKeyWritesTest`). Invented data only (C-005).
 */
@DisplayName("UC-009: Manage Account Mappings, the identifier key is never written again")
class UC009IdentifierKeyKeptTest {
    private val slice = TestSlice()
    private val number = "US44 1000 2000 4410"
    private val oct14: LocalDate = LocalDate.of(2026, 10, 14)

    private fun delivered(reference: String, name: String, number: String?, kind: String, vararg transactions: ProviderTransaction) = DeliveredBankAccount(
        providerReference = reference,
        bankReference = "Kestrel Bank",
        name = name,
        kind = kind,
        currency = USD,
        number = number?.let(::BankAccountNumber),
        result = BankAccountResult.Read(transactions.toList(), amount(100)),
    )

    private fun bought(reference: String) = ProviderTransaction.Interpretable(reference, oct14, amount(-20), USD, "Corner Grocer", null, true)

    private fun answer(vararg accounts: DeliveredBankAccount) {
        slice.feeds.fetchAnswer = { FetchResponse(SourceOutcome.Completed, emptyList(), accounts.toList()) }
    }

    private suspend fun fetchFeeds() {
        slice.clock.advance(Duration.ofMinutes(61))
        assertInstanceOf(FetchStart.Ran::class.java, slice.fetch.fetch(slice.feedsKey, false))
    }

    private suspend fun budgetAccountId(name: String): Long = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id

    private suspend fun offeredId(reference: String): Long = slice.offeredStore.offered().single { it.providerReference == reference }.id

    private suspend fun add(reference: String, budgetAccount: String): Long {
        val proposal = (slice.connect.propose(offeredId(reference), budgetAccountId(budgetAccount)) as PairOutcome.Proposed).proposal
        val added = slice.connect.add(
            proposal.offeredBankAccountId, proposal.budgetAccountId, proposal.proposedName, proposal.proposedType,
            proposal.proposedBank?.let { BankChoice.Known(it.bankId) } ?: BankChoice.Named("Kestrel Bank"), null,
        )
        return assertInstanceOf(PairOutcome.Added::class.java, added).bankAccountId
    }

    private suspend fun stored(id: Long): StoredBankAccount = slice.connectionStore.bankAccounts().single { it.id == id }

    /** Kestrel Checking (with its number) and the Rewards card added through O-15, TX-1 fetched for Kestrel Checking. */
    private suspend fun added(): Pair<Long, IdentifierKey> {
        slice.enterCredentials()
        val read = slice.connect.readBudgets() as BudgetsRead.Listed
        slice.connect.chooseBudgets(read.budgets, setOf("budget-household", "budget-summer", "budget-care"))
        answer(delivered("acct-4410", "CHK", number, "checking", bought("TX-1")), delivered("acct-1182", "Pinecrest Rewards Visa", null, "credit card"))
        fetchFeeds()
        val checking = add("acct-4410", "Checking")
        add("acct-1182", "Rewards Card")
        fetchFeeds()
        val key = checkNotNull(stored(checking).importIdentifierKey)
        assertEquals(
            IdentifierKey("N:" + BankAccountFingerprint.of(ExampleData.feedsProfile.sourceKey, "Kestrel Bank", BankAccountNumber(number))),
            key,
        )
        return checking to key
    }

    private fun r(key: IdentifierKey, reference: String) =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(key, ExampleData.feedsProfile.sourceKey, reference))

    @Test
    @UseCase(id = "UC-009", scenario = "A6: Identify a Bank Account Again", businessRules = ["BR-007"], requirements = ["NFR-020"])
    @DisplayName("A6, BR-007 (S-B-100): identified again with another reference and another number, as after a bank reconnect, the Bank Account keeps its key, so a transaction fetched afterwards gets the Import Identifier it would have got before, and the one fetched before is not taken in a second time")
    fun identifyingAgainKeepsTheKey() = runTest {
        val (checking, key) = added()
        answer(delivered("acct-4410-new", "CHK", "US44 9999 0000 4410", "checking", bought("TX-1"), bought("TX-2")))
        fetchFeeds()

        assertEquals(IdentifyOutcome.Identified, slice.mappings.identify(checking, offeredId("acct-4410-new")))
        fetchFeeds()

        val after = stored(checking)
        assertEquals("acct-4410-new", after.providerReference)
        assertNotEquals(key.text.removePrefix("N:"), after.bankAccountFingerprint)
        assertEquals(key, after.importIdentifierKey)
        assertEquals(listOf(r(key, "TX-1"), r(key, "TX-2")), slice.importStatusStore.bankTransactionsOf(checking).map { it.importIdentifier })
    }

    @Test
    @UseCase(id = "UC-009", scenario = "A8: Move an Account Mapping or Map a Bank Account Again", businessRules = ["BR-003"])
    @DisplayName("A8, A11 (S-B-100): a move, a removal and a new Account Mapping leave the key as it was stored")
    fun movingAndRemovingKeepTheKey() = runTest {
        val (checking, key) = added()

        assertInstanceOf(MoveOutcome.Stored::class.java, slice.mappings.move(checking, budgetAccountId("Reserve Savings")))
        assertEquals(key, stored(checking).importIdentifierKey)
        assertInstanceOf(MoveOutcome.Stored::class.java, slice.mappings.remove(checking))
        assertEquals(null, stored(checking).mapping)
        assertEquals(key, stored(checking).importIdentifierKey)
        assertInstanceOf(MoveOutcome.Stored::class.java, slice.mappings.move(checking, budgetAccountId("Checking")))
        assertEquals(key, stored(checking).importIdentifierKey)
    }

    @Test
    @UseCase(id = "UC-009", scenario = "A4: Retire a Bank Account", businessRules = ["BR-005"])
    @DisplayName("A4, A5 (S-B-100): retiring and restoring leave the key as it was stored")
    fun retiringAndRestoringKeepTheKey() = runTest {
        val (checking, key) = added()

        assertInstanceOf(MappingChangeOutcome.Stored::class.java, slice.mappings.retire(checking))
        assertTrue(stored(checking).retired)
        assertEquals(key, stored(checking).importIdentifierKey)
        assertInstanceOf(MappingChangeOutcome.Stored::class.java, slice.mappings.restore(checking))
        assertEquals(key, stored(checking).importIdentifierKey)
    }

    @Test
    @UseCase(id = "UC-009", scenario = "A14: Change the Bank Account Type or the Bank", businessRules = ["BR-008", "BR-011", "BR-012"])
    @DisplayName("A9, A12-A14 (S-B-100): a new name, Start Date, Transfer Partner, Bank Account type and Bank leave the key as it was stored")
    fun everyOtherChangeKeepsTheKey() = runTest {
        val (checking, key) = added()

        assertInstanceOf(MappingChangeOutcome.Stored::class.java, slice.mappings.rename(checking, "Everyday Checking"))
        assertInstanceOf(MappingChangeOutcome.Stored::class.java, slice.mappings.setStartDate(checking, LocalDate.of(2026, 9, 1)))
        assertInstanceOf(MappingChangeOutcome.Stored::class.java, slice.mappings.setOtherSide(checking, budgetAccountId("Rewards Card")))
        assertEquals(
            TypeAndBankOutcome.Stored,
            slice.mappings.changeTypeAndBank(checking, BankAccountType.Savings, BankChoice.Named("Kestrel Savings Bank"), clearingConfirmed = true),
        )

        val after = stored(checking)
        assertEquals(listOf("Everyday Checking", BankAccountType.Savings), listOf(after.name, after.type))
        assertEquals(key, after.importIdentifierKey)
    }
}
