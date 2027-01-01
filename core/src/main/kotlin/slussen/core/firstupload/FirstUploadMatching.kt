package slussen.core.firstupload

import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.FirstUploadMatchingStore
import java.time.Instant

/**
 * How First Upload Matching is shown (UC-008 BR-009). It holds Uploads back and is not a failure, so it is always
 * information, never an error.
 */
enum class FirstUploadMatchingTone {
    /** Plain information: only First Upload Matchings of a new installation or of a longer read period are open. */
    Information,

    /** A caution: one of a restore from a device backup or of a start from the last good copy is open. */
    Caution,
}

/**
 * UC-008 A8, BR-009: Uploads wait for First Upload Matching. [causes] holds the cause of every open First Upload
 * Matching, each once, in the order they opened; each has its own reason line. [openedAt] is when the latest one opened.
 */
data class FirstUploadMatchingNotice(
    val causes: List<FirstUploadMatchingCause>,
    val tone: FirstUploadMatchingTone,
    val openedAt: Instant,
)

/**
 * First Upload Matching (UC-008 A8, BR-009; UC-006 BR-017), `:core` `firstupload` (ADR-001 §7): what the open ones show,
 * from their `cause` alone (ADR-002 §6), and whether Uploads wait for one. The start sequence of `:persistence` opens them
 * (ADR-002 §6, O-12); [StartFirstUploadMatching] compares and confirms them (A9).
 */
class FirstUploadMatching(private val store: FirstUploadMatchingStore) {
    /** A8: the notice of every open First Upload Matching, or null while none is open. */
    suspend fun notice(): FirstUploadMatchingNotice? = noticeOf(store)

    // UC-006 BR-017: While a First Upload Matching is open, Slussen prepares no Upload Plan; it closes only when a Comparison has run after it opened and the Operator has confirmed it.
    /**
     * The value the operation coordinator reads to refuse an Upload Plan before the confirmation (ADR-007 §3, phase
     * C5a): true while any First Upload Matching is open, compared or not. Throws when the stored data cannot be read,
     * which a caller takes as "wait" too.
     */
    suspend fun uploadsWait(): Boolean = store.openChecks().isNotEmpty()

    internal companion object {
        /** A8: the notice of every open First Upload Matching of [store], or null while none is open. */
        suspend fun noticeOf(store: FirstUploadMatchingStore): FirstUploadMatchingNotice? {
            val open = store.openChecks()
            if (open.isEmpty()) return null
            return FirstUploadMatchingNotice(
                // UC-008 BR-009: While more than one First Upload Matching is open, the reason line of each cause is shown once.
                causes = open.map { it.cause }.distinct(),
                tone = toneOf(open.map { it.cause }),
                openedAt = open.maxOf { it.openedAt },
            )
        }

        // UC-008 BR-009: Plain information after a new installation or a longer read period; a caution after a restore or a start from the last good copy, also beside another cause; never an error.
        private fun toneOf(causes: List<FirstUploadMatchingCause>): FirstUploadMatchingTone =
            if (causes.any { it == FirstUploadMatchingCause.RestoredBackup || it == FirstUploadMatchingCause.LastGoodCopy }) {
                FirstUploadMatchingTone.Caution
            } else {
                FirstUploadMatchingTone.Information
            }
    }
}
