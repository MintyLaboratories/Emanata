package minty.emanata.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers the [BookId] found for each file by its path, size and modification time,
 * so a file seen before costs no read: a different size or time means it changed (or
 * another file took its place) and is hashed again. Stored one row per path in a small
 * database and held in memory once [load]ed; every instance shares one store. Lookups
 * ([get], [last]) never block: until loaded they know nothing. Where the database cannot be
 * written or opened, as with no space left, what is found serves this run alone.
 */
class BookIndex(context: Context) {
    private val store = storeFor(context.applicationContext)

    /** One file's row: its size and modification time when hashed, and the ID found. */
    private class Row(val size: Long, val modified: Long, val id: Long)

    /** The ID found for [path] at [size] and [modified]; null when unknown, stale or not [load]ed yet. Never blocks. */
    fun get(path: String, size: Long, modified: Long): BookId? {
        val row = store.loaded?.get(path) ?: return null
        return if (row.size == size && row.modified == modified) BookId(row.id) else null
    }

    /** The ID last found for [path], whatever its size and time then; null when never hashed or not [load]ed yet. Never blocks. */
    fun last(path: String): BookId? = store.loaded?.get(path)?.let { BookId(it.id) }

    /** The IDs last found for [root], a file or folder, and everything below it. */
    fun under(root: String): Set<BookId> = loaded().entries.filter { under(it.key, root) }.mapTo(HashSet()) { BookId(it.value.id) }

    /**
     * For each of [ids], a path outside [root] it was last found at and where [exists]:
     * a copy of it there. IDs without one are left out.
     */
    fun elsewhere(ids: Set<BookId>, root: String, exists: (String) -> Boolean): Map<BookId, String> {
        if (ids.isEmpty()) return emptyMap()
        val wanted = ids.mapTo(HashSet()) { it.value }
        val out = HashMap<BookId, String>()
        for ((path, row) in loaded()) {
            if (row.id !in wanted || under(path, root)) continue
            val id = BookId(row.id)
            if (id !in out && exists(path)) out[id] = path
        }
        return out
    }

    /** For each of [ids], a path at or below [root] it was last found at. IDs without one are left out. */
    fun within(ids: Set<BookId>, root: String): Map<BookId, String> =
        loaded().entries.filter { BookId(it.value.id) in ids && under(it.key, root) }.associate { BookId(it.value.id) to it.key }

    /** The size [path] had when [id] was found for it; null when the index holds another ID there, or is not loaded yet. Never blocks. */
    fun sizeAt(path: String, id: BookId): Long? = store.loaded?.get(path)?.takeIf { it.id == id.value }?.size

    /** The size each of [ids] was last found at, where any path had it. */
    fun sizesOf(ids: Set<BookId>): Map<BookId, Long> {
        val out = HashMap<BookId, Long>()
        for (row in loaded().values) BookId(row.id).takeIf { it in ids }?.let { out[it] = row.size }
        return out
    }

    /** Forgets every row but those of [keep]. Blocking. */
    fun clear(keep: Set<BookId> = emptySet()) = removeWhere { _, row -> BookId(row.id) !in keep }

    /** Rows the current thread [put] in [together], not written yet, by path; null outside it. */
    private val unwritten = ThreadLocal<LinkedHashMap<String, Row>?>()

    /** Runs [block]; the rows it [put]s on this thread are known at once, and written in one transaction as it ends or fails. Blocking. */
    fun <T> together(block: () -> T): T {
        if (unwritten.get() != null) return block()
        val rows = LinkedHashMap<String, Row>()
        unwritten.set(rows)
        try {
            return block()
        } finally {
            unwritten.remove()
            write(rows)
        }
    }

    /** Stores [rows] by path, but for those moved, removed or replaced since they were [put]. */
    private fun write(rows: Map<String, Row>) {
        if (rows.isEmpty()) return
        val map = loaded()
        onDisk { db -> for ((path, row) in rows) if (map[path] === row) insert(db, path, row) }
    }

