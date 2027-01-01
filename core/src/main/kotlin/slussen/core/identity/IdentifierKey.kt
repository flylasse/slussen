package slussen.core.identity

/**
 * The identifier key of a Bank Account, `BANK_ACCOUNT.import_identifier_key` (ADR-008 §2a, S-B-100): `N:` and the
 * fingerprint of its number, `P:` and its Data Provider's Source Key and reference, or `G:` and its generated identifier,
 * set once when the Bank Account is added and never changed. Its material is sensitive (a fingerprint of a Bank Account
 * number, a Data Provider's reference): it enters only the digest of an Import Identifier (ADR-008 §2a) and storage, and
 * [toString] never shows it, so no log line, Decision Journal entry or screen that prints a value holding it reveals it
 * (NFR-007, NFR-012). Two keys are equal when their texts are.
 */
class IdentifierKey(
    /** The stored text; read only by the Import Identifier protocol and by the storage that keeps it. */
    val text: String,
) {
    init {
        require(text.isNotEmpty()) { "An identifier key is never empty (ADR-008 §2a)." }
    }

    override fun equals(other: Any?): Boolean = other is IdentifierKey && other.text == text

    override fun hashCode(): Int = text.hashCode()

    override fun toString(): String = "IdentifierKey(hidden)"
}
