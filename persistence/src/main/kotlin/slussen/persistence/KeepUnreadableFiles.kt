package slussen.persistence

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import slussen.core.port.StoredPart
import java.io.File

/**
 * ADR-002 §8 step 4: the open helper of each database, whose `onCorruption` keeps the file and reports it as
 * [UnreadableStoredData] of that file, instead of SQLite's default, which deletes it. What reports it reaches the
 * process's handler of unreadable data, which records it and restarts the process; the next start sets the file aside
 * unchanged (§8 steps 3, 5).
 */
class KeepUnreadableFiles(private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory()) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val part = partOf(configuration.name)
        val helper = delegate.create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name)
                .callback(callbackOf(configuration.callback, part))
                .noBackupDirectory(configuration.useNoBackupDirectory)
                .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                .build(),
        )
        // S-B-110: a part found unreadable while running stops its writes on the database open now.
        StoppedParts.opened(part) { helper.writableDatabase }
        return helper
    }

    companion object {
        /** Room's own [inner] callback, with every call passed on but `onCorruption`, which keeps the file of [part]. */
        fun callbackOf(inner: SupportSQLiteOpenHelper.Callback, part: StoredPart): SupportSQLiteOpenHelper.Callback = KeepOnCorruption(inner, part)

        /** The part a database file holds; a name it does not know is `slussen.db`, the reading that holds every Upload back. */
        fun partOf(name: String?): StoredPart = when (name?.let { File(it).name }) {
            SlussenDatabases.DEVICE_FILE -> StoredPart.CredentialsConsentsAndOfferedBankAccounts
            SlussenDatabases.JOURNAL_FILE -> StoredPart.DecisionJournal
            else -> StoredPart.TransactionsDecisionsAndSettings
        }
    }

    private class KeepOnCorruption(private val inner: SupportSQLiteOpenHelper.Callback, private val part: StoredPart) :
        SupportSQLiteOpenHelper.Callback(inner.version) {
        override fun onConfigure(db: SupportSQLiteDatabase) = inner.onConfigure(db)

        override fun onCreate(db: SupportSQLiteDatabase) = inner.onCreate(db)

        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = inner.onUpgrade(db, oldVersion, newVersion)

        override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = inner.onDowngrade(db, oldVersion, newVersion)

        override fun onOpen(db: SupportSQLiteDatabase) {
            inner.onOpen(db)
            StoppedParts.onOpen(part, db)
        }

        // UC-008 BR-012: a database SQLite reports corrupt is kept unchanged, never deleted, and named at the next start.
        override fun onCorruption(db: SupportSQLiteDatabase) {
            throw UnreadableStoredData(part)
        }
    }
}
