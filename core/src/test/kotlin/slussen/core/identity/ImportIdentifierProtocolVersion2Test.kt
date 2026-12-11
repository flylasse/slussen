package slussen.core.identity

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.BankAccountNumber
import java.time.LocalDate

/**
 * The Import Identifier protocol of ADR-008, version 2 (§2a, S-B-100), against its committed test vectors
 * (`import-identifier-v2.vectors`, §3): every vector is recomputed byte for byte by the one function that computes every
 * Import Identifier (§4), the one from an account number through the fingerprint of §8 to the `N:` key included.
 */
@DisplayName("ADR-008: the Import Identifier protocol, version 2")
class ImportIdentifierProtocolVersion2Test {
    /** One line of the vectors file: the input and the Import Identifier it gives. */
    private data class Vector(val line: Int, val input: ImportIdentifierInput, val expected: String)

    /** One `N` line: the number, its canonical form and fingerprint, and the identifier its `N:` key gives. */
    private data class NumberVector(
        val line: Int,
        val sourceKey: String,
        val bankReference: String,
        val number: String,
        val canonical: String,
        val fingerprint: String,
        val transactionSourceKey: String,
        val stableReference: String,
        val expected: String,
    )

    private val lines: List<Pair<Int, List<String?>>> by lazy {
        val text = checkNotNull(javaClass.getResource("/import-identifier-v2.vectors")) { "import-identifier-v2.vectors is missing" }
            .readText(Charsets.UTF_8)
        text.lines().withIndex()
            .filter { (_, line) -> line.isNotBlank() && !line.startsWith("#") }
            .map { (index, line) -> index + 1 to line.split(" | ").map(::decoded) }
    }

    private val vectors: List<Vector> by lazy {
        lines.filter { (_, fields) -> fields.first() != "N" }.map { (line, fields) ->
            val input = when (fields.first()) {
                "R" -> ImportIdentifierInput.WithStableReference(IdentifierKey(fields[1]!!), fields[2]!!, fields[3]!!)
                "F" -> ImportIdentifierInput.WithoutStableReference(
                    identifierKey = IdentifierKey(fields[1]!!),
                    sourceKey = fields[2]!!,
                    bookedDate = LocalDate.parse(fields[3]),
                    amount = Amount(fields[4]!!.toLong()),
                    payee = fields[5],
                    memo = fields[6],
                    occurrenceNumber = fields[7]!!.toInt(),
                )
                "U" -> ImportIdentifierInput.ReUpload(fields[1]!!, fields[2]!!.toInt())
                else -> error("line $line: unknown kind ${fields.first()}")
            }
            Vector(line, input, fields.last()!!)
        }
    }

    private val numberVectors: List<NumberVector> by lazy {
        lines.filter { (_, fields) -> fields.first() == "N" }.map { (line, f) ->
            NumberVector(line, f[1]!!, f[2]!!, f[3]!!, f[4]!!, f[5]!!, f[6]!!, f[7]!!, f[8]!!)
        }
    }

