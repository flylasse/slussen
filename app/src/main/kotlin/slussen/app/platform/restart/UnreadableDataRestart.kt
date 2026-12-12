package slussen.app.platform.restart

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import slussen.core.port.StoredPart
import slussen.persistence.UnreadableStoredData
import slussen.persistence.start.AfterRecord
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ADR-002 §8 step 4: the one handler of the process for stored data found unreadable while Slussen runs. Every catch that
 * answers a failure to store lets [UnreadableStoredData] through (it is no `Exception`), so it reaches what no code
 * caught: [handler], which [install] sets for every thread, and the Fetch Schedule's worker, whose library catches what
 * its work throws ([watching]). [handle] records it for the next start ([record]) and ends the process as the record
 * says: for `slussen.db` at once, opened again only while the app is in the foreground and only when the record succeeded
 * and was the first since a normal start (S-B-109); for `device.db` or `journal.db`, whose writes the record stopped,
 * once no Upload is being written ([whenNoUploadIsWritten], S-B-110). The app never goes on with that data.
 */
class UnreadableDataRestart(
    private val record: (UnreadableStoredData) -> AfterRecord,
    private val inForeground: () -> Boolean,
    private val reopen: () -> Unit,
    private val exit: () -> Nothing,
    /** Runs its block once no Upload is being written, holding the coordinator's lane so that none starts (S-B-110). */
    private val whenNoUploadIsWritten: suspend (suspend () -> Unit) -> Unit,
    /** Where the wait for the end of an Upload runs, off the thread that found the data. */
    private val waiting: CoroutineScope,
) {
    private val endScheduled = AtomicBoolean(false)

    /** The unreadable stored data that [failure] is or was caused by, or null. */
    fun foundIn(failure: Throwable): UnreadableStoredData? =
        generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_CAUSES).filterIsInstance<UnreadableStoredData>().firstOrNull()

    /** Records [found] and ends the process as [record] says; returns only for `device.db` or `journal.db`, whose end waits. */
    fun handle(found: UnreadableStoredData) {
        // UC-008 BR-012: what was found unreadable is recorded for the next start, which sets the file aside and names it.
        val after = try {
            record(found)
        } catch (failure: Exception) {
            // S-B-109: what could not be recorded is never answered by opening the app again, which would only find it again.
            if (found.part == StoredPart.TransactionsDecisionsAndSettings) AfterRecord.EndOnly else AfterRecord.EndWhenNoUploadIsWritten
        }
        when (after) {
            AfterRecord.EndAndReopen -> {
                // ADR-002 §8 step 4: opening itself again is tried only while the app is in the foreground, as at Start Over.
                quietly { if (inForeground()) reopen() }
                exit()
            }
            AfterRecord.EndOnly -> exit()
            AfterRecord.EndWhenNoUploadIsWritten -> endWhenNoUploadIsWritten()
        }
    }

    /** S-B-110: the process ends once no Upload is being written; one wait however often the part is found again. */
    private fun endWhenNoUploadIsWritten() {
        if (!endScheduled.compareAndSet(false, true)) return
        waiting.launch {
            var ending = false
            try {
                whenNoUploadIsWritten {
                    ending = true
                    exit()
                }
            } catch (failure: Exception) {
                // A wait that fails ends the process as well; an end already under way is not repeated.
                if (ending) throw failure
            }
            exit()
        }
    }

    /** The handler of what no code caught: unreadable stored data is handled, anything else goes on to [previous]. */
    fun handler(previous: Thread.UncaughtExceptionHandler?): Thread.UncaughtExceptionHandler =
        Thread.UncaughtExceptionHandler { thread, failure ->
            val found = foundIn(failure)
            if (found != null) handle(found) else previous?.uncaughtException(thread, failure)
        }

    /** Sets [handler] for every thread of the process, in front of the handler set before. */
    fun install() {
        Thread.setDefaultUncaughtExceptionHandler(handler(Thread.getDefaultUncaughtExceptionHandler()))
    }

    /** Runs [work] whose failures a library catches (the Fetch Schedule's worker): unreadable stored data is handed over first. */
    suspend fun <T> watching(work: suspend () -> T): T =
        try {
            work()
        } catch (failure: Throwable) {
            foundIn(failure)?.let(::handle)
            throw failure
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
