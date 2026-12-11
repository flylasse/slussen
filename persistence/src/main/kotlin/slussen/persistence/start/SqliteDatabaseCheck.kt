package slussen.persistence.start

import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.io.File

/**
 * The check of ADR-002 §8 step 1 on the platform's SQLite: open the file (which rolls back a leftover rollback journal),
 * `PRAGMA quick_check`, `PRAGMA foreign_key_check`, a logical check that every `Values:` column holds only its allowed
 * texts, and that no row meets one of the [unreadableRows], the other conditions on which a converter or a mapper throws
 * `UnreadableStoredData` while the app runs (S-B-109). SQLite's default corruption handling, which deletes the file, is
 * replaced by one that keeps it.
 */
class SqliteDatabaseCheck(
    private val valueColumns: List<ValueColumn>,
    private val unreadableRows: List<UnreadableRows> = emptyList(),
) : DatabaseCheck {
    /** One `Values:` column of the entity model with its allowed texts. */
    data class ValueColumn(val table: String, val column: String, val allowed: List<String>)

    /** The rows of [table] that a converter or a mapper cannot read: those meeting the SQL condition [where]. */
    data class UnreadableRows(val table: String, val where: String)

    override fun isReadable(file: File): Boolean {
        val keepTheFile = DatabaseErrorHandler { }
        return try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE, keepTheFile).use { db ->
                quickCheck(db) && noForeignKeyViolation(db) && valuesAllowed(db) && nothingUnreadable(db)
            }
        } catch (e: SQLiteException) {
            false
        }
    }

    private fun quickCheck(db: SQLiteDatabase): Boolean =
        db.rawQuery("PRAGMA quick_check", null).use { it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext() }

    private fun noForeignKeyViolation(db: SQLiteDatabase): Boolean =
        db.rawQuery("PRAGMA foreign_key_check", null).use { it.count == 0 }

    private fun tablesOf(db: SQLiteDatabase): Set<String> =
        db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    private fun nothingUnreadable(db: SQLiteDatabase): Boolean {
        val tables = tablesOf(db)
        return unreadableRows.filter { it.table in tables }.all { rows ->
            db.rawQuery("SELECT COUNT(*) FROM ${rows.table} WHERE ${rows.where}", null).use { it.moveToFirst() && it.getInt(0) == 0 }
        }
    }

    private fun valuesAllowed(db: SQLiteDatabase): Boolean {
        val tables = tablesOf(db)
        return valueColumns.filter { it.table in tables }.all { column ->
            val placeholders = column.allowed.joinToString(",") { "?" }
            val sql = "SELECT COUNT(*) FROM ${column.table} WHERE ${column.column} NOT IN ($placeholders)"
            db.rawQuery(sql, column.allowed.toTypedArray()).use { it.moveToFirst() && it.getInt(0) == 0 }
        }
    }
}