    private fun decoded(field: String): String? = when (field) {
        "<absent>" -> null
        "<empty>" -> ""
        else -> field
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"], requirements = ["NFR-020"])
    @DisplayName("ADR-008 §3: every committed version 2 vector gives its Import Identifier, byte for byte")
    fun everyVectorGivesItsImportIdentifier() {
        assertEquals(7, vectors.size, "the seven vectors of ADR-008 §3 with a key given or a Re-upload, the B: one of the review of G-47 included")
        vectors.forEach { vector ->
            assertEquals(vector.expected, ImportIdentifierProtocol.importIdentifier(vector.input), "vector of line ${vector.line}")
        }
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"], requirements = ["NFR-020"])
    @DisplayName("ADR-008 §3, §8, §2a: from an account number through the fingerprint, in lower-case hexadecimal, to the N: key and its Import Identifier")
    fun fromAnAccountNumberToTheNKey() {
        assertEquals(1, numberVectors.size)
        numberVectors.forEach { vector ->
            val fingerprint = BankAccountFingerprint.of(vector.sourceKey, vector.bankReference, BankAccountNumber(vector.number))
            assertEquals(vector.fingerprint, fingerprint, "line ${vector.line}")
            assertEquals(fingerprint, BankAccountFingerprint.of(vector.sourceKey, vector.bankReference, BankAccountNumber(vector.canonical)), "the canonical number")
            assertEquals(fingerprint.lowercase(), fingerprint, "lower-case hexadecimal")
            val key = IdentifierKeys.keyOf(fingerprint, vector.sourceKey, "acct-ignored", null, null, "00000000-0000-4000-8000-000000000000")
            assertEquals(IdentifierKey("N:${vector.fingerprint}"), key)
            assertEquals(
                vector.expected,
                ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(key, vector.transactionSourceKey, vector.stableReference)),
            )
        }
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("ADR-008 §3: the canonical input of the first version 2 vector, the key after the kind")
    fun canonicalInputOfTheFirstVector() {
        val input = ImportIdentifierInput.WithStableReference(
            IdentifierKey("N:3f2a9c0e5b7d4168a2c4e6f8091b3d5f7a9c1e3b5d7f9a2c4e6081b3d5f7a9c1"), "example-provider", "TX-0001",
        )

        assertEquals(
            "25:slussen-import-identifier1:21:R66:N:3f2a9c0e5b7d4168a2c4e6f8091b3d5f7a9c1e3b5d7f9a2c4e6081b3d5f7a9c116:example-provider7:TX-0001",
            String(ImportIdentifierProtocol.canonicalInput(input), Charsets.UTF_8),
        )
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"], requirements = ["C-009"])
    @DisplayName("ADR-008 §2a: version 2 is SLS2- and 26 characters of lower-case base32, 31 characters in all; a Re-upload has the version of its Bank Transaction's own Import Identifier")
    fun formatOfVersion2() {
        vectors.forEach { vector ->
            val identifier = ImportIdentifierProtocol.importIdentifier(vector.input)
            assertTrue(identifier.matches(Regex("^SLS2-[a-z2-7]{26}$")), identifier)
            assertEquals(31, identifier.length)
            assertTrue(ImportIdentifierProtocol.hasSupportedFormat(identifier))
            assertEquals(2, ImportIdentifierProtocol.versionOf(identifier))
        }
        val version1 = ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(null, "example-provider", "TX-0001"))
        assertEquals("SLS1-rscv2q3lvs7nemqz2yqdgvjykw", version1)
        assertEquals(1, ImportIdentifierProtocol.versionOf(ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.ReUpload(version1, 1))))
        assertNull(ImportIdentifierProtocol.versionOf("YNAB:-42500:2026-10-14:1"))
        assertNull(ImportIdentifierProtocol.versionOf("SLS3-aaaaaaaaaaaaaaaaaaaaaaaaaa"))
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("ADR-008 §2a: two Bank Accounts of one Source give two Import Identifiers to identical transactions without a Stable Reference, and the same key always the same one")
    fun theKeyTellsTwoBankAccountsApart() {
        fun f(key: String?) = ImportIdentifierProtocol.importIdentifier(
            ImportIdentifierInput.WithoutStableReference(key?.let(::IdentifierKey), "example-format", LocalDate.of(2026, 3, 5), Amount(-12500), "Example Bakery", null, 1),
        )

        assertNotEquals(f("G:0f8c2b6e-9a41-4d3c-8e57-2b9d6a1c4f80"), f("G:7d1e4a90-3b62-4c58-9f0d-5e8a2b7c1d36"))
        assertEquals(f("G:0f8c2b6e-9a41-4d3c-8e57-2b9d6a1c4f80"), f("G:0f8c2b6e-9a41-4d3c-8e57-2b9d6a1c4f80"))
        assertEquals("SLS1-tgwy3vevvqlnyt5mg7miyv2fnt", f(null), "without a key: version 1, frozen")
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("ADR-008 §2a: the key's material, a fingerprint or a Data Provider's reference, is never shown by a key, an input or a Bank Account read as text")
    fun theKeyIsNeverShownAsText() {
        val key = IdentifierKey("P:16:example-provider13:ACC-EXAMPLE-7")
        val input = ImportIdentifierInput.WithStableReference(key, "example-provider", "TX-0001")

        listOf(key.toString(), input.toString()).forEach { text ->
            assertFalse("ACC-EXAMPLE-7" in text, text)
            assertFalse("P:16" in text, text)
        }
    }
}
