package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.files.FileWorkService
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Several items at once: one question, one operation going on past an item that fails,
 * and a count of what was done; on the device and a share together.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileActionsManyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var controller: ActivityController<AboutActivity>
    private lateinit var actions: FileActions
    private val finished = ArrayList<FileWork.Outcome>()

    /** The share of [share], if any. */
    private var shared: FakeRemoteFs? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("ui", 0).edit().clear().commit()
        FileWork.reset()
        controller = Robolectric.buildActivity(AboutActivity::class.java).create()
        actions = FileActions(controller.get(), Library(context), Prefs(context), { "Device" }, { finished += it }, {})
        controller.start().resume()
    }

    @After
    fun tearDown() {
        shared?.slow?.countDown()
        settle()
        controller.pause().stop().destroy()
        FileClipboard.clear()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    /** A share served from a folder, as /net/s1, whose held calls ([FakeRemoteFs.slow]) wait until the test lets them go. */
    private fun share(): Pair<FakeRemoteFs, File> {
        val dir = tmp.newFolder("share")
        val fake = FakeRemoteFs(dir).apply { slowCapMs = Long.MAX_VALUE }
        shared = fake
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        return fake to dir
    }

    /** Runs [block] with what is chosen looked up at once, on the main thread, as it is chosen. */
    private fun lookingUpAtOnce(block: () -> Unit) {
        val io = FileJobs.Looks.executor
        FileJobs.Looks.executor = Executor(Runnable::run)
        try {
            block()
        } finally {
            FileJobs.Looks.executor = io
        }
    }

    private fun item(file: File) = FileClipboard.Item(file.absolutePath, file.isDirectory)

    /** Confirms the latest question with [button]. */
    private fun answer(button: Int) {
        shadowOf(Looper.getMainLooper()).idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(button).performClick()
    }

    private fun deleted(done: Int, count: Int) = context.resources.getQuantityString(R.plurals.deleted_part, count, done, count)

    private fun settle() = idleUntil("every operation done") { FileWork.operations.value.isEmpty() }

    private fun AlertDialog.text(id: Int): String = findViewById<android.widget.TextView>(id)!!.text.toString()

    /** A folder there that holds another item of the paste would take it along. */
    @Test
    fun replacingIsOfferedOnlyWhereItTakesNoItemAlong() {
        val shelf = tmp.newFolder("Shelf")
        val other = tmp.newFolder("Other")
        fun file(dir: File, name: String) = File(dir.apply { mkdirs() }, name).apply { writeBytes(ByteArray(10)) }
        val inside = file(File(shelf, "Loose"), "Book.cbz")
        file(shelf, "Book.cbz")
        file(shelf, "Page.cbz")
        file(File(shelf, "Deep/er"), "Page.cbz")
        file(File(other, "Loose"), "1.cbz")
        file(other, "Page.cbz")
        for ((replaces, items) in listOf(
            false to listOf(File(other, "Loose"), inside),
            false to listOf(inside, File(other, "Loose")),
            true to listOf(inside, File(other, "Page.cbz")),
            true to listOf(File(other, "Loose"), File(shelf, "Deep/er/Page.cbz"))
        )) {
            FileClipboard.add(FileClipboard.Clip(items.map(::item), move = false))
            val before = ShadowDialog.getLatestDialog()
            actions.paste(shelf)
            idleUntil("the question") { ShadowDialog.getLatestDialog() !== before }
            val ask = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(context.resources.getQuantityString(R.plurals.clash_many_title, 2, 2), ask.text(androidx.appcompat.R.id.alertTitle))
            assertEquals("$items", replaces, ask.getButton(DialogInterface.BUTTON_POSITIVE).visibility == View.VISIBLE)
            ask.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            FileClipboard.clear()
        }
    }

    @Test
    fun severalAreDeletedAfterOneQuestion() {
        val files = listOf("a.cbz", "b.cbz").map { File(tmp.root, it).apply { writeBytes(ByteArray(10)) } }
        val folder = tmp.newFolder("Shelf").also { File(it, "c.cbz").writeBytes(ByteArray(5)) }
        val items = files.map { FileClipboard.Item(it.absolutePath, false) } + FileClipboard.Item(folder.absolutePath, true)
        var confirmed = 0
        actions.delete(items) { confirmed++ }
        shadowOf(Looper.getMainLooper()).idle()
        val ask = ShadowDialog.getLatestDialog() as AlertDialog
        val res = context.resources
        assertEquals(res.getQuantityString(R.plurals.delete_items_title, 3, 3), ask.text(androidx.appcompat.R.id.alertTitle))
        assertEquals(res.getQuantityString(R.plurals.delete_items_folders_msg, 3, 3, "Device"), ask.text(android.R.id.message))
        assertEquals(0, confirmed)
        ask.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        settle()
        assertEquals(1, confirmed)
        assertTrue(files.none { it.exists() })
        assertFalse(folder.exists())
        assertEquals(res.getQuantityString(R.plurals.deleted_format, 3, 3), ShadowToast.getTextOfLatestToast())
        val done = finished.single() as FileWork.Outcome.Done
        assertEquals(3, done.count)
        assertEquals(items.map { it.path }, done.gone)
    }

    @Test
    fun aFolderSelectedWithWhatIsInItIsDeletedOnce() {
        val folder = tmp.newFolder("Shelf")
        val inner = File(folder, "a.cbz").apply { writeBytes(ByteArray(10)) }
        actions.delete(listOf(FileClipboard.Item(inner.absolutePath, false), FileClipboard.Item(folder.absolutePath, true)))
        shadowOf(Looper.getMainLooper()).idle()
        val ask = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(context.getString(R.string.delete_item_title, "Shelf"), ask.text(androidx.appcompat.R.id.alertTitle))
        ask.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        settle()
        assertFalse(folder.exists())
        val done = finished.single() as FileWork.Outcome.Done
        assertEquals(1, done.count)
        assertEquals(listOf(folder.absolutePath), done.gone)
    }

    @Test
    fun aFolderPickedUpWithWhatIsInItGoesAlone() {
        val folder = tmp.newFolder("Shelf")
        val inner = File(folder, "a.cbz").apply { writeBytes(ByteArray(10)) }
        actions.pickUp(listOf(FileClipboard.Item(inner.absolutePath, false), FileClipboard.Item(folder.absolutePath, true)), move = true)
        assertEquals(listOf(folder.absolutePath), FileClipboard.clips.value.single().items.map { it.path })
        FileClipboard.clear()
    }

    @Test
    fun oneFailingItemLeavesTheOthersDoneAndCounted() {
        val (fake, dir) = share()
        File(dir, "s.cbz").writeBytes(ByteArray(10))
        fake.readOnly = true
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val b = File(tmp.root, "b.cbz").apply { writeBytes(ByteArray(10)) }
        actions.delete(listOf(item(a), FileClipboard.Item("/net/s1/s.cbz", false), item(b)))
        answer(DialogInterface.BUTTON_POSITIVE)
        settle()
        assertFalse(a.exists())
        assertFalse(b.exists())
        assertTrue(File(dir, "s.cbz").exists())
        assertEquals(FileWork.Outcome.Failed((finished.single() as FileWork.Outcome.Failed).error, 2, 3, listOf(a.absolutePath, b.absolutePath)), finished.single())
        assertEquals(
            context.getString(R.string.file_failed_part, deleted(2, 3), context.getString(R.string.file_denied)),
            ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun anItemAlreadyGoneIsNotCountedAndSaid() {
        share()
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        actions.delete(listOf(FileClipboard.Item("/net/s1/gone.cbz", false), item(a)))
        answer(DialogInterface.BUTTON_POSITIVE)
        settle()
        assertFalse(a.exists())
        val failed = finished.single() as FileWork.Outcome.Failed
        assertEquals(FileWork.Outcome.Failed(failed.error, 1, 2, listOf(a.absolutePath)), failed)
        assertEquals(
            context.getString(R.string.file_failed_part, deleted(1, 2), context.getString(R.string.file_gone, "gone.cbz")),
            ShadowToast.getTextOfLatestToast()
        )
    }

    /** Holds the queue with an operation until the returned semaphore is released. */
    private fun holdQueue(): java.util.concurrent.Semaphore {
        val go = java.util.concurrent.Semaphore(0)
        val started = java.util.concurrent.Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "held.cbz") {
            started.release()
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        started.acquire()
        return go
    }

    @Test
    fun aQueuedDeleteLeavesAloneWhatChangedOrCameInItsPlace() = lookingUpAtOnce {
        val go = holdQueue()
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val b = File(tmp.root, "b.cbz").apply { writeBytes(ByteArray(10)) }
        val c = File(tmp.root, "c.cbz").apply { writeBytes(ByteArray(10)) }
        actions.delete(listOf(item(a), item(b), item(c)))
        answer(DialogInterface.BUTTON_POSITIVE)
        idleUntil("the delete queued") { FileWork.operations.value.size == 2 }
        // Once looked up as chosen, before its turn: another file takes a's name, and b is moved away.
        a.delete()
        a.writeBytes(ByteArray(30))
        assertTrue(b.renameTo(File(tmp.root, "elsewhere.cbz")))
        go.release()
        settle()
        assertTrue(a.exists())
        assertEquals(30L, a.length())
        assertTrue(File(tmp.root, "elsewhere.cbz").exists())
        assertFalse(c.exists())
        val failed = finished.last() as FileWork.Outcome.Failed
        assertEquals(FileWork.Outcome.Failed(failed.error, 1, 3, listOf(c.absolutePath)), failed)
        assertEquals(context.getString(R.string.file_altered, "a.cbz"), ShadowToast.getTextOfLatestToast().substringAfter("failed: "))
    }

    @Test
    fun aQueuedOperationUsesTheSharesItsItemsAndFolderAreOn() {
        val (_, dir) = share()
        File(dir, "s.cbz").writeBytes(ByteArray(10))
        File(dir, "Dest").mkdirs()
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val go = holdQueue()
        fun queued() = FileWork.operations.value.lastOrNull { it.waiting }
        actions.pickUp(listOf(item(a)), move = false)
        actions.paste(tmp.newFolder("Dest"))
        idleUntil("the paste on the device queued") { queued() != null }
        assertFalse(FileWork.usesShare("s1"))
        FileWork.cancel(queued()!!.id)
        actions.delete(listOf(item(a), FileClipboard.Item("/net/s1/s.cbz", false)))
        answer(DialogInterface.BUTTON_POSITIVE)
        idleUntil("the delete queued") { queued() != null }
        assertTrue(FileWork.usesShare("s1"))
        FileWork.cancel(queued()!!.id)
        assertFalse(FileWork.usesShare("s1"))
        actions.pickUp(listOf(item(a)), move = false)
        actions.paste(Remotes.file("/net/s1/Dest"))
        idleUntil("the paste to the share queued") { queued() != null }
        assertTrue(FileWork.usesShare("s1"))
        go.release()
        settle()
        assertFalse(FileWork.usesShare("s1"))
    }

    @Test
    fun aQueuedConversionOrUpscaleUsesTheSharesItsBooksAreOn() {
        val (_, dir) = share()
        File(dir, "s.cbz").writeBytes(ByteArray(10))
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val jobs = FileJobs(context, Library(context), Prefs(context))
        val go = holdQueue()
        fun uses(path: String, start: (List<String>) -> Unit): Boolean {
            start(listOf(path))
            return FileWork.usesShare("s1").also { FileWork.cancel(FileWork.operations.value.last { it.waiting }.id) }
        }
        val starts = FileJobs.Rebuild.entries.filter { it != FileJobs.Rebuild.UPSCALE }.map { how -> { paths: List<String> -> FileActions.startRebuild(jobs, paths, how, inPlace = false) } } +
            { paths: List<String> -> FileActions.startUpscale(jobs, paths, FileJobs.Upscale(emptyMap()), inPlace = false) }
        assertEquals(starts.map { true to false }, starts.map { start -> uses("/net/s1/s.cbz", start) to uses(a.path, start) })
        go.release()
        settle()
    }

    @Test
    fun twoQueuedPastesOfOneNameKeepBoth() {
        val go = holdQueue()
        val one = File(tmp.newFolder("One"), "x.cbz").apply { writeBytes(ByteArray(10)) }
        val two = File(tmp.newFolder("Two"), "x.cbz").apply { writeBytes(ByteArray(20)) }
        val dest = tmp.newFolder("Dest")
        actions.pickUp(listOf(item(one)), move = false)
        actions.paste(dest)
        idleUntil("the first paste queued") { FileWork.operations.value.size == 2 }
        actions.pickUp(listOf(item(two)), move = true)
        actions.paste(dest)
        idleUntil("the second paste queued") { FileWork.operations.value.size == 3 }
        go.release()
        settle()
        assertEquals(listOf("x (2).cbz", "x.cbz"), dest.list()!!.sorted())
        assertEquals(10L, File(dest, "x.cbz").length())
        assertEquals(20L, File(dest, "x (2).cbz").length())
        assertFalse(two.exists())
        assertTrue(finished.all { it is FileWork.Outcome.Done })
    }

    @Test
    fun aQueuedReplaceKeepsBothWhenAnotherItemCameInItsPlace() {
        val go = holdQueue()
        val a = File(tmp.root, "x.cbz").apply { writeBytes(ByteArray(10)) }
        val dest = tmp.newFolder("Dest")
        val old = File(dest, "x.cbz").apply { writeBytes(ByteArray(3)) }
        actions.pickUp(listOf(item(a)), move = true)
        actions.paste(dest)
        idleUntil("asked about the name taken") { ShadowDialog.getLatestDialog()?.isShowing == true }
        answer(DialogInterface.BUTTON_POSITIVE)
        idleUntil("the paste queued") { FileWork.operations.value.size == 2 }
        old.delete()
        old.writeBytes(ByteArray(30))
        go.release()
        settle()
        assertEquals(30L, File(dest, "x.cbz").length())
        assertEquals(10L, File(dest, "x (2).cbz").length())
        assertFalse(a.exists())
    }

    @Test
    fun aQueuedRenameLeavesAloneWhatCameInItsPlace() = lookingUpAtOnce {
        val go = holdQueue()
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val method = FileActions::class.java.getDeclaredMethod("renameTo", String::class.java, String::class.java).apply { isAccessible = true }
        method.invoke(actions, a.absolutePath, "b.cbz")
        idleUntil("the rename queued") { FileWork.operations.value.size == 2 }
        a.delete()
        a.writeBytes(ByteArray(30))
        go.release()
        settle()
        assertTrue(a.exists())
        assertFalse(File(tmp.root, "b.cbz").exists())
        assertEquals(context.getString(R.string.file_failed, context.getString(R.string.file_altered, "a.cbz")), ShadowToast.getTextOfLatestToast())
    }

    private fun rename(file: File, name: String) {
        FileActions::class.java.getDeclaredMethod("renameTo", String::class.java, String::class.java).apply { isAccessible = true }.invoke(actions, file.absolutePath, name)
    }

    @Test
    fun aQueuedRenameOfAFolderHoldsWhateverTheQueueDidInItMeanwhile() = lookingUpAtOnce {
        val go = holdQueue()
        val series = tmp.newFolder("Series")
        assertTrue(series.setLastModified(1_600_000_000_000L))
        val book = File(tmp.root, "x.cbz").apply { writeBytes(ByteArray(10)) }
        actions.pickUp(listOf(item(book)), move = false)
        actions.paste(series)
        idleUntil("the paste queued") { FileWork.operations.value.size == 2 }
        rename(series, "Series 1")
        go.release()
        settle()
        assertTrue(File(tmp.root, "Series 1/x.cbz").exists())
        assertFalse(series.exists())
    }

    /** Deletes [file] behind the operation [queue] queues, which then ends as [end] has it. */
    private fun deleteBehind(file: File, queue: () -> Unit, end: (id: Long) -> Unit) = lookingUpAtOnce {
        finished.clear()
        val go = holdQueue()
        queue()
        idleUntil("the operation queued") { FileWork.operations.value.size == 2 }
        val id = FileWork.operations.value.last().id
        actions.delete(listOf(item(file)))
        answer(DialogInterface.BUTTON_POSITIVE)
        idleUntil("the delete queued") { FileWork.operations.value.size == 3 }
        end(id)
        go.release()
        settle()
        FileClipboard.clear()
    }

    /** Whoever deletes an original behind its copy counts on the copy. */
    @Test
    fun aDeleteBehindACopyOrMoveThatFailedLeavesTheOriginal() {
        val series = tmp.newFolder("Series")
        val book = File(series, "x.cbz").apply { writeBytes(ByteArray(10)) }
        for (move in listOf(false, true)) for (canceled in listOf(false, true)) for ((picked, deleted) in listOf(series to series, book to series, book to book, series to book)) {
            val case = "move $move, canceled $canceled, ${picked.name}, ${deleted.name}"
            val dest = tmp.newFolder()
            deleteBehind(deleted, {
                actions.pickUp(listOf(item(picked)), move)
                actions.paste(dest)
            }) { id -> if (canceled) FileWork.cancel(id) else assertTrue(dest.delete()) }
            assertTrue(case, book.exists())
            assertEquals(case, context.getString(R.string.file_kept, deleted.name), FileProblemText.of(context, (finished.last() as FileWork.Outcome.Failed).error))
        }
        // Once copied, it goes; so it does when asked again.
        val dest = tmp.newFolder("Dest")
        deleteBehind(book, {
            actions.pickUp(listOf(item(book)), move = false)
            actions.paste(dest)
        }) {}
        assertFalse(book.exists())
        assertTrue(File(dest, "x.cbz").exists())
        actions.delete(listOf(item(series)))
        answer(DialogInterface.BUTTON_POSITIVE)
        idleUntil("deleted") { !series.exists() }
    }

    @Test
    fun aFolderEmptiedByTheMoveBeforeIsDeletedButNotWhatCameIntoItSince() {
        for (came in listOf(false, true)) {
            val series = tmp.newFolder("Series $came").apply { setLastModified(1_600_000_000_000L) }
            val book = File(series, "x.cbz").apply { writeBytes(ByteArray(10)) }
            assertTrue(series.setLastModified(1_600_000_000_000L))
            val dest = tmp.newFolder()
            deleteBehind(series, {
                actions.pickUp(listOf(item(book)), move = true)
                actions.paste(dest)
            }) { if (came) File(series, "y.cbz").writeBytes(ByteArray(10)) }
            assertTrue(File(dest, "x.cbz").exists())
            assertEquals(came, File(series, "y.cbz").exists())
            assertEquals(came, series.exists())
        }
    }

    @Test
    fun aDeleteBehindAConversionThatMadeNothingLeavesTheBook() {
        val book = File(tmp.root, "x.cbr").apply { writeBytes(ByteArray(10)) }
        val jobs = FileJobs(context, Library(context), Prefs(context))
        for (canceled in listOf(false, true)) {
            deleteBehind(book, { FileActions.startRebuild(jobs, listOf(book.path), FileJobs.Rebuild.REPACK, inPlace = false) }) { id -> if (canceled) FileWork.cancel(id) }
            assertTrue("canceled $canceled", book.exists())
            assertEquals("canceled $canceled", context.getString(R.string.file_kept, "x.cbr"), whyKept())
        }
    }

    /** What the last operation, a delete that left something alone, tells. */
    private fun whyKept() = FileProblemText.of(context, (finished.last() as FileWork.Outcome.Failed).error)

    @Test
    fun aDeleteBehindAConversionThatFoundNothingToDoDoesNotSayItFailed() {
        val book = zip(File(tmp.root, "x.cbz"), "in.cbz")
        val jobs = FileJobs(context, Library(context), Prefs(context))
        deleteBehind(book, { FileActions.startRebuild(jobs, listOf(book.path), FileJobs.Rebuild.REPACK, inPlace = false) }) {}
        assertEquals(1, finished.filterIsInstance<FileWork.Outcome.Done>().single { it.summary != null }.summary!!.unchanged)
        assertTrue(book.exists())
        assertEquals("x.cbz was kept: the operation before it had nothing to do", whyKept())
    }

    /** A ZIP at [file] holding a file named [entry]. */
    private fun zip(file: File, entry: String): File = file.apply {
        ZipOutputStream(outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(entry))
            zip.write(ByteArray(2000) { 1 })
            zip.closeEntry()
        }
    }

    @Test
    fun aFolderIsSaidToHaveNeededNothingOnlyWhenNoBookInItDid() {
        val jobs = FileJobs(context, Library(context), Prefs(context))
        for (made in listOf(false, true)) {
            val series = tmp.newFolder("Series $made")
            // Repack leaves a book of archives as it is.
            val books = listOf(zip(File(series, "a.zip"), if (made) "1.png" else "in.cbz"), zip(File(series, "b.cbz"), "in.cbz"))
            assertTrue(series.setLastModified(1_600_000_000_000L))
            deleteBehind(series, { FileActions.startRebuild(jobs, books.map { it.path }, FileJobs.Rebuild.REPACK, inPlace = false) }) {}
            val done = finished.filterIsInstance<FileWork.Outcome.Done>().single { it.summary != null }
            assertEquals(if (made) 1 to 1 else 0 to 2, done.count to done.summary!!.unchanged)
            assertTrue(books.all { it.exists() })
            assertEquals(
                if (made) "Series true changed after it was chosen, so it was left alone" else "Series false was kept: the operation before it had nothing to do",
                whyKept()
            )
        }
    }

    @Test
    fun aFolderThatNeededNothingButGotAFileSinceIsSaidToHaveChanged() {
        val series = tmp.newFolder("Series")
        val book = zip(File(series, "x.cbz"), "in.cbz")
        assertTrue(series.setLastModified(1_600_000_000_000L))
        val jobs = FileJobs(context, Library(context), Prefs(context))
        deleteBehind(series, { FileActions.startRebuild(jobs, listOf(book.path), FileJobs.Rebuild.REPACK, inPlace = false) }) { File(series, "y.cbz").writeBytes(ByteArray(10)) }
        assertTrue(book.exists())
        assertEquals("Series changed after it was chosen, so it was left alone", whyKept())
    }

    /** As where new files go to another folder: the folder deleted looks unchanged. */
    @Test
    fun aNewFileMadeOfOneBookIsToldOfItsFolderNotOfAnother() {
        val deletes = FileJobs.WaitingDeletes
        val asked = deletes.ask()
        val (a, b) = listOf("a", "b").map { File(tmp.root, it) }
        val (x, y) = listOf("x.cbz", "y.cbz").map { File(a, it).path }
        val z = File(b, "z.cbz").path
        fun kept(vararg paths: String) = paths.map { deletes.keeps(asked, it) }
        deletes.made(listOf(y))
        assertEquals(listOf(null, null), kept(a.path, y))
        deletes.left(listOf(x, z), finished = true)
        assertEquals(listOf(FileProblem.Kind.ALTERED, FileProblem.Kind.NEEDLESS, null), kept(a.path, x, y))
        assertEquals(listOf(FileProblem.Kind.NEEDLESS, FileProblem.Kind.NEEDLESS), kept(b.path, z))
        // The last operation at a book counts.
        deletes.made(listOf(x))
        assertEquals(listOf(FileProblem.Kind.ALTERED), kept(x))
        deletes.left(listOf(x), finished = true)
        assertEquals(listOf(FileProblem.Kind.NEEDLESS), kept(x))
        deletes.left(listOf(x))
        assertEquals(listOf(FileProblem.Kind.KEPT, FileProblem.Kind.KEPT), kept(a.path, x))
        deletes.done(asked)
    }

    @Test
    fun anOriginalGoneByTheTurnOfItsCopyIsNotSaidToBeKept() {
        val book = File(tmp.root, "x.cbz").apply { writeBytes(ByteArray(10)) }
        val dest = tmp.newFolder()
        deleteBehind(book, {
            actions.pickUp(listOf(item(book)), move = false)
            actions.paste(dest)
        }) { assertTrue(book.delete()) }
        assertEquals(context.getString(R.string.file_gone, "x.cbz"), whyKept())
    }

    @Test
    fun ofSeveralOperationsOneThatDidNotFinishIsTold() {
        val deletes = FileJobs.WaitingDeletes
        val asked = deletes.ask()
        val (a, b) = listOf("a", "b").map { File(tmp.root, it) }
        val (x, y) = listOf("x.cbz", "y.cbz").map { File(a, it).path }
        deletes.left(listOf(x, y), finished = true)
        assertEquals(listOf(FileProblem.Kind.NEEDLESS, FileProblem.Kind.NEEDLESS, null), listOf(a.path, x, b.path).map { deletes.keeps(asked, it) })
        deletes.left(listOf(x))
        deletes.left(listOf(x), finished = true)
        assertEquals(listOf(FileProblem.Kind.KEPT, FileProblem.Kind.KEPT, FileProblem.Kind.NEEDLESS), listOf(a.path, x, y).map { deletes.keeps(asked, it) })
        deletes.done(asked)
        assertNull(deletes.keeps(asked, x))
    }

    @Test
    fun aDeleteAskedForOnceTheFailureWasToldOrBeforeThePasteDeletes() = lookingUpAtOnce {
        val go = holdQueue()
        val (book, other, third) = listOf("x.cbz", "other.cbz", "third.cbz").map { File(tmp.root, it).apply { writeBytes(ByteArray(10)) } }
        val dest = tmp.newFolder()
        fun delete(file: File) {
            actions.delete(listOf(item(file)))
            answer(DialogInterface.BUTTON_POSITIVE)
        }
        actions.pickUp(listOf(item(book)), move = false)
        actions.paste(dest)
        idleUntil("the paste queued") { FileWork.operations.value.size == 2 }
        assertTrue(dest.delete())
        val still = java.util.concurrent.Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "still.cbz") {
            still.acquire()
            FileWork.Outcome.Done(null)
        }
        // Picked up before the delete, pasted after it.
        actions.pickUp(listOf(item(third)), move = false)
        delete(third)
        actions.paste(tmp.newFolder("Dest"))
        idleUntil("the second paste queued") { FileWork.operations.value.size == 5 }
        FileWork.cancel(FileWork.operations.value.last().id)
        delete(other)
        go.release()
        idleUntil("the failure told") { finished.any { it is FileWork.Outcome.Failed } }
        delete(book)
        still.release()
        settle()
        assertEquals(listOf(false, false, false), listOf(book, other, third).map { it.exists() })
    }

    @Test
    fun aDeleteBehindAnUpscaleOrPackThatMadeNothingLeavesTheOriginal() {
        val (fake, dir) = share()
        val book = File(tmp.root, "x.cbz").apply { writeBytes(ByteArray(10)) }
        val loose = tmp.newFolder("Loose").also { File(it, "1.jpg").writeBytes(ByteArray(10)) }
        val shared = File(dir, "Loose").apply { mkdirs() }.also { File(it, "1.jpg").writeBytes(ByteArray(10)) }
        val sharedBook = File(dir, "s.cbr").apply { writeBytes(ByteArray(10)) }
        val away = Remotes.file("/net/s1/Loose")
        // Without an encoder.
        val jobs = FileJobs(context, Library(context), Prefs(context), jxl = { null }) { null }
        fun upscale(paths: List<String>, folders: List<FileJobs.PackPlan>) = FileActions.startUpscale(jobs, paths, FileJobs.Upscale(emptyMap()), inPlace = false, folders = folders)
        fun pack(folder: String, compacted: Boolean) = FileActions.startPack(jobs, listOf(FileJobs.PackPlan(folder, "Loose.cbz")), compacted)
        val cases = listOf(
            Triple(book, book) { upscale(listOf(book.path), emptyList()) },
            Triple(loose, loose) { upscale(emptyList(), listOf(FileJobs.PackPlan(loose.path, "Loose.cbz", keepFolder = true))) },
            Triple(book, book) { FileActions.startRebuild(jobs, listOf(book.path), FileJobs.Rebuild.COMPACT, inPlace = false) },
            Triple(loose, loose) { pack(loose.path, true) },
            Triple(away, shared) { pack(away.path, false) },
            // Its new file is to go to the device: in place says nothing of it.
            Triple(Remotes.file("/net/s1/s.cbr"), sharedBook) { FileActions.startRebuild(jobs, listOf("/net/s1/s.cbr"), FileJobs.Rebuild.REPACK, inPlace = true) }
        )
        fake.step = { what, _ -> if (what.startsWith("open")) throw java.io.IOException("lost") }
        for ((n, case) in cases.withIndex()) for (canceled in listOf(false, true)) {
            val (file, original, queue) = case
            deleteBehind(file, queue) { id -> if (canceled) FileWork.cancel(id) }
            assertTrue("case $n, canceled $canceled", original.exists())
            assertEquals("case $n, canceled $canceled", context.getString(R.string.file_kept, file.name), FileProblemText.of(context, (finished.last() as FileWork.Outcome.Failed).error))
        }
        // Once packed, it goes.
        fake.step = { _, _ -> }
        deleteBehind(away, { pack(away.path, false) }) {}
        val packed = finished.filterIsInstance<FileWork.Outcome.Done>().firstNotNullOf { it.path }
        assertTrue(File(packed).exists())
        assertFalse(shared.exists())
    }

    @Test
    fun aFolderThatOnlyLostSomeOfWhatItHeldIsDeletedWithTheRest() {
        for (moved in listOf(true, false)) for (since in listOf(null, "y.cbz", "z.cbz")) {
            val case = "moved $moved, since $since"
            val series = tmp.newFolder("Series $moved $since")
            val (x, y) = listOf("x.cbz", "y.cbz").map { File(series, it).apply { writeBytes(ByteArray(10)) } }
            File(series, "Inside").mkdirs()
            assertTrue(series.setLastModified(1_600_000_000_000L))
            val dest = tmp.newFolder()
            deleteBehind(series, {
                if (moved) {
                    actions.pickUp(listOf(item(x)), move = true)
                    actions.paste(dest)
                } else {
                    actions.delete(listOf(item(x)))
                    answer(DialogInterface.BUTTON_POSITIVE)
                }
            }) { if (since != null) File(series, since).writeBytes(ByteArray(20)) }
            assertEquals(case, moved, File(dest, "x.cbz").exists())
            assertFalse(case, x.exists())
            // What changed or came is not what was chosen to go.
            assertEquals(case, since != null, y.exists())
            assertEquals(case, since != null, series.exists())
        }
    }

    @Test
    fun whatWentSinceItWasPickedUpIsSaidAsTheRestIsPasted() {
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val b = File(tmp.root, "b.cbz").apply { writeBytes(ByteArray(10)) }
        val dest = tmp.newFolder("Dest")
        actions.pickUp(listOf(item(a), item(b)), move = false)
        assertTrue(a.delete())
        pasteInto(dest)
        assertEquals(listOf("b.cbz"), dest.list()!!.toList())
        val failed = finished.single() as FileWork.Outcome.Failed
        assertEquals(1 to 2, failed.done to failed.count)
        assertEquals(context.getString(R.string.file_gone, "a.cbz"), FileProblemText.of(context, failed.error))
    }

    @Test
    fun cancelBetweenDeletesSaysHowManyWereDone() {
        val (fake, dir) = share()
        File(dir, "s.cbz").writeBytes(ByteArray(10))
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        // Held twice: as the items are looked up when chosen, then as the first is deleted.
        val go = holdQueue()
        val chosen = CountDownLatch(1)
        fake.slow = chosen
        actions.delete(listOf(FileClipboard.Item("/net/s1/s.cbz", false), item(a)))
        answer(DialogInterface.BUTTON_POSITIVE)
        idleUntil("the items' lookup held") { fake.held.get() > 0 }
        val hold = CountDownLatch(1)
        fake.slow = hold
        chosen.countDown()
        idleUntil("the items' lookup let go") { fake.held.get() == 0 }
        go.release()
        idleUntil("the first delete held") { fake.held.get() > 0 }
        FileWork.cancel()
        hold.countDown()
        settle()
        assertTrue(a.exists())
        assertEquals(FileWork.Outcome.Canceled(1, 2, listOf("/net/s1/s.cbz")), finished.last())
        assertEquals(context.getString(R.string.file_canceled_part, deleted(1, 2)), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun itemsFromTheDeviceAndAShareMoveTogether() {
        val (_, dir) = share()
        File(dir, "s.cbz").writeBytes(ByteArray(20) { 2 })
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10) { 1 }) }
        val dest = tmp.newFolder("Dest")
        actions.pickUp(listOf(item(a), FileClipboard.Item("/net/s1/s.cbz", false)), move = true)
        actions.paste(dest)
        idleUntil("the move finished") { finished.isNotEmpty() }
        settle()
        assertEquals(listOf("a.cbz", "s.cbz"), dest.list()!!.sorted())
        assertEquals(20L, File(dest, "s.cbz").length())
        assertFalse(a.exists())
        assertFalse(File(dir, "s.cbz").exists())
        assertEquals(2, (finished.single() as FileWork.Outcome.Done).count)
    }

    @Test
    fun aMoveNamesTheOriginalsThatChangedMeanwhile() {
        fun said(outcome: FileWork.Outcome): String {
            FileWork.start(FileWork.Kind.MOVE, "Series", 2) { outcome }
            settle()
            return ShadowToast.getTextOfLatestToast()
        }
        val res = context.resources
        fun changed(text: String, vararg names: String) = res.getQuantityString(R.plurals.file_sources_changed, names.size, text, names.size, names.joinToString(", "))
        val one = listOf("1.cbz")
        val part = res.getQuantityString(R.plurals.moved_part, 2, 1, 2)
        assertEquals("Moved; 1.cbz changed after it was copied, so its new version was left where it was", said(FileWork.Outcome.Done(null, changed = one)))
        assertEquals(changed(res.getQuantityString(R.plurals.moved_count, 2, 2), "1.cbz", "2.cbz"), said(FileWork.Outcome.Done(null, count = 2, changed = listOf("1.cbz", "2.cbz"))))
        assertEquals(context.getString(R.string.file_source_left), said(FileWork.Outcome.Done(null, sourceLeft = true)))
        val both = context.getString(R.string.file_originals_left, changed(context.getString(R.string.file_moved), "1.cbz"))
        assertEquals(both, said(FileWork.Outcome.Done(null, sourceLeft = true, changed = one)))
        val denied = RemoteException(RemoteException.Reason.DENIED)
        assertEquals(context.getString(R.string.file_failed_part, changed(part, "1.cbz"), context.getString(R.string.file_denied)), said(FileWork.Outcome.Failed(denied, 1, 2, changed = one)))
        assertEquals(changed(context.getString(R.string.file_canceled_part, part), "1.cbz"), said(FileWork.Outcome.Canceled(1, 2, changed = one)))
    }

    @Test
    fun aCopyNamesWhatItsFoldersLack() {
        fun said(outcome: FileWork.Outcome): String {
            FileWork.start(FileWork.Kind.COPY, "Series", 3) { outcome }
            settle()
            return ShadowToast.getTextOfLatestToast()
        }
        val two = listOf("2.cbz", "4.cbz")
        assertEquals("Copied; the others failed: 2.cbz couldn't be read", said(FileWork.Outcome.Done(null, missing = two.take(1))))
        val lack = context.getString(R.string.file_not_read, "2.cbz, 4.cbz")
        assertEquals(context.getString(R.string.file_failed_part, context.resources.getQuantityString(R.plurals.copied_count, 3, 3), lack), said(FileWork.Outcome.Done(null, count = 3, missing = two)))
        val part = context.resources.getQuantityString(R.plurals.copied_part, 3, 2, 3)
        assertEquals(context.getString(R.string.file_failed_part, context.getString(R.string.file_canceled_part, part), lack), said(FileWork.Outcome.Canceled(2, 3, missing = two)))
        val denied = RemoteException(RemoteException.Reason.DENIED)
        assertEquals(context.getString(R.string.file_failed_part, part, context.getString(R.string.file_denied)) + ".\n" + lack, said(FileWork.Outcome.Failed(denied, 2, 3, missing = two)))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aFailureTooLongForAToastStaysInADialog() {
        fun end(outcome: FileWork.Outcome) {
            ShadowToast.reset()
            ShadowDialog.reset()
            FileWork.start(FileWork.Kind.MOVE, "Series", 5) { outcome }
            settle()
        }
        fun stays(outcome: FileWork.Outcome, text: String) {
            end(outcome)
            assertEquals(text, (ShadowDialog.getLatestDialog() as AlertDialog).text(android.R.id.message))
            assertNull(ShadowToast.getLatestToast())
        }
        val name = "Book 012 (2019).cbz"
        for ((kind, why) in listOf(
            FileProblem.Kind.LARGE to R.string.file_large, FileProblem.Kind.DAMAGED to R.string.file_damaged, FileProblem.Kind.UNRESTORED to R.string.file_unrestored
        )) stays(FileWork.Outcome.Failed(FileProblem(kind, name), 0, 5), context.getString(R.string.file_failed, context.getString(why, name)))
        fun left(done: String) = context.resources.getQuantityString(R.plurals.file_sources_changed, 1, done, 1, name)
        val denied = RemoteException(RemoteException.Reason.DENIED)
        val part = context.resources.getQuantityString(R.plurals.moved_part, 5, 3, 5)
        stays(FileWork.Outcome.Failed(denied, 3, 5, changed = listOf(name)), context.getString(R.string.file_failed_part, left(part), context.getString(R.string.file_denied)))
        stays(FileWork.Outcome.Done(null, changed = listOf(name)), left(context.getString(R.string.file_moved)))
        val back = context.resources.getQuantityString(R.plurals.file_canceled_back_part, 2, part, 2)
        stays(FileWork.Outcome.Canceled(3, 5, givenBack = 2, sourceLeft = true), context.getString(R.string.file_originals_left, back))
        // One a toast has room for passes, the longer time.
        end(FileWork.Outcome.Failed(denied, 0, 1))
        assertEquals(context.getString(R.string.file_failed, context.getString(R.string.file_denied)), ShadowToast.getTextOfLatestToast())
        assertEquals(Toast.LENGTH_LONG, ShadowToast.getLatestToast().duration)
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun aFailureInADialogStaysWhenTheDeviceIsTurned() {
        fun shown() = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing }
        fun turn() {
            ShadowDialog.reset()
            controller.recreate()
            shadowOf(Looper.getMainLooper()).idle()
        }
        val why = RemoteException(RemoteException.Reason.DENIED)
        FileWork.start(FileWork.Kind.UPSCALE, "Series", 1) { FileWork.Outcome.Failed(why, 0, 1) }
        settle()
        val text = shown()!!.text(android.R.id.message)
        turn()
        assertEquals(context.getString(R.string.upscale_stopped_title), shown()!!.text(androidx.appcompat.R.id.alertTitle))
        assertEquals(text, shown()!!.text(android.R.id.message))
        shown()!!.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        turn()
        assertNull(shown())
    }

    @Test
    fun anEndlessOutcomeIsCutToWhatAScreenCanKeep() {
        OutcomeDialog.show(controller.get(), null, "x".repeat(OutcomeDialog.TEXT_MAX + 1))
        assertEquals("x".repeat(OutcomeDialog.TEXT_MAX) + "…", (ShadowDialog.getLatestDialog() as AlertDialog).text(android.R.id.message))
    }

    @Test
    fun aFailingPasteGoesOnWithTheRest() {
        val (fake, dir) = share()
        File(dir, "s.cbz").writeBytes(ByteArray(20))
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val b = File(tmp.root, "b.cbz").apply { writeBytes(ByteArray(10)) }
        val dest = tmp.newFolder("Dest")
        File(dest, "a.cbz").writeBytes(ByteArray(3))
        actions.pickUp(listOf(item(a), FileClipboard.Item("/net/s1/s.cbz", false), item(b)), move = false)
        actions.paste(dest)
        // Asked about the name taken; the share goes away meanwhile.
        idleUntil("asked about the name taken") { ShadowDialog.getLatestDialog()?.isShowing == true }
        fake.offline = true
        answer(DialogInterface.BUTTON_NEUTRAL)
        idleUntil("the paste finished") { finished.isNotEmpty() }
        settle()
        assertEquals(listOf("a (2).cbz", "a.cbz", "b.cbz"), dest.list()!!.sorted())
        val failed = finished.single() as FileWork.Outcome.Failed
        assertEquals(2, failed.done)
        assertEquals(3, failed.count)
        assertEquals(
            context.getString(R.string.file_failed_part, context.resources.getQuantityString(R.plurals.copied_part, 3, 2, 3), context.getString(R.string.share_unreachable)),
            ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun aShareLettingNoGuestInSaysSo() {
        val (fake, dir) = share()
        File(dir, "s.cbz").writeBytes(ByteArray(20))
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val dest = tmp.newFolder("Dest")
        fake.refuse = RemoteException.Reason.NO_GUEST
        actions.pickUp(listOf(item(a), FileClipboard.Item("/net/s1/s.cbz", false)), move = false)
        actions.paste(dest)
        val said = context.getString(R.string.file_failed, context.getString(R.string.share_no_guest))
        idleUntil("the paste refused") { ShadowToast.getTextOfLatestToast() == said }
        assertTrue(dest.list()!!.isEmpty())
    }

    @Test
    fun aShareGoneUnreachableStopsTheItemsLeftOnIt() {
        val (fake, dir) = share()
        for (n in listOf("s1.cbz", "s2.cbz", "s3.cbz")) File(dir, n).writeBytes(ByteArray(20))
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val dest = tmp.newFolder("Dest")
        // Each call tries the network again, as once the quiet time after a failure is over.
        var now = 0L
        Remotes.clock = { now += Remotes.QUIET_MS; now }
        val go = holdQueue()
        actions.pickUp(listOf("s1.cbz", "s2.cbz").map { FileClipboard.Item("/net/s1/$it", false) } + item(a) + FileClipboard.Item("/net/s1/s3.cbz", false), move = true)
        actions.paste(dest)
        idleUntil("the move queued") { FileWork.operations.value.size == 2 }
        fake.offline = true
        val before = fake.tries
        go.release()
        idleUntil("the move finished") { finished.size == 2 }
        settle()
        val tried = fake.tries - before
        // Only the first item on the share was tried; the device's went on.
        assertEquals(listOf("a.cbz"), dest.list()!!.toList())
        val failed = finished.last() as FileWork.Outcome.Failed
        assertEquals(1, failed.done)
        assertEquals(4, failed.count)
        assertEquals(
            context.getString(R.string.file_failed_part, context.resources.getQuantityString(R.plurals.moved_part, 4, 1, 4), context.getString(R.string.share_unreachable)),
            ShadowToast.getTextOfLatestToast()
        )
        assertEquals(listOf("s1.cbz", "s2.cbz", "s3.cbz"), FileClipboard.clips.value.single().items.map { it.name })
        // One try, at the first item.
        assertEquals(1, tried)
    }

    @Test
    fun replaceTakesEveryNameTaken() {
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10) { 1 }) }
        val b = File(tmp.root, "b.cbz").apply { writeBytes(ByteArray(20) { 2 }) }
        val dest = tmp.newFolder("Dest")
        File(dest, "a.cbz").writeBytes(ByteArray(3))
        File(dest, "b.cbz").writeBytes(ByteArray(3))
        actions.pickUp(listOf(item(a), item(b)), move = false)
        actions.paste(dest)
        idleUntil("asked about the names taken") { ShadowDialog.getLatestDialog()?.isShowing == true }
        answer(DialogInterface.BUTTON_POSITIVE)
        idleUntil("the paste finished") { finished.isNotEmpty() }
        settle()
        assertEquals(listOf("a.cbz", "b.cbz"), dest.list()!!.sorted())
        assertEquals(10L, File(dest, "a.cbz").length())
        assertEquals(20L, File(dest, "b.cbz").length())
        assertEquals(context.resources.getQuantityString(R.plurals.copied_count, 2, 2), ShadowToast.getTextOfLatestToast())
    }

    /** Pastes into [dest], answering [button] when asked about names taken (after [meanwhile]), and waits for the outcome. */
    private fun pasteInto(dest: File, button: Int? = null, meanwhile: () -> Unit = {}) {
        actions.paste(dest)
        if (button != null) {
            idleUntil("asked about names taken") { ShadowDialog.getLatestDialog()?.isShowing == true }
            meanwhile()
            answer(button)
        }
        idleUntil("the paste finished") { finished.isNotEmpty() }
        settle()
    }

    @Test
    fun aMovePartlyHereLeavesNothingPickedUp() {
        val x = tmp.newFolder("X")
        val y = tmp.newFolder("Y")
        val a = File(x, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val b = File(y, "b.cbz").apply { writeBytes(ByteArray(10)) }
        actions.pickUp(listOf(item(a), item(b)), move = true)
        pasteInto(x)
        assertEquals(listOf("a.cbz", "b.cbz"), x.list()!!.sorted())
        assertTrue(FileClipboard.clips.value.isEmpty())
    }

    @Test
    fun skippingInAMoveLeavesNothingPickedUp() {
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val b = File(tmp.root, "b.cbz").apply { writeBytes(ByteArray(10)) }
        val dest = tmp.newFolder("Dest")
        File(dest, "b.cbz").writeBytes(ByteArray(3))
        actions.pickUp(listOf(item(a), item(b)), move = true)
        pasteInto(dest, DialogInterface.BUTTON_NEGATIVE)
        assertTrue(File(dest, "a.cbz").exists())
        assertTrue(b.exists())
        assertTrue(FileClipboard.clips.value.isEmpty())

        // Skipping the only one: nothing moves, and the pick is done with.
        actions.pickUp(listOf(item(b)), move = true)
        actions.paste(dest)
        idleUntil("asked about the name taken") { ShadowDialog.getLatestDialog()?.isShowing == true }
        answer(DialogInterface.BUTTON_NEGATIVE)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(b.exists())
        assertTrue(FileClipboard.clips.value.isEmpty())
    }

    @Test
    fun aCanceledMoveKeepsPickedUpWhatItNeverReached() {
        val (fake, dir) = share()
        File(dir, "a.cbz").writeBytes(ByteArray(10))
        File(dir, "b.cbz").writeBytes(ByteArray(10))
        val dest = File(dir, "Dest").apply { mkdirs() }
        File(dest, "b.cbz").writeBytes(ByteArray(3))
        actions.pickUp(listOf(FileClipboard.Item("/net/s1/a.cbz", false), FileClipboard.Item("/net/s1/b.cbz", false)), move = true)
        val hold = CountDownLatch(1)
        actions.paste(Remotes.file("/net/s1/Dest"))
        idleUntil("asked about the name taken") { ShadowDialog.getLatestDialog()?.isShowing == true }
        fake.slow = hold
        answer(DialogInterface.BUTTON_NEUTRAL)
        idleUntil("the first move held") { fake.held.get() > 0 }
        FileWork.cancel()
        hold.countDown()
        idleUntil("the move finished") { finished.isNotEmpty() }
        settle()
        assertEquals(FileWork.Outcome.Canceled(1, 2, listOf("/net/s1/a.cbz"), givenBack = 1), finished.single())
        assertTrue(File(dest, "a.cbz").exists())
        assertEquals(listOf("/net/s1/b.cbz"), FileClipboard.clips.value.single().items.map { it.path })
        val res = context.resources
        assertEquals(
            res.getQuantityString(R.plurals.file_canceled_back_part, 1, res.getQuantityString(R.plurals.moved_part, 2, 1, 2), 1),
            ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun aMoveCanceledWhileWaitingIsPickedUpAgain() {
        val go = java.util.concurrent.Semaphore(0)
        val started = java.util.concurrent.Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "held.cbz") {
            started.release()
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        started.acquire()
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val dest = tmp.newFolder("Dest")
        val clip = actions.pickUp(listOf(item(a)), move = true)!!
        actions.paste(dest)
        idleUntil("the move queued") { FileWork.operations.value.size == 2 }
        assertTrue(FileClipboard.clips.value.isEmpty())
        FileWork.cancel(FileWork.operations.value.last().id)
        idleUntil("the move canceled") { finished.any { it is FileWork.Outcome.Canceled } }
        assertEquals(1, (finished.single { it is FileWork.Outcome.Canceled } as FileWork.Outcome.Canceled).givenBack)
        assertEquals(
            context.resources.getQuantityString(R.plurals.file_canceled_back, 1, 1),
            ShadowToast.getTextOfLatestToast()
        )
        val back = FileClipboard.clips.value.single()
        assertEquals(listOf(a.absolutePath), back.items.map { it.path })
        assertTrue(back.move)
        assertTrue(back.id > clip.id)
        assertTrue(a.exists())
        go.release()
        settle()
    }

    @Test
    fun aFailedMoveKeepsPickedUpWhatFailed() {
        val (fake, dir) = share()
        File(dir, "s.cbz").writeBytes(ByteArray(20))
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val b = File(tmp.root, "b.cbz").apply { writeBytes(ByteArray(10)) }
        val dest = tmp.newFolder("Dest")
        File(dest, "a.cbz").writeBytes(ByteArray(3))
        actions.pickUp(listOf(item(a), FileClipboard.Item("/net/s1/s.cbz", false), item(b)), move = true)
        pasteInto(dest, DialogInterface.BUTTON_NEUTRAL) { fake.offline = true }
        assertEquals(listOf("a (2).cbz", "a.cbz", "b.cbz"), dest.list()!!.sorted())
        assertEquals(listOf("/net/s1/s.cbz"), FileClipboard.clips.value.single().items.map { it.path })
    }

    /** True when [root] holds an [android.app.Activity] within [depth] fields, outside the JDK and the platform. */
    private fun holdsActivity(root: Any?, depth: Int, seen: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())): Boolean {
        if (root == null || !seen.add(root)) return false
        if (root is android.app.Activity) return true
        if (depth == 0) return false
        if (root is Iterable<*>) return root.any { holdsActivity(it, depth - 1, seen) }
        val name = root.javaClass.name
        if (name.startsWith("java.") || name.startsWith("android.") || name.startsWith("kotlin.")) return false
        var type: Class<*>? = root.javaClass
        while (type != null && type != Any::class.java) {
            for (field in type.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                field.isAccessible = true
                if (holdsActivity(field.get(root), depth - 1, seen)) return true
            }
            type = type.superclass
        }
        return false
    }

    @Test
    fun queuedWorkHoldsNoScreen() {
        val go = java.util.concurrent.Semaphore(0)
        val started = java.util.concurrent.Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "held.cbz") {
            started.release()
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        started.acquire()
        val a = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        val b = File(tmp.root, "b.cbz").apply { writeBytes(ByteArray(10)) }
        actions.delete(listOf(item(a)))
        answer(DialogInterface.BUTTON_POSITIVE)
        actions.pickUp(listOf(item(b)), move = true)
        actions.paste(tmp.newFolder("Dest"))
        idleUntil("the delete and the move queued") { FileWork.operations.value.size == 3 }
        val waiting = FileWork::class.java.getDeclaredField("waiting").apply { isAccessible = true }.get(FileWork) as Iterable<*>
        assertEquals(2, waiting.count())
        for (op in waiting) assertFalse(holdsActivity(op, 6))
        go.release()
        settle()
    }

    @Test
    fun progressNamesTheItemAndWhichOfHowMany() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val status = FileWork.Status(FileWork.Kind.DELETE, "b.cbz", 0, index = 1, count = 3)
        assertEquals("b.cbz (2 of 3)", FileWorkService.nameOf(context, status))
        assertEquals("b.cbz", FileWorkService.nameOf(context, status.copy(index = 0, count = 1)))
    }
}
