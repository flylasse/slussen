package slussen.core.identity

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.BankAccountType
import slussen.core.port.StoredBankAccount
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.CurrencyCode
import java.time.Instant

/**
 * The identifier key of a Bank Account (ADR-008 §2a, S-B-100): its three forms in their order, the replacement of a key
 * another Bank Account holds, the Bank Account without one (UC-008 BR-006), and the guard that no Bank Transaction is
 * ever planned for an Upload under a version-1 Import Identifier (ADR-007 §4), which the Upload Plan must call.
 */
@DisplayName("ADR-008 §2a: the identifier key of a Bank Account")
class IdentifierKeysTest {
    private val generated = "0f8c2b6e-9a41-4d3c-8e57-2b9d6a1c4f80"
    private val fingerprint = "29d5a3b7f6d00fc97d723b5f01a88085c179c9a3ef2d27e37486253ccbc081fb"

    private fun bankAccount(key: IdentifierKey?) = StoredBankAccount(
        id = 1, generatedIdentifier = generated, bankId = 1, providerBankId = null, dataProviderId = 1, fileFormatId = null,
        balanceDataProviderId = null, name = "Kestrel Checking", currency = CurrencyCode("USD"), type = BankAccountType.Checking, startDate = null,
        providerReference = "acct-4410", bankAccountFingerprint = null, balanceProviderReference = null, identifiedAt = Instant.parse("2026-10-01T08:00:00Z"),
        retired = false, fundedByBudgetAccountId = null, transferPartnerBudgetAccountId = null, mapping = null, importIdentifierKey = key,
    )

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("ADR-008 §2a: the key is N: and the fingerprint when there is one, else P: with the Source Key and the Data Provider's reference in the encoding of §2, else B: with a File Format's balance Data Provider's Source Key and reference (the review of G-47), else G: and the generated identifier")
    fun theFourFormsInTheirOrder() {
        assertEquals(IdentifierKey("N:$fingerprint"), IdentifierKeys.keyOf(fingerprint, "example-provider", "ACC-EXAMPLE-7", null, null, generated))
        assertEquals(IdentifierKey("P:16:example-provider13:ACC-EXAMPLE-7"), IdentifierKeys.keyOf(null, "example-provider", "ACC-EXAMPLE-7", null, null, generated))
        assertEquals(IdentifierKey("P:16:example-provider10:konto-\u00e5\u00e4"), IdentifierKeys.keyOf(null, "example-provider", "konto-\u00e5\u00e4", null, null, generated), "lengths in UTF-8 bytes")
        assertEquals(IdentifierKey("B:16:example-provider13:ACC-BALANCE-3"), IdentifierKeys.keyOf(null, null, null, "example-provider", "ACC-BALANCE-3", generated), "a File Format's balance from a Data Provider")
        assertEquals(IdentifierKey("G:$generated"), IdentifierKeys.keyOf(null, null, null, null, null, generated))
        assertEquals(IdentifierKey("G:$generated"), IdentifierKeys.keyOf(null, "example-provider", null, null, null, generated), "a Data Provider that does not identify it with certainty")
        assertEquals(IdentifierKey("G:$generated"), IdentifierKeys.keyOf(null, null, null, "example-provider", null, generated), "a balance without a reference")
        assertEquals(IdentifierKeys.generated(generated), IdentifierKeys.keyOf(null, null, null, null, null, generated))
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("ADR-008 §2a: a key another Bank Account already holds is replaced by the G: form, so that no two Bank Accounts share one")
    fun aKeyAlreadyHeldIsReplaced() {
        val held = setOf(IdentifierKey("N:$fingerprint"))

        assertEquals(IdentifierKey("G:$generated"), IdentifierKeys.unique(IdentifierKey("N:$fingerprint"), generated) { it in held })
        assertEquals(IdentifierKey("P:16:example-provider13:ACC-EXAMPLE-7"), IdentifierKeys.unique(IdentifierKey("P:16:example-provider13:ACC-EXAMPLE-7"), generated) { it in held })
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("BR-006 (S-B-100): a Bank Account lacks a key exactly when none is stored")
    fun lacksKey() {
        assertTrue(IdentifierKeys.lacksKey(bankAccount(null)))
        assertFalse(IdentifierKeys.lacksKey(bankAccount(IdentifierKey("G:$generated"))))
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-006"])
    @DisplayName("BR-006 (S-B-100, ADR-007 §4): the guard of the Upload Plan: a Bank Transaction may be planned only for a Bank Account with a key and under an Import Identifier of version 2; never under one of version 1")
    fun noBankTransactionIsPlannedUnderVersion1() {
        val keyed = bankAccount(IdentifierKey("G:$generated"))
        val version2 = ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(keyed.importIdentifierKey, "example-feeds", "TX-1"))
        val version1 = ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(null, "example-feeds", "TX-1"))

        assertTrue(IdentifierKeys.mayBePlanned(keyed, version2))
        assertTrue(IdentifierKeys.mayBePlanned(keyed, ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.ReUpload(version2, 1))))
        assertFalse(IdentifierKeys.mayBePlanned(keyed, version1))
        assertFalse(IdentifierKeys.mayBePlanned(keyed, ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.ReUpload(version1, 1))))
        assertFalse(IdentifierKeys.mayBePlanned(bankAccount(null), version1))
        assertFalse(IdentifierKeys.mayBePlanned(bankAccount(null), version2))
        assertFalse(IdentifierKeys.mayBePlanned(keyed, "YNAB:-42500:2026-10-14:1"))
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("ADR-008 §2a (the review of G-47): the key's material, planted in the key, the fingerprint, the Data Provider's reference and the balance reference, never appears in a Bank Account, a new one or the Migration's record of one read as text")
    fun theKeyIsNotInTheBankAccountAsText() {
        val material = "ACC-EXAMPLE-7"
        val fingerprintMaterial = "fp-PLANTED-6c1d"
        val stored = bankAccount(IdentifierKey("P:16:example-provider13:$material"))
            .copy(providerReference = material, bankAccountFingerprint = fingerprintMaterial, balanceProviderReference = material)
        val new = slussen.core.port.NewBankAccount(
            generatedIdentifier = generated, bank = slussen.core.port.BankChoice.Named("Kestrel Bank"), providerBankId = null, dataProviderId = 1, fileFormatId = null,
            balanceDataProviderId = null, balanceProviderReference = material, name = "Kestrel Checking", currency = CurrencyCode("USD"), type = BankAccountType.Checking,
            providerReference = material, bankAccountFingerprint = fingerprintMaterial, identifiedAt = Instant.parse("2026-10-01T08:00:00Z"), startDate = null,
            budgetAccountId = 1, importIdentifierKey = IdentifierKey("N:$fingerprintMaterial"),
        )
        val record = VersionTwoRewrite.BankAccountRecord(1, generated, fingerprintMaterial, "example-provider", material, "example-provider", "example-provider", material)

        listOf(stored.toString(), new.toString(), record.toString()).forEach { text ->
            assertFalse(material in text, text)
            assertFalse(fingerprintMaterial in text, text)
            assertFalse("P:16" in text, text)
        }
    }
}
