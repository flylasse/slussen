package slussen.core.identity

import slussen.pluginapi.value.Amount
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.time.LocalDate

/**
 * What an Import Identifier is derived from: one of the three kinds of ADR-008 §2. Kinds `R` and `F` carry the identifier
 * key of their Bank Account ([identifierKey], ADR-008 §2a): with one they give version 2, without one version 1, which
 * is frozen and kept for a Bank Account without a key. Kind `U` has the version of the Import Identifier it derives from.
 */
sealed interface ImportIdentifierInput {
    /** Kind `R`: a Bank Transaction with a Stable Reference, which is opaque (B-08). */
    data class WithStableReference(val identifierKey: IdentifierKey?, val sourceKey: String, val stableReference: String) : ImportIdentifierInput

    /** Kind `F`: a Bank Transaction without a Stable Reference, with its position among the identical ones. */
    data class WithoutStableReference(
        val identifierKey: IdentifierKey?,
        val sourceKey: String,
        val bookedDate: LocalDate,
        val amount: Amount,
        val payee: String?,
        val memo: String?,
        val occurrenceNumber: Int,
    ) : ImportIdentifierInput

    /** Kind `U`: a Re-upload, from the Bank Transaction's own Import Identifier and the occurrence (UC-004 BR-003). */
    data class ReUpload(val importIdentifier: String, val occurrence: Int) : ImportIdentifierInput
}

/**
 * The Import Identifier protocol of ADR-008: the one place that computes an Import Identifier of every version (§4,
 * Konsist K-15), its canonical input (§2, §2a), and the equality that decides which transactions without a Stable
 * Reference are identical (§2, §5). Version 1 and version 2 are frozen (§6): the committed test vectors
 * (`import-identifier-v1.vectors`, `import-identifier-v2.vectors`, §3) prove them.
 */
object ImportIdentifierProtocol {
    /** Slussen's marker, fixed for ever (ADR-008 §1). */
    private const val MARKER = "SLS"

    /** The frozen version for a Bank Account without an identifier key (ADR-008 §1, §2a). */
    private const val UNKEYED = "1"

    /** The version that carries the Bank Account's identifier key (ADR-008 §2a). */
    private const val KEYED = "2"

    /** The keyed version this build produces, as a number (ADR-008 §2a). */
    const val KEYED_VERSION = 2

    /** The domain of the canonical input (ADR-008 §2). */
    private const val DOMAIN = "slussen-import-identifier"

    /** RFC 4648 base32 in lower case (ADR-008 §1). */
    private const val BASE32 = "abcdefghijklmnopqrstuvwxyz234567"

    /** The 26 characters of 5 bits each, the first 130 bits of the digest (ADR-008 §1, §7). */
    private const val CHARACTERS = 26

    /** The version of [input]: of its key for kinds `R` and `F`, of the Import Identifier it derives from for kind `U`. */
    private fun versionOf(input: ImportIdentifierInput): String = when (input) {
        is ImportIdentifierInput.WithStableReference -> if (input.identifierKey == null) UNKEYED else KEYED
        is ImportIdentifierInput.WithoutStableReference -> if (input.identifierKey == null) UNKEYED else KEYED
        // ADR-008 §2a: a Re-upload has the version of its Bank Transaction's own Import Identifier.
        is ImportIdentifierInput.ReUpload -> if (input.importIdentifier.startsWith("$MARKER$KEYED-")) KEYED else UNKEYED
    }

    /**
     * The canonical input of ADR-008 §2 and §2a: `field("slussen-import-identifier") field(version) field(kind)`, for
     * kinds `R` and `F` of version 2 `field(identifier key)`, and the fields of the kind, each field the decimal number of
     * bytes of its UTF-8 form, a colon and those bytes.
     */
    fun canonicalInput(input: ImportIdentifierInput): ByteArray {
        val fields = when (input) {
            is ImportIdentifierInput.WithStableReference -> {
                require(isEncodable(input.stableReference)) { "A Stable Reference that is not well-formed Unicode has no Import Identifier (ADR-008 §2)." }
                listOf("R") + listOfNotNull(input.identifierKey?.text) + listOf(input.sourceKey, input.stableReference)
            }
            is ImportIdentifierInput.WithoutStableReference -> {
                require(input.occurrenceNumber >= 1) { "occurrence_number is 1 for the first (ADR-008 §5)." }
                listOf("F") + listOfNotNull(input.identifierKey?.text) + listOf(
                    input.sourceKey,
                    input.bookedDate.toString(),
                    input.amount.thousandths.toString(),
                    normalisedText(input.payee),
                    normalisedText(input.memo),
                    input.occurrenceNumber.toString(),
                )
            }
            is ImportIdentifierInput.ReUpload -> {
                require(input.occurrence >= 1) { "A Re-upload has the occurrence 1 or more (ADR-008 §2)." }
                listOf("U", input.importIdentifier, input.occurrence.toString())
            }
        }
        val out = ByteArrayOutputStream()
        (listOf(DOMAIN, versionOf(input)) + fields).forEach { text ->
            val bytes = text.toByteArray(Charsets.UTF_8)
            out.write("${bytes.size}:".toByteArray(Charsets.US_ASCII))
            out.write(bytes)
        }
        return out.toByteArray()
    }

