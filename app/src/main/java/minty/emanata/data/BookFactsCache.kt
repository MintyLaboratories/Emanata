package minty.emanata.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import minty.emanata.reader.DirectionDetection
import minty.emanata.reader.Slices
import minty.emanata.reader.Wraparound
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers each book's [BookFacts] by its [BookId], so they follow the book moved,
 * renamed or copied, and a changed book (another ID) never reads stale ones. Stored
 * one row per book in a small database, and held in memory once [load]ed. Those only
 * [BookFacts.listed] by a catalog are kept apart, for this session ([listed]): they never stand
 * for a copy of the book, whose contents tell more. Where the database cannot be written or
 * opened, as with no space left, what is read serves this run alone.
 */
class BookFactsCache(context: Context) {
    private val store = storeFor(context.applicationContext)

    /** The facts stored for book [id]; null when unknown, not [load]ed yet, or [id] is. Never blocks. */
    fun get(id: BookId?): BookFacts? = id?.let { store.loaded?.get(it.value) }

    /** The facts of book [id] read online: the stored ones, else those its catalog lists; null when neither is known. Never blocks. */
    fun listed(id: BookId?): BookFacts? = get(id) ?: id?.let { store.listed[it.value] }

    /** What book [id]'s cover told of its reading direction under cover-focus [version] ([CoverFront.version]); null when not looked at under it. Never blocks. */
    fun cover(id: BookId?, version: String): CoverFront? = get(id)?.cover?.takeIf { it.version == version }

    /** True once [load] has run, so [get] answers from everything stored. */
    val isLoaded: Boolean get() = store.loaded != null

    /** Reads every stored row into memory. Blocking; does nothing once loaded. */
    fun load() {
        if (store.loaded != null) return
        synchronized(store) {
            if (store.loaded != null) return
            val map = ConcurrentHashMap<Long, BookFacts>()
            try {
                store.helper.readableDatabase.query(TABLE, arrayOf(ID, PAGES, YEAR, DIRECTION, SLICES, COVER, COVER_VERSION), null, null, null, null, null).use { c ->
                    while (c.moveToNext()) {
                        map[c.getLong(0)] = BookFacts(c.getInt(1), c.getInt(2), DirectionDetection.Detected.decode(c.getInt(3)), decodeSlices(c.getInt(4)), decodeCover(c.getInt(5), c.getString(6)))
                    }
                }
            } catch (e: SQLiteException) {
                Log.w(TAG, "Not read", e)
            }
            store.loaded = map
        }
    }

    /**
     * Stores [facts] of book [id], keeping what its pages were found to be ([Slices]) and
     * what its cover told ([BookFacts.cover]) when [facts] do not say; [listed] ones for this
     * session only. Blocking.
     */
    fun put(id: BookId, facts: BookFacts) {
        load()
        synchronized(store) {
            if (facts.listed) {
                store.listed[id.value] = facts
                return
            }
            val known = store.loaded?.get(id.value)
            write(id, facts.copy(slices = facts.slices ?: known?.slices, cover = facts.cover ?: known?.cover))
        }
    }

    /** Sets the page count of book [id], opened with [pages], on its stored facts where those do not know it; nothing without any. Blocking. */
    fun keepPages(id: BookId, pages: Int) {
        load()
        synchronized(store) {
            val known = store.loaded?.get(id.value) ?: return
            if (known.pages <= 0 && pages > 0) write(id, known.copy(pages = pages))
        }
    }

    /** Sets what book [id]'s pages were found to be on its stored facts; nothing without any. Blocking. */
    fun keepSlices(id: BookId, checked: Slices.Checked) {
        load()
        synchronized(store) {
            val known = store.loaded?.get(id.value) ?: return
            if (known.slices != checked) write(id, known.copy(slices = checked))
        }
    }

    /** Sets what book [id]'s cover told of its reading direction on its stored facts; nothing without any. Blocking. */
    fun keepCover(id: BookId, front: CoverFront) {
        load()
        synchronized(store) {
            val known = store.loaded?.get(id.value) ?: return
            if (known.cover != front) write(id, known.copy(cover = front))
        }
    }

    /** Stores [facts] of book [id] as they are, in memory and on disk. */
    private fun write(id: BookId, facts: BookFacts) {
        store.loaded?.put(id.value, facts)
        val row = ContentValues(7).apply {
            put(ID, id.value)
            put(PAGES, facts.pages)
            put(YEAR, facts.year)
            put(DIRECTION, facts.detected?.encode() ?: 0)
            put(SLICES, encodeSlices(facts.slices))
            put(COVER, encodeCover(facts.cover))
            put(COVER_VERSION, facts.cover?.version.orEmpty())
        }
        store.helper.write { it.insertWithOnConflict(TABLE, null, row, SQLiteDatabase.CONFLICT_REPLACE) }
    }

