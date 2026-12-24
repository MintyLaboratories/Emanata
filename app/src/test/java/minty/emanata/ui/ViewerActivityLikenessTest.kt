package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.BookId
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.Likeness
import minty.emanata.data.LikenessStore
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.reader.ComicInfo
import minty.emanata.testing.allFilesAccess
import minty.emanata.testing.bookId
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import minty.emanata.testing.mountCard
import minty.emanata.testing.refuseRows
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The likeness a book opened keeps: ComicBookInfo in its comment counts as the ComicInfo a rebuild would give it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityLikenessTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private val controllers = ArrayList<ActivityController<ViewerActivity>>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).resumeMode = ResumeMode.NO
        LikenessStore(context).clear()
    }

    @After
    fun tearDown() {
        controllers.forEach { if (!it.get().isDestroyed) it.pause().stop().destroy() }
    }

    private fun cbz(name: String, comment: String?): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for (i in 0 until 3) {
                zip.putNextEntry(ZipEntry("p%02d.png".format(i)))
                zip.write(byteArrayOf(i.toByte()))
                zip.closeEntry()
            }
            comment?.let { zip.setComment(it) }
        }
        return file
    }

    /** Opens [book] and runs the main looper until everything its open started, its likeness taken too, is done. */
    private fun open(book: File) {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        controllers += controller
        val viewer = controller.get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open and settled", step = { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }) {
            progress.visibility != View.VISIBLE && viewer.openSettled()
        }
    }

    @Test
    fun comicBookInfoInTheCommentMakesTheLikenessItsRebuiltCopyHas() {
        val tagged = cbz("tagged.cbz", """{"appID": "Tagger/1.0", "ComicBookInfo/1.0": {"series": "Night Owls", "issue": "3"}}""")
        open(tagged)
        val row = kept(tagged)
        val rebuilt = Likeness.of(ComicInfo.parse("<ComicInfo><Series>Night Owls</Series><Number>3</Number></ComicInfo>"), listOf("a", "b", "c"), "other.cbz")
        assertTrue(row.likeness.strong)
        assertEquals(rebuilt.print, row.likeness.print)
        // Human text alone names nothing.
        val plain = cbz("plain.cbz", "Scanned by us")
        open(plain)
        assertFalse(kept(plain).likeness.strong)
    }

    /** Opens a copy of a read book last seen at [seen], and returns it with the question whether to carry over. */
    private fun asked(seen: String = "/books/owls old.cbr"): Pair<File, AlertDialog> {
        val copy = cbz("owls.cbz", """{"appID": "Tagger/1.0", "ComicBookInfo/1.0": {"series": "Night Owls", "issue": "4"}}""")
        val old = BookRef(BookId(0x51), seen)
        Library(context).setRead(old, true)
        val info = ComicInfo.parse("<ComicInfo><Series>Night Owls</Series><Number>4</Number></ComicInfo>")
        LikenessStore(context).put(old.id, Likeness.of(info, listOf("a", "b", "c"), "owls old.cbr"), "owls old.cbr")
        open(copy)
        idleUntil("the question") { (ShadowDialog.getLatestDialog() as? AlertDialog)?.isShowing == true }
        return copy to ShadowDialog.getLatestDialog() as AlertDialog
    }

    /** What the question warns of, after what it always says. */
    private fun AlertDialog.warning(): String = findViewById<TextView>(android.R.id.message)!!.text.toString().substringAfter("\n\n", "")

    private fun warned(seen: String): String = asked(seen).second.run { warning().also { dismiss() } }

    @Test
    fun whatIsKeptIsCarriedOverThoughTheReaderClosesAtOnce() {
        val (copy, question) = asked()
        assertEquals("", question.warning())
        controllers.last().closeRightAfter { question.getButton(DialogInterface.BUTTON_POSITIVE).performClick() }
        awaitLeftoverWork()
        assertTrue(Library(context).isRead(bookId(copy)))
    }

    @Test
    fun withoutAccessToStorageItSaysTheOtherBookCannotBeCheckedFor() {
        allFilesAccess(context, given = false)
        assertEquals("Emanata can't check whether that book is still there; this one may be another book of the same name.", warned("/books/owls old.cbr"))
    }

    @Test
    fun aBookSeenWhereItWasIsSaidToBeStillThere() {
        val other = File(tmp.root, "owls old.cbr").apply { writeBytes(ByteArray(10)) }
        // Seen, whatever access there is.
        allFilesAccess(context, given = false)
        assertEquals("That book is still there, so this one may be another book of the same name.", warned(other.absolutePath))
    }

    @Test
    fun aBookOnADriveNotThereCannotBeCheckedFor() =
        assertEquals(context.getString(R.string.carry_over_cannot_check), warned("/storage/1234-ABCD/owls old.cbr"))

    @Test
    fun aBookGoneFromADriveThatIsThereIsNotWarnedOf() {
        mountCard(context, "/storage/1234-ABCD")
        assertEquals("", warned("/storage/1234-ABCD/owls old.cbr"))
    }

    /** The likeness kept for [book], once it is. */
    private fun kept(book: File): LikenessStore.Row {
        val id = bookId(book)
        idleUntil("the likeness of ${book.name} kept") { LikenessStore(context).get(id) != null }
        return LikenessStore(context).get(id)!!
    }

    @Test
    fun aBookOpensThoughItsLikenessCannotBeStored() {
        refuseRows(context, "likeness.db", "likeness")
        val book = cbz("book.cbz", null)
        val failed = CopyOnWriteArrayList<Throwable>()
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> failed += e }
        try {
            open(book)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(handler)
        }
        assertEquals(emptyList<Throwable>(), failed)
        assertFalse(controllers.last().get().isFinishing)
    }
}