    /** Runs [change] on the database, whole or not at all. */
    private fun onDisk(change: (SQLiteDatabase) -> Unit) = try {
        val db = store.helper.writableDatabase
        db.beginTransaction()
        try {
            change(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    } catch (e: SQLiteException) {
        Log.w(TAG, "Not stored", e)
    }

    private fun insert(db: SQLiteDatabase, path: String, row: Row) {
        val values = ContentValues(4).apply {
            put(PATH, path)
            put(SIZE, row.size)
            put(MODIFIED, row.modified)
            put(ID, row.id)
        }
        db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Remembers [id] for [path] at [size] and [modified]. Blocking. */
    fun put(path: String, size: Long, modified: Long, id: BookId) {
        val map = loaded()
        val known = map[path]
        if (known != null && known.size == size && known.modified == modified && known.id == id.value) return
        val row = Row(size, modified, id.value)
        map[path] = row
        unwritten.get()?.let { it[path] = row } ?: onDisk { insert(it, path, row) }
    }

    /** Re-points the rows of [old], a file or folder renamed or moved by the app, to [new]. Blocking. */
    fun move(old: String, new: String) {
        val map = loaded()
        val moved = map.keys.filter { under(it, old) }
        if (moved.isEmpty()) return
        val rows = LinkedHashMap<String, Row>()
        for (p in moved) rows[new + p.removePrefix(old)] = map.remove(p) ?: continue
        map.putAll(rows)
        onDisk { db ->
            for (p in moved) db.delete(TABLE, "$PATH = ?", arrayOf(p))
            for ((path, row) in rows) insert(db, path, row)
        }
    }

    /** Forgets the rows of [root], a file or folder deleted or replaced, and of everything below it. Blocking. */
    fun remove(root: String) = removeWhere { path, _ -> under(path, root) }

    private fun removeWhere(goes: (path: String, row: Row) -> Boolean) {
        val map = loaded()
        val gone = map.entries.filter { goes(it.key, it.value) }.map { it.key }
        if (gone.isEmpty()) return
        gone.forEach(map::remove)
        onDisk { db -> for (p in gone) db.delete(TABLE, "$PATH = ?", arrayOf(p)) }
    }

    /** Reads every stored row into memory. Blocking; does nothing once loaded. */
    fun load() {
        loaded()
    }

    private fun loaded(): MutableMap<String, Row> {
        store.loaded?.let { return it }
        synchronized(store) {
            store.loaded?.let { return it }
            val map = ConcurrentHashMap<String, Row>()
            try {
                val db = store.helper.readableDatabase
                reading()
                db.query(TABLE, arrayOf(PATH, SIZE, MODIFIED, ID), null, null, null, null, null).use { c ->
                    while (c.moveToNext()) map[c.getString(0)] = Row(c.getLong(1), c.getLong(2), c.getLong(3))
                }
            } catch (e: SQLiteException) {
                Log.w(TAG, "Not read", e)
            }
            store.loaded = map
            return map
        }
    }

    /** One database file, opened once, and its rows once loaded. */
    private class Store(val file: String, val helper: Helper) {
        @Volatile
        var loaded: MutableMap<String, Row>? = null
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, FILE, null, VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE $TABLE ($PATH TEXT PRIMARY KEY, $SIZE INTEGER NOT NULL, $MODIFIED INTEGER NOT NULL, $ID INTEGER NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE")
            onCreate(db)
        }
    }

    companion object {
        private const val TAG = "BookIndex"
        private const val FILE = "book_ids.db"
        private const val TABLE = "ids"
        private const val PATH = "path"
        private const val SIZE = "size"
        private const val MODIFIED = "modified"
        private const val ID = "id"
        private const val VERSION = 1
        private val LOCK = Any()

        /** Runs while a [load] has the database open, before it reads; tests hold a load there. */
        @VisibleForTesting
        @Volatile
        internal var reading: () -> Unit = {}

        /** True when [path] is [root] or below it. */
        internal fun under(path: String, root: String) =
            path == root || (path.length > root.length && path.startsWith(root) && isSeparator(path[root.length]))

        /** Shared by every instance: one process, one database (a new one when its file moves, as between tests). */
        @Volatile
        private var shared: Store? = null

        private fun storeFor(context: Context): Store {
            val file = context.getDatabasePath(FILE).path
            shared?.takeIf { it.file == file }?.let { return it }
            synchronized(LOCK) {
                shared?.let { if (it.file == file) return it else it.helper.close() }
                return Store(file, Helper(context)).also { shared = it }
            }
        }

        /** Forgets the in-memory copy and closes the database: at an emulated process end ([BookIds.close]), and in tests to start a case from disk. */
        internal fun reset() {
            synchronized(LOCK) {
                shared?.helper?.close()
                shared = null
            }
        }
    }
}
