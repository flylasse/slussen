package slussen.persistence

import androidx.sqlite.db.SupportSQLiteDatabase
import slussen.core.port.StoredPart
import java.util.concurrent.ConcurrentHashMap

/**
 * ADR-002 §8 step 4 (S-B-110): the parts of this process whose writes stopped because the running app found them
 * unreadable. A stopped database is switched to `PRAGMA query_only`, so that each write to it is refused as a failure to
 * store, an ordinary one the screens answer (NFR-023), and its reads go on; a database opened later in the process is
 * switched as it opens. Only `device.db` and `journal.db` stop this way; `slussen.db` ends the process at once.
 */
object StoppedParts {
    private val stopped: MutableSet<StoredPart> = ConcurrentHashMap.newKeySet()
    private val open = ConcurrentHashMap<StoredPart, () -> SupportSQLiteDatabase>()

    fun isStopped(part: StoredPart): Boolean = part in stopped

    /** Stops the writes of [part], at once on the database open in this process, if any. */
    fun stop(part: StoredPart) {
        stopped += part
        open[part]?.let { database -> refuseWrites { database() } }
    }

    /** How [part]'s open database is reached, from [KeepUnreadableFiles]: a stopped part is switched as it opens. */
    internal fun opened(part: StoredPart, database: () -> SupportSQLiteDatabase) {
        open[part] = database
    }

    /** Called as a database of [part] opens: one stopped before is switched at once. */
    internal fun onOpen(part: StoredPart, db: SupportSQLiteDatabase) {
        if (isStopped(part)) refuseWrites { db }
    }

    /** For tests only: a fresh process. */
    fun forgetForTests() {
        stopped.clear()
        open.clear()
    }

    private fun refuseWrites(database: () -> SupportSQLiteDatabase) {
        try {
            database().execSQL("PRAGMA query_only = 1")
        } catch (failure: Exception) {
            // A database that cannot even be switched holds unreadable data: its next write fails as unreadable again.
            Unit
        }
    }
}