    // UC-003 BR-002: Slussen derives the Import Identifier the same way every time, beginning with its marker.
    /**
     * The Import Identifier of [input]: `SLS`, its version and `-`, and the first 130 bits of the SHA-256 digest of its
     * canonical input in base32 (ADR-008 §1, §2a).
     */
    fun importIdentifier(input: ImportIdentifierInput): String =
        importIdentifier(input) { MessageDigest.getInstance("SHA-256").digest(it) }

    /**
     * The Import Identifier of [input] with [digest] in place of SHA-256. Production code uses the function above; a
     * test passes a test-only digest to force a collision (ADR-008 §5, §7).
     */
    fun importIdentifier(input: ImportIdentifierInput, digest: (ByteArray) -> ByteArray): String {
        val bytes = digest(canonicalInput(input))
        require(bytes.size * Byte.SIZE_BITS >= CHARACTERS * BITS_PER_CHARACTER) { "The digest is too short for 130 bits." }
        val text = StringBuilder("$MARKER${versionOf(input)}-")
        repeat(CHARACTERS) { index ->
            var value = 0
            repeat(BITS_PER_CHARACTER) { offset ->
                val bit = index * BITS_PER_CHARACTER + offset
                val set = (bytes[bit / Byte.SIZE_BITS].toInt() shr (Byte.SIZE_BITS - 1 - bit % Byte.SIZE_BITS)) and 1
                value = (value shl 1) or set
            }
            text.append(BASE32[value])
        }
        return text.toString()
    }

    // UC-003 BR-008: An Import whose Import Identifier begins with Slussen's marker is Slussen's own, whatever its form.
    /** Ownership (ADR-008 §1, S-14): whether [importIdentifier] begins with Slussen's marker; nothing else is checked. */
    fun isSlussens(importIdentifier: String): Boolean = importIdentifier.startsWith(MARKER)

    /**
     * Supported format (ADR-008 §1, B-10): whether an owned [importIdentifier] has the form of a protocol version this
     * build produces, `^SLS[1-9]-[a-z2-7]{26}$` for versions 1 and 2. Any other owned one is Slussen Unsupported Format.
     */
    fun hasSupportedFormat(importIdentifier: String): Boolean = SUPPORTED_FORMAT.matches(importIdentifier)

    /** The protocol version of [importIdentifier] when it has the form of one this build produces (1 or 2), else null. */
    fun versionOf(importIdentifier: String): Int? = SUPPORTED_FORMAT.matchEntire(importIdentifier)?.groupValues?.get(1)?.toInt()

    /**
     * A payee or memo as identity compares it (ADR-008 §2): in Unicode Normalization Form C, an absent one as empty;
     * nothing else changed, not case, not spaces.
     */
    fun normalisedText(text: String?): String = Normalizer.normalize(text.orEmpty(), Normalizer.Form.NFC)

    /**
     * Whether [stableReference] is well-formed Unicode, so that its UTF-8 bytes encode it losslessly (ADR-008 §2, B-08):
     * no unpaired surrogate.
     */
    fun isEncodable(stableReference: String): Boolean {
        var index = 0
        while (index < stableReference.length) {
            val char = stableReference[index]
            when {
                Character.isHighSurrogate(char) -> {
                    if (index + 1 >= stableReference.length || !Character.isLowSurrogate(stableReference[index + 1])) return false
                    index += 2
                }
                Character.isLowSurrogate(char) -> return false
                else -> index++
            }
        }
        return true
    }

    private const val BITS_PER_CHARACTER = 5

    /** The form of every version this build produces: versions 1 and 2 (ADR-008 §1, §2a, §6). */
    private val SUPPORTED_FORMAT = Regex("^$MARKER([$UNKEYED$KEYED])-[$BASE32]{$CHARACTERS}$")
}
