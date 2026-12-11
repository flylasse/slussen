package slussen.core.consent

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.connection.BudgetsRead
import slussen.core.connection.PairOutcome
import slussen.core.identity.BankAccountFingerprint
import slussen.core.identity.IdentifierKey
import slussen.core.mapping.IdentifyOutcome
import slussen.core.port.ServiceKey
import slussen.core.port.StoredBankAccount
import slussen.pluginapi.provider.BankAccountResult
import slussen.pluginapi.provider.ConsentCompletion
import slussen.pluginapi.provider.ConsentSession
import slussen.pluginapi.provider.ConsentStart
import slussen.pluginapi.provider.DeliveredBankAccount
import slussen.pluginapi.provider.NotReadCause
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.BankAccountNumber
import slussen.pluginapi.value.Secret
import slussen.testing.ExampleData
import slussen.testing.ScriptedBankConsent
import slussen.testing.TestSlice
import java.time.Instant

/**
 * Grant Bank Consent (UC-007) and the identifier key (S-B-100; ADR-008 §2a; the operator's condition of 2026-12-10): a
 * renewed Bank Consent whose Bank Accounts come back under other references, and the Bank Accounts identified again with
 * them (UC-009 A6), never change the key stored when each was added, whether it was derived from the number (`N:`) or
 * from the Data Provider's reference (`P:`). Through the core's entry functions on the fakes of `:testing`; invented data
 * only (C-005).
 */
@DisplayName("UC-007: Grant Bank Consent, the identifier key across a renewal")
class UC007IdentifierKeyKeptTest {
    private val slice = TestSlice()
    private val consent = slice.bankConsent
    private val consents = slice.bankConsents
    private val key get() = slice.openBankingKey

    private val bank = "Aurora Sparbank (FI)"
    private val expiry: Instant = Instant.parse("2027-04-13T12:00:00Z")
    private val householdNumber = "FI21 1234 5600 0007 85"

    @BeforeEach
    fun credentialsAccepted() = runTest {
        slice.credentials.enter(key, slice.input("setupKey" to ExampleData.SETUP_KEY))
        slice.credentials.enter(ServiceKey.budgetApp, slice.input("token" to ExampleData.BUDGET_APP_TOKEN))
        consent.startAnswer = { ConsentStart.Started("https://aurora.example/sca?ticket=PLANTED-CONSENT-ADDRESS-77d0", Secret("PLANTED-HANDLE-0b1e")) }
        consent.completeAnswer = { _, _ -> completed("lasting-household", "lasting-savings") }
    }

    private fun delivered(reference: String, name: String, number: String?) = DeliveredBankAccount(
        providerReference = reference,
        bankReference = bank,
        name = name,
        kind = "current",
        currency = ExampleData.EUR,
        number = number?.let(::BankAccountNumber),
        result = BankAccountResult.NotRead(NotReadCause.NotSelected),
    )

    /** The Bank's answer: Household Current with its number under [household], Rainy Day Savings without one under [savings]. */
    private fun completed(household: String, savings: String) = ConsentCompletion.Completed(
        expiry,
        listOf(delivered(household, "Household Current", householdNumber), delivered(savings, "Rainy Day Savings", null)),
        ConsentSession("PLANTED-SESSION-REFERENCE-5c2e"),
    )

    private suspend fun completeAtTheBank(): CompletionOutcome.Granted =
        consents.complete(ScriptedBankConsent.answer(ExampleData.CONSENT_RETURN_ADDRESS, "code=PLANTED-CODE-41aa&state=${consent.stateTexts().last()}")) as CompletionOutcome.Granted

    private suspend fun offeredId(reference: String): Long = slice.offeredStore.offered().single { it.providerReference == reference }.id

    private suspend fun budgetAccountId(name: String): Long = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == name }.id

    private suspend fun add(reference: String, budgetAccount: String): Long {
        val proposal = (slice.connect.propose(offeredId(reference), budgetAccountId(budgetAccount)) as PairOutcome.Proposed).proposal
        val added = slice.connect.add(
            proposal.offeredBankAccountId, proposal.budgetAccountId, proposal.proposedName, proposal.proposedType,
            proposal.proposedBank?.let { slussen.core.port.BankChoice.Known(it.bankId) } ?: slussen.core.port.BankChoice.Named(bank), null,
        )
        return assertInstanceOf(PairOutcome.Added::class.java, added).bankAccountId
    }

    private suspend fun stored(id: Long): StoredBankAccount = slice.connectionStore.bankAccounts().single { it.id == id }

    @Test
    @UseCase(id = "UC-007", scenario = "Main Success Scenario", businessRules = ["BR-003"])
    @DisplayName("BR-003, step 9 (S-B-100): after a renewed Bank Consent delivers both Bank Accounts under new references and the Operator identifies them again, each keeps the key it was added with, N: from its number and P: from its first reference")
    fun aRenewedBankConsentKeepsTheKeys() = runTest {
        consents.start(key, bank, browserAvailable = true)
        completeAtTheBank()
        val read = slice.connect.readBudgets() as BudgetsRead.Listed
        slice.connect.chooseBudgets(read.budgets, setOf("budget-summer"))
        val household = add("lasting-household", "Current")
        val savings = add("lasting-savings", "Savings")
        val numberKey = IdentifierKey("N:" + BankAccountFingerprint.of(ExampleData.openBankingProfile.sourceKey, bank, BankAccountNumber(householdNumber)))
        val referenceKey = IdentifierKey("P:20:example-open-banking15:lasting-savings")
        assertEquals(listOf(numberKey, referenceKey), listOf(stored(household).importIdentifierKey, stored(savings).importIdentifierKey))

        consent.completeAnswer = { _, _ -> completed("lasting-household-renewed", "lasting-savings-renewed") }
        consents.renew(key, slice.connectionStore.banks().single { it.name == bank }.id, true)
        completeAtTheBank()
        assertEquals(listOf(numberKey, referenceKey), listOf(stored(household).importIdentifierKey, stored(savings).importIdentifierKey), "the renewal itself")

        assertEquals(IdentifyOutcome.Identified, slice.mappings.identify(household, offeredId("lasting-household-renewed")))
        assertEquals(IdentifyOutcome.Identified, slice.mappings.identify(savings, offeredId("lasting-savings-renewed")))

        assertEquals(listOf("lasting-household-renewed", "lasting-savings-renewed"), listOf(stored(household).providerReference, stored(savings).providerReference))
        assertEquals(listOf(numberKey, referenceKey), listOf(stored(household).importIdentifierKey, stored(savings).importIdentifierKey))
    }
}
