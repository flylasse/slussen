package slussen.app.platform.restart

import slussen.persistence.UnreadableStoredData

/**
 * ADR-002 §8 step 4: the one handler of the process for stored data found unreadable while Slussen runs. Every catch that
 * answers a failure to store lets [UnreadableStoredData] through (it is no `Exception`), so it reaches what no code
 * caught: [handler], which the application installs for every thread, and the Fetch Schedule's worker, whose library
 * catches what its work throws. [restart] records it for the next start ([record]: the start intent for `slussen.db`,
 * the name of `device.db` or `journal.db` otherwise), asks to be opened again only while the app is in the foreground,
 * and ends the process in every case: the app never goes on with that data.
 */
class UnreadableDataRestart(
    private val record: (UnreadableStoredData) -> Unit,
    private val inForeground: () -> Boolean,
    private val reopen: () -> Unit,
    private val exit: () -> Nothing,
) {
    /** The unreadable stored data that [failure] is or was caused by, or null. */
    fun foundIn(failure: Throwable): UnreadableStoredData? =
        generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_CAUSES).filterIsInstance<UnreadableStoredData>().firstOrNull()

    fun restart(found: UnreadableStoredData): Nothing {
        // UC-008 BR-012: what was found unreadable is recorded for the next start, which sets the file aside and names it.
        quietly { record(found) }
        // ADR-002 §8 step 4: opening itself again is tried only while the app is in the foreground, as at Start Over.
        quietly { if (inForeground()) reopen() }
        exit()
    }

    /** The handler of what no code caught: unreadable stored data restarts the process, anything else goes on to [previous]. */
    fun handler(previous: Thread.UncaughtExceptionHandler?): Thread.UncaughtExceptionHandler =
        Thread.UncaughtExceptionHandler { thread, failure ->
            val found = foundIn(failure)
            if (found != null) restart(found) else previous?.uncaughtException(thread, failure)
        }

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (failure: Exception) {
            Unit
        }
    }

    private companion object {
        /** How deep the causes of a failure are looked through; a chain that never ends is cut there. */
        const val MAX_CAUSES = 16
    }
}
