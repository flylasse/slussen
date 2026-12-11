package slussen.persistence

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File

/**
 * ADR-002 §8 step 4: the open helper of each database, whose `onCorruption` keeps the file and reports it as
 * [UnreadableStoredData] of that file, instead of SQLite's default, which deletes it. What reports it reaches the
 * process's handler of unreadable data, which records it and restarts the process; the next start sets the file aside
 * unchanged (§8 steps 3, 5).
 */
class KeepUnreadableFiles(private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory()) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        delegate.create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name)
                .callback(callbackOf(configuration.callback))
                .noBackupDirectory(configuration.useNoBackupDirectory)
                .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                .build(),
        )

    companion object {
        /** Room's own [inner] callback, with every call passed on but `onCorruption`, which keeps the file. */
        fun callbackOf(inner: SupportSQLiteOpenHelper.Callback): SupportSQLiteOpenHelper.Callback = KeepOnCorruption(inner)
    }

    private class KeepOnCorruption(private val inner: SupportSQLiteOpenHelper.Callback) : SupportSQLiteOpenHelper.Callback(inner.version) {
        override fun onConfigure(db: SupportSQLiteDatabase) = inner.onConfigure(db)

        override fun onCreate(db: SupportSQLiteDatabase) = inner.onCreate(db)

        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = inner.onUpgrade(db, oldVersion, newVersion)

        override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = inner.onDowngrade(db, oldVersion, newVersion)

        override fun onOpen(db: SupportSQLiteDatabase) = inner.onOpen(db)

        // UC-008 BR-012: a database SQLite reports corrupt is kept unchanged, never deleted, and named at the next start.
        override fun onCorruption(db: SupportSQLiteDatabase) {
            throw UnreadableStoredData(File(db.path ?: SlussenDatabases.MAIN_FILE).name)
        }
    }
}
