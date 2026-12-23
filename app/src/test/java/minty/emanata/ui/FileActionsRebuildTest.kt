package minty.emanata.ui

import android.app.Application
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.compact.UpscaleStopped
import minty.emanata.compact.UpscaleStopped.Why
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.FileWork
import minty.emanata.testing.idleUntil
import minty.emanata.util.FileUtils
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.IOException

/** What a rebuild tells once it ends: the bytes saved and the pages re-encoded, also when it failed or was canceled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileActionsRebuildTest {
    private lateinit var context: Application
    private lateinit var controller: ActivityController<AboutActivity>

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("ui", 0).edit().clear().commit()
        FileWork.reset()
        controller = Robolectric.buildActivity(AboutActivity::class.java).create()
        FileActions(controller.get(), Library(context), Prefs(context), { "Device" }, {}, {})
        controller.start().resume()
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
    }

    private fun settle() = idleUntil("every operation done") { FileWork.operations.value.isEmpty() }

    private fun message(dialog: AlertDialog) = dialog.findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()

    private fun reencoded(text: String, pages: Int) = context.resources.getQuantityString(R.plurals.rebuild_reencoded, pages, text, pages)

    @Test
    fun pagesReencodedAreCountedNeverListed() {
        val summary = FileWork.Summary(0, reencoded = mapOf("Book A.cbz" to listOf("3.webp", "7.webp"), "Book B.cbz" to listOf("1.webp")))
        FileWork.start(FileWork.Kind.COMPATIBLE, "Book A.cbz", 2) { FileWork.Outcome.Done("/x/Book B.cbz", count = 2, summary = summary) }
        settle()
        assertEquals(reencoded(context.resources.getQuantityString(R.plurals.compatible_count, 2, 2), 3), ShadowToast.getTextOfLatestToast())
        assertNull(ShadowDialog.getLatestDialog())
        assertFalse(ShadowToast.getTextOfLatestToast().contains("90"))
    }

    @Test
    fun pagesReencodedAreCountedWhenAnotherBookFails() {
        val summary = FileWork.Summary(0, reencoded = mapOf("Book A.cbz" to listOf("3.webp", "7.webp")))
        FileWork.start(FileWork.Kind.COMPATIBLE, "Book A.cbz", 2) { FileWork.Outcome.Failed(IOException("broken"), 1, 2, summary = summary) }
        settle()
        val part = reencoded(context.resources.getQuantityString(R.plurals.compatible_part, 2, 1, 2), 2)
        assertEquals(context.getString(R.string.file_failed_part, part, context.getString(R.string.file_not_done)), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun pagesReencodedAreCountedWhenCanceled() {
        val summary = FileWork.Summary(0, reencoded = mapOf("Book A.cbz" to listOf("2.webp")))
        FileWork.start(FileWork.Kind.COMPATIBLE, "Book A.cbz", 3) { FileWork.Outcome.Canceled(1, 3, summary = summary) }
        settle()
        val part = reencoded(context.resources.getQuantityString(R.plurals.compatible_part, 3, 1, 3), 1)
        assertEquals(context.getString(R.string.file_canceled_part, part), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun pagesNotConvertedAreCountedAndListed() {
        val summary = FileWork.Summary(0, failed = mapOf("Book A.cbz" to listOf("4.jxl")))
        FileWork.start(FileWork.Kind.COMPATIBLE, "Book A.cbz", 1) { FileWork.Outcome.Done("/x/Book A.cbz", count = 1, summary = summary) }
        settle()
        val made = context.resources.getQuantityString(R.plurals.compatible_count, 1, 1)
        assertEquals(context.resources.getQuantityString(R.plurals.rebuild_failed_pages, 1, made, 1), ShadowToast.getTextOfLatestToast())
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(message(dialog).startsWith(context.getString(R.string.unconverted_compact)))
        assertTrue(message(dialog).contains(context.getString(R.string.reencoded_book, "Book A.cbz", "4.jxl")))
    }

    /** What an Upscale run ending with [outcome] says. */
    private fun upscaled(outcome: FileWork.Outcome): String {
        FileWork.start(FileWork.Kind.UPSCALE, "Book A.cbz", 2) { outcome }
        settle()
        return ShadowToast.getTextOfLatestToast().orEmpty()
    }

    @Test
    fun anUpscaleTellsItsBooksAndListsThePagesNotEnlarged() {
        fun done(count: Int, summary: FileWork.Summary) = FileWork.Outcome.Done(null, count = count, summary = summary)
        assertEquals("Upscaled 2 books", upscaled(done(2, FileWork.Summary(-5))))
        assertEquals("Already upscaled: 2 books left as they were", upscaled(done(0, FileWork.Summary(0, unchanged = 2, already = 2))))
        assertEquals("No page to upscale", upscaled(done(0, FileWork.Summary(0, unchanged = 2, already = 1))))
        assertNull(ShadowDialog.getLatestDialog())
        val kept = mapOf("Book A (upscaled).cbz" to listOf("4.png", "9.png"))
        assertEquals("Upscaled 1 book; 2 pages not enlarged", upscaled(done(1, FileWork.Summary(0, failed = kept))))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(message(dialog).startsWith(context.getString(R.string.unenlarged_message)))
        assertTrue(message(dialog).contains("4.png, 9.png"))
        assertEquals("2 pages can't be enlarged; nothing changed", upscaled(done(0, FileWork.Summary(0, unchanged = 1, failed = kept))))
        // Those that failed are told apart from those left out by rule.
        upscaled(done(1, FileWork.Summary(0, failed = kept, broken = mapOf("Book A (upscaled).cbz" to listOf("9.png")))))
        val (ruled, broken) = message(ShadowDialog.getLatestDialog() as AlertDialog).split(context.getString(R.string.unenlarged_broken))
        assertTrue(ruled, ruled.startsWith(context.getString(R.string.unenlarged_message)) && "4.png" in ruled && "9.png" !in ruled)
        assertTrue(broken, "9.png" in broken && "4.png" !in broken)
    }

    @Test
    fun anUpscaleThatStopsSaysWhyInADialogThatStays() {
        fun dialog(outcome: FileWork.Outcome): String {
            upscaled(outcome)
            return message(ShadowDialog.getLatestDialog() as AlertDialog)
        }
        val said = Why.entries.map { why -> dialog(FileWork.Outcome.Failed(UpscaleStopped(why, "Book A.cbz"), 0, 1)) }
        assertEquals(said.size, said.toSet().size)
        assertEquals(context.getString(R.string.file_failed, context.getString(R.string.upscale_model_failed, "Book A.cbz")), said[0])
        assertNull("no passing note", ShadowToast.getLatestToast())
        // Several: each book given up, then the pages of those done.
        val first = UpscaleStopped(Why.MODEL_FAILED, "A.cbz")
        val summary = FileWork.Summary(
            0, failed = mapOf("C.cbz" to listOf("7.png")), broken = mapOf("C.cbz" to listOf("7.png")), stopped = listOf(first, UpscaleStopped(Why.NOT_ENCODED, "B.cbz"))
        )
        val all = dialog(FileWork.Outcome.Failed(first, 1, 3, summary = summary)).split("\n\n")
        assertTrue(all[0], all[0].startsWith("Upscaled 1 of 3 books") && "A.cbz" in all[0])
        assertEquals(context.getString(R.string.upscale_not_encoded, "B.cbz"), all[1])
        assertEquals(context.getString(R.string.unenlarged_broken), all[2])
        assertEquals("C.cbz: 7.png", all[3])
        // Where new files went comes before the reason's closing period.
        val placed = dialog(FileWork.Outcome.Failed(first, 0, 1, summary = FileWork.Summary(0, originalsKept = listOf("Z.cbz"))))
        assertTrue(placed, placed.endsWith("pick another model; couldn't delete Z.cbz, so it's still there beside its new file."))
        // One of a few words ends with a period beside others, not alone.
        val short = UpscaleStopped(Why.MODEL_MISSING, "A.cbz")
        val two = FileWork.Summary(0, stopped = listOf(short, UpscaleStopped(Why.NO_UPSCALER, "B.cbz")))
        assertEquals(
            listOf("Couldn't finish: An AI model isn't downloaded.", "No AI model that enlarges is chosen."),
            dialog(FileWork.Outcome.Failed(short, 0, 2, summary = two)).split("\n\n")
        )
        assertEquals("Couldn't finish: An AI model isn't downloaded", dialog(FileWork.Outcome.Failed(short, 0, 1)))
        assertEquals(
            context.getString(R.string.file_canceled_part, "Upscaled 1 of 3 books"),
            upscaled(FileWork.Outcome.Canceled(1, 3, summary = FileWork.Summary(0)))
        )
    }

    @Test
    fun aBookHoldingArchivesIsSaidSo() {
        FileWork.start(FileWork.Kind.COMPACT, "Box.cbz", 1) { FileWork.Outcome.Done(null, count = 0, summary = FileWork.Summary(0, unchanged = 1, nested = 1)) }
        settle()
        assertEquals(context.resources.getQuantityString(R.plurals.rebuild_nested, 1, 1), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun bytesSavedAreToldWhenCompactIsCanceled() {
        val saved = 5L * 1024 * 1024
        FileWork.start(FileWork.Kind.COMPACT, "Book A.cbz", 3) { FileWork.Outcome.Canceled(2, 3, summary = FileWork.Summary(saved)) }
        settle()
        val part = context.resources.getQuantityString(R.plurals.compacted_part, 3, 2, 3)
        val text = context.getString(R.string.rebuild_saved, part, FileUtils.formatSize(context, saved))
        assertEquals(context.getString(R.string.file_canceled_part, text), ShadowToast.getTextOfLatestToast())
    }

    private fun infoKept(text: String, books: List<String>) =
        context.resources.getQuantityString(R.plurals.rebuild_info_kept, books.size, text, books.size, books.joinToString(", "))

    @Test
    fun aComicInfoKeptAsItWasIsNamed() {
        val kept = listOf("Book A.cbz", "Book B.cbz")
        FileWork.start(FileWork.Kind.REPACK, "Book A.cbz", 2) { FileWork.Outcome.Done("/x/Book B.cbz", count = 2, summary = FileWork.Summary(0, infoKept = kept)) }
        settle()
        assertEquals(infoKept(context.resources.getQuantityString(R.plurals.repacked_count, 2, 2), kept), ShadowToast.getTextOfLatestToast())
        FileWork.start(FileWork.Kind.PACK, "Folder", 1) { FileWork.Outcome.Done("/x/Folder.cbz", count = 1, summary = FileWork.Summary(0, infoKept = listOf("Folder.cbz"))) }
        settle()
        assertEquals(infoKept(context.resources.getQuantityString(R.plurals.packed_count, 1, 1), listOf("Folder.cbz")), ShadowToast.getTextOfLatestToast())
        FileWork.start(FileWork.Kind.COMPATIBLE, "Book A.cbz", 2) { FileWork.Outcome.Failed(IOException("broken"), 1, 2, summary = FileWork.Summary(0, infoKept = listOf("Book A.cbz"))) }
        settle()
        val part = infoKept(context.resources.getQuantityString(R.plurals.compatible_part, 2, 1, 2), listOf("Book A.cbz"))
        assertEquals(context.getString(R.string.file_failed_part, part, context.getString(R.string.file_not_done)), ShadowToast.getTextOfLatestToast())
    }
}
