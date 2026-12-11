package slussen.core.identity

import slussen.core.port.StoredBankAccount

/**
 * The identifier key of a Bank Account (ADR-008 §2a, S-B-100). The key and its column `bank_account.import_identifier_key`
 * come with the next phase (`slussen.db` version 7); until then every Bank Account is taken to have one. This is the one
 * function that phase replaces.
 */
object IdentifierKeys {
    // UC-008 BR-006: A Bank Account without an identifier key is blocked: nothing of it is uploaded, and Start Over gives it a key.
    /** Whether [bankAccount] has no identifier key. False for every Bank Account until the key is stored (the next phase). */
    @Suppress("UNUSED_PARAMETER")
    fun lacksKey(bankAccount: StoredBankAccount): Boolean = false
}