    /**
     * Stores book [from]'s facts as book [to]'s, as when [to] holds the same pages in the same
     * order; with [move], [from] keeps none. Nothing when [from] has none. Blocking.
     */
    fun carry(from: BookId, to: BookId, move: Boolean) {
        load()
        synchronized(store) {
            val known = store.loaded?.get(from.value) ?: return
            write(to, known)
            if (move) {
                store.loaded?.remove(from.value)
                store.helper.write { it.delete(TABLE, "$ID = ?", arrayOf(from.value.toString())) }
            }
        }
    }

    /** Forgets the facts of book [id], as when what they were read from changes. Blocking. */
    fun remove(id: BookId) = remove(setOf(id))

    /** Forgets the facts of books [ids], together. Blocking. */
    fun remove(ids: Set<BookId>) {
        if (ids.isEmpty()) return
        load()
        synchronized(store) {
            for (id in ids) {
                store.loaded?.remove(id.value)
                store.listed.remove(id.value)
            }
            store.helper.write { db -> for (id in ids) db.delete(TABLE, "$ID = ?", arrayOf(id.value.toString())) }
        }
    }

    /** Forgets the facts of every book; each is read again when next needed. Blocking. */
    fun clear() {
        synchronized(store) {
            store.helper.write { it.delete(TABLE, null, null) }
            store.loaded = ConcurrentHashMap()
            store.listed.clear()
        }
    }

    /** One database file, opened once, and its rows once loaded. */
    private class Store(val file: String, val helper: Helper) {
        @Volatile
        var loaded: MutableMap<Long, BookFacts>? = null

        /** What catalogs list of books. */
        val listed = ConcurrentHashMap<Long, BookFacts>()
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, FILE, null, VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE $TABLE ($ID INTEGER PRIMARY KEY, $PAGES INTEGER NOT NULL, " +
                    "$YEAR INTEGER NOT NULL, $DIRECTION INTEGER NOT NULL DEFAULT 0, $SLICES INTEGER NOT NULL DEFAULT $UNCHECKED, " +
                    "$COVER INTEGER NOT NULL DEFAULT $UNCHECKED, $COVER_VERSION TEXT NOT NULL DEFAULT '')"
            )
        }

        /** A cache: every book is read again. */
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE")
            onCreate(db)
        }
    }

    companion object {
        private const val TAG = "BookFactsCache"
        private const val FILE = "book_facts.db"
        private const val TABLE = "facts"
        private const val ID = "id"
        private const val PAGES = "pages"
        private const val YEAR = "year"
        private const val DIRECTION = "direction"
        private const val SLICES = "slices"
        private const val COVER = "cover"

        /** The cover-focus version [COVER] was found under ([CoverFront.version]). */
        private const val COVER_VERSION = "cover_version"

        /** [SLICES] of a book not checked for slices, [COVER] of one whose cover was not looked at; 0 is one whose pages are not, or whose cover tells nothing. */
        private const val UNCHECKED = -1

        /** Of the table and what its numbers mean ([DirectionDetection.Detected.encode], which entries [PAGES] counts); another starts it over. */
        private const val VERSION = 9

        private fun encodeSlices(checked: Slices.Checked?): Int = checked?.let { it.found?.encode() ?: 0 } ?: UNCHECKED

        private fun decodeSlices(value: Int): Slices.Checked? =
            if (value == 0) Slices.Checked(null) else DirectionDetection.Detected.decode(value)?.let { Slices.Checked(it) }

        /** A [CoverFront] as one number: its page times 3 plus 0 for no half, else 1 + the half's ordinal. */
        private fun encodeCover(front: CoverFront?): Int = front?.let { it.page * 3 + (it.half?.ordinal?.plus(1) ?: 0) } ?: UNCHECKED

        private fun decodeCover(value: Int, version: String): CoverFront? =
            if (value < 0) null else CoverFront(value / 3, Wraparound.Half.entries.getOrNull(value % 3 - 1), version)
        private val LOCK = Any()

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

        /** Forgets the in-memory copy and closes the database: at an emulated process end ([android.app.Application.onTerminate]), and in tests to start a case from disk. */
        internal fun reset() {
            synchronized(LOCK) {
                shared?.helper?.close()
                shared = null
            }
        }
    }
}
