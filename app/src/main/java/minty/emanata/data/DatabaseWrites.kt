package minty.emanata.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log

/**
 * Runs [change] on this database, whole or not at all. Where it cannot be written or opened, as
 * with no space left, nothing changes and the caller goes on. Blocking.
 */
internal fun SQLiteOpenHelper.write(change: (SQLiteDatabase) -> Unit) {
    try {
        val db = writableDatabase
        db.beginTransaction()
        try {
            change(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    } catch (e: SQLiteException) {
        Log.w("DatabaseWrites", "$databaseName not written", e)
    }
}
