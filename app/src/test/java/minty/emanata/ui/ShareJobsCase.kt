package minty.emanata.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import minty.emanata.compact.Compactor
import minty.emanata.compact.Handovers
import minty.emanata.compact.PageWork
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.OutputLocation
import minty.emanata.data.Prefs
import minty.emanata.files.ConvertRates
import minty.emanata.files.FileWork
import minty.emanata.files.MoveJournal
import minty.emanata.files.ShareSpace
import minty.emanata.files.ShareUpload
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** A share of made-up books, served from a local folder by [fake], and the jobs working on them; also the app stopping, and the share lost, at any step. */
internal abstract class ShareJobsCase {

    @get:Rule
    val tmp = TemporaryFolder()

    protected lateinit var context: Context
    protected lateinit var library: Library
    protected lateinit var prefs: Prefs
    protected lateinit var jobs: FileJobs
    protected lateinit var share: File
    protected lateinit var fake: FakeRemoteFs
    protected lateinit var output: File

    /** Milliseconds, moved on by waits. */
    protected var clock = 1_800_000_000_000L

    protected fun jpeg(n: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), n.toByte()) + ByteArray(3000) { (it % 40 + n).toByte() }

    protected open class Heard : FileWork.Progress {
        @Volatile
        var on = true
        val reports = ArrayList<Pair<Long, Long>>()
        override val alive get() = on

        override fun report(done: Long, total: Long) {
            synchronized(reports) { reports += done to total }
        }

        override fun stoppable(can: Boolean) = Unit

        override fun item(name: String, index: Int, count: Int) = Unit
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BookIds.init(context)
        ConvertRates.reset(context)
        ShareUpload.waiting = { clock += it }
        output = tmp.newFolder("Out")
        fresh()
    }

    @After
    fun tearDown() {
        ShareUpload.stopped()
        ShareUpload.waiting = { Thread.sleep(it) }
        ConvertRates.reset(context)
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    /** An empty share and library, nothing journaled or handed over. */
    protected fun fresh() {
        ShareUpload.stopped()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        for (dir in journals()) dir.deleteRecursively()
        library = Library(context)
        prefs = Prefs(context)
        if (prefs.outputLocation != output.path) prefs.outputLocation = output.path
        File(output, OutputLocation.FOLDER).deleteRecursively()
        share = tmp.newFolder()
        File(share, "Shelf").mkdirs()
        fake = FakeRemoteFs(share)
        serve()
        jobs = newJobs()
    }

    protected fun serve() {
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        Remotes.clock = { clock }
    }

    protected fun newJobs() = FileJobs(context, library, prefs) { PageWork(FakeJxl(), FakeImages()) }

    protected fun journals() = listOf(File(context.noBackupFilesDir, "share-uploads"), File(context.filesDir, "handovers"), File(context.filesDir, "moves"))

    protected fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((path, data) in entries) {
                zip.putNextEntry(
                    ZipEntry(path).apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                    }
                )
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    protected fun on(name: String) = File(share, "Shelf/$name")

    protected fun idOf(path: String): BookId = BookIds.of(Remotes.file(path))

    protected fun refOf(path: String) = BookRef(idOf(path), path)

    protected fun names() = File(share, "Shelf").list()!!.sorted()

    protected fun converted() = File(output, OutputLocation.FOLDER).list().orEmpty().sorted()

    protected fun pagesOf(file: File) = ZipFile(file).use { z -> z.entries().toList().map { it.name } }

    /** Keeps a favorite, a hidden page, a place and a bookmark for the book at [path]. */
    protected fun keep(path: String): BookId {
        val ref = refOf(path)
        library.setFavorite(ref, true)
        library.setHiddenPages(ref, setOf(2), 3)
        library.addHistory(HistoryItem(path, "Book", 1, 3, 5, ref.id))
        library.addBookmark(Bookmark(path, "Book", 1, "note", 5, ref.id))
        return ref.id
    }

    /** What [keep] left in the library for each book, by its ID. */
    private val alike = HashMap<BookId, Map<String, *>>()

    /** As [keep] in a library just emptied, written at once for a book it was called with before. */
    protected fun keepAlike(path: String): BookId {
        val id = idOf(path)
        val kept = alike[id] ?: return keep(path).also { alike[id] = HashMap(prefsOfLibrary().all) }
        put(kept)
        library = Library(context)
        jobs = newJobs()
        return id
    }

    /** Leaves the library holding [kept] alone. */
    private fun put(kept: Map<String, *>) {
        val edit = prefsOfLibrary().edit().clear()
        for ((k, v) in kept) when (v) {
            is String -> edit.putString(k, v)
            is Int -> edit.putInt(k, v)
            is Long -> edit.putLong(k, v)
            is Boolean -> edit.putBoolean(k, v)
            is Float -> edit.putFloat(k, v)
            is Set<*> -> edit.putStringSet(k, v.filterIsInstance<String>().toSet())
        }
        edit.commit()
    }

    protected fun assertKeptFor(id: BookId, path: String) {
        assertTrue(library.isFavorite(id))
        assertEquals(setOf(2), library.hiddenPages(id))
        assertEquals(1, library.historyFor(id)!!.page)
        assertEquals(path, library.historyFor(id)!!.path)
        assertEquals(listOf(1), library.bookmarksFor(id).map { it.page })
    }

    /** Nothing of the work is left: no scratch, no journal, no handover. */
    protected fun assertTidy() {
        assertFalse(Compactor.scratchIn(context).exists())
        for (dir in journals()) assertEquals(dir.name, emptyList<String>(), dir.list().orEmpty().toList())
    }

    /** As the app stopping: nothing after it runs. */
    protected class Stopped : Error()

    /** What the app keeps for the user at one moment. */
    protected inner class Saved {
        private val dirs = journals().map { dir -> dir to tmp.newFolder().also { if (dir.isDirectory) dir.copyRecursively(it, overwrite = true) } }
        private val kept = HashMap(prefsOfLibrary().all)

        fun restore() {
            for ((dir, copy) in dirs) {
                dir.deleteRecursively()
                copy.copyRecursively(dir, overwrite = true)
            }
            put(kept)
        }
    }

    protected fun prefsOfLibrary(): SharedPreferences = context.getSharedPreferences("library", Context.MODE_PRIVATE)

    /** Runs [block], the app stopping at step [at] of the share, before it or, for those that change it, once it was made ([done]); false when [block] ended first. */
    protected fun stoppedAt(at: Int, done: Boolean, block: () -> Unit): Boolean {
        var n = 0
        var saved: Saved? = null
        fake.step = { what, after ->
            if (saved != null) throw Stopped()
            if (after == done && (!done || FakeRemoteFs.changes(what)) && n++ == at) {
                saved = Saved()
                throw Stopped()
            }
        }
        try {
            block()
        } catch (e: Stopped) {
            // The app is gone.
        }
        fake.step = { _, _ -> }
        saved?.restore()
        restarted()
        return saved != null
    }

    protected fun restarted() {
        ShareUpload.stopped()
        Handovers.stopped()
        MoveJournal.stopped()
        library = Library(context)
        jobs = newJobs()
    }

    /** A folder listed, as the library does it. */
    protected fun listed() {
        ShareUpload.recover(ShareUpload.journalIn(context), ShareSpace("s1"), SHELF, names(), clock)
        jobs.recoverOn("s1")
    }

    /** The call [losing] failed last. */
    protected var lostCall = ""

    /** Runs [block] with the share lost at its call [at], or that call failing with [why], before it or, for those that change it, once it was made ([after]), for that call or [forGood]; false when [block] made fewer. */
    protected fun losing(
        at: Int, after: Boolean, forGood: Boolean = false, why: () -> IOException = { RemoteException(RemoteException.Reason.UNREACHABLE, "lost") }, block: () -> Unit
    ): Boolean {
        var n = 0
        var lost = false
        lostCall = ""
        fake.step = { what, done ->
            if (done == after && (!after || FakeRemoteFs.changes(what)) && n++ == at) {
                lost = true
                lostCall = what
                fake.offline = forGood
                throw why()
            }
        }
        block()
        fake.step = { _, _ -> }
        return lost
    }

    protected companion object {
        const val SHELF = "/net/s1/Shelf"
        val WRITES = listOf("mkdir", "create", "write", "rename", "delete", "remove")
    }
}
