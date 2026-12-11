package slussen.core.identity

import slussen.core.port.StoredBankAccount

/**
 * The identifier key of a Bank Account (ADR-008 §2a, S-B-100): which form it takes when the Bank Account is added, the
 * replacement of a key another Bank Account already holds, the Bank Account without one (UC-008 BR-006), and the guard
 * that keeps every Bank Transaction of such a Bank Account out of an Upload Plan (ADR-007 §4).
 *
 * The key is computed only in the storage operation that adds a Bank Account (ADR-002 §3 O-15) and once by the Migration
 * to `slussen.db` version 7 (ADR-002 §7); no other code computes or writes one.
 */
object IdentifierKeys {
    /** The form of a key from the fingerprint of the Bank Account number (ADR-008 §2a, §8). */
    private const val NUMBER = "N:"

    /** The form of a key from the Data Provider's Source Key and reference (ADR-008 §2a). */
    private const val PROVIDER = "P:"

    /** The form of a key from a File Format's balance: its Data Provider's Source Key and reference (ADR-008 §2a). */
    private const val BALANCE = "B:"

    /** The form of a key from the generated identifier (ADR-008 §2a, §7). */
    private const val GENERATED = "G:"

    // UC-003 BR-002: The Import Identifier carries the Bank Account's identifier key: from the fingerprint of the number it is added with, else from the Data Provider's Source Key and reference, else, for a File Format's Bank Account, from its balance's Data Provider and reference, else from its generated identifier.
    /**
     * The key of a Bank Account at the moment it is added, the first form that applies (ADR-008 §2a, as amended after
     * the review of G-47): `N:` and [bankAccountFingerprint], the fingerprint of §8 of the Offered Bank Account a Data
     * Provider delivers it with; otherwise `P:`, `field(Source Key)` and `field(provider_reference)` in the encoding of
     * §2 when its Data Provider [sourceKey] identifies it with certainty by [providerReference]; otherwise, for a Bank
     * Account of a File Format with its balance from a Data Provider, `B:`, `field(Source Key of that Data Provider)` and
     * `field(balance_provider_reference)` from [balanceSourceKey] and [balanceProviderReference]; otherwise `G:` and
     * [generatedIdentifier]. O-15 and the Migration to `slussen.db` version 7 both call it, with what they hold.
     */
    fun keyOf(
        bankAccountFingerprint: String?,
        sourceKey: String?,
        providerReference: String?,
        balanceSourceKey: String?,
        balanceProviderReference: String?,
        generatedIdentifier: String,
    ): IdentifierKey = when {
        bankAccountFingerprint != null -> IdentifierKey(NUMBER + bankAccountFingerprint)
        sourceKey != null && providerReference != null -> IdentifierKey(PROVIDER + field(sourceKey) + field(providerReference))
        balanceSourceKey != null && balanceProviderReference != null -> IdentifierKey(BALANCE + field(balanceSourceKey) + field(balanceProviderReference))
        else -> generated(generatedIdentifier)
    }

    /** The last form, `G:` and the Bank Account's generated identifier, which is unique by its index (ADR-008 §2a, §7). */
    fun generated(generatedIdentifier: String): IdentifierKey = IdentifierKey(GENERATED + generatedIdentifier)

    // UC-003 BR-002: No two Bank Accounts of one Source share an identifier key: a key another Bank Account of the same Source already holds is replaced by the form of the generated identifier.
    /**
     * [candidate], or, when [held] says another Bank Account of the same Source (its Data Provider or its File Format)
     * already holds it, the `G:` form of [generatedIdentifier] (ADR-008 §2a); Bank Accounts of another Source never
     * count, so the key does not depend on them or on the order in which Bank Accounts were added. Called inside the storage transaction that writes the key, so that [held] sees what is stored then;
     * inline, so that [held] may read the storage there.
     */
    inline fun unique(candidate: IdentifierKey, generatedIdentifier: String, held: (IdentifierKey) -> Boolean): IdentifierKey =
        if (held(candidate)) generated(generatedIdentifier) else candidate

    // UC-008 BR-006: A Bank Account without an identifier key is blocked: nothing of it is uploaded, and Start Over gives it a key.
    /** Whether [bankAccount] has no identifier key: its Import Identifiers are of version 1 (ADR-008 §2a). */
    fun lacksKey(bankAccount: StoredBankAccount): Boolean = bankAccount.importIdentifierKey == null

    // UC-008 BR-006: No Bank Transaction is ever sent under a version-1 Import Identifier: a Bank Account without an identifier key yields no item of an Upload Plan.
    /**
     * The guard the preparation of an Upload Plan calls for every item it would plan (ADR-007 §4, ADR-008 §2a): true only
     * when [bankAccount] has an identifier key and [importIdentifier], the Bank Transaction's own or that of its
     * Re-upload, is of the keyed version 2. Never true for a Bank Account without a key or an identifier of version 1.
     */
    fun mayBePlanned(bankAccount: StoredBankAccount, importIdentifier: String): Boolean =
        !lacksKey(bankAccount) && ImportIdentifierProtocol.versionOf(importIdentifier) == ImportIdentifierProtocol.KEYED_VERSION

    /** A field in the encoding of ADR-008 §2: the decimal number of bytes of its UTF-8 form, a colon, and those bytes. */
    private fun field(text: String): String = "${text.toByteArray(Charsets.UTF_8).size}:$text"
}
