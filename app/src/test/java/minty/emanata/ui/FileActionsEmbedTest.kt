package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.DialogInterface
import android.os.Bundle
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.checkbox.MaterialCheckBox
import minty.emanata.R
import minty.emanata.data.BookFacts
import minty.emanata.data.BookFactsCache
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReaderLayout
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileWork
import minty.emanata.meta.BookMetadata
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.DirectionDetection
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Fixtures.entry
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.zip.ZipFile

/** "Embed metadata" in the Convert sheets, and the Embed dialog it reviews in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileActionsEmbedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var controller: ActivityController<AboutActivity>
    private lateinit var library: Library
    private lateinit var prefs: Prefs
    private lateinit var actions: FileActions

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("ui", 0).edit().clear().commit()
        context.getSharedPreferences("library", 0).edit().clear().commit()
        FileWork.reset()
        library = Library(context)
        prefs = Prefs(context)
        controller = Robolectric.buildActivity(AboutActivity::class.java).create()
        actions = FileActions(controller.get(), library, prefs, { "Device" }, {}, {})
        controller.start().resume()
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
    }

    /** A CBZ of three pages, its bytes told apart by [seed]. */
    private fun book(name: String, seed: Int): File = File(tmp.root, name).apply {
        writeBytes(Fixtures.zipBytes(*Array(3) { entry("0${it + 1}.jpg", ByteArray(500) { b -> (b + seed * 7 + it).toByte() }) }))
    }

    private fun latest() = ShadowDialog.getLatestDialog() as AlertDialog

    private fun settle() = idleUntil("every operation done") { FileWork.operations.value.isEmpty() }

    private fun AlertDialog.box() = findViewById<MaterialCheckBox>(R.id.convert_embed)!!

    private fun AlertDialog.confirm() {
        getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    /** Opens the Embed dialog from [sheet] and waits for its book [index] (from 1) of [count]. */
    private fun review(sheet: AlertDialog): AlertDialog {
        sheet.findViewById<View>(R.id.convert_embed_review)!!.performClick()
        return awaitEmbed(sheet)
    }

    private fun awaitEmbed(after: AlertDialog): AlertDialog {
        idleUntil("the Embed dialog shown") { ShadowDialog.getLatestDialog().let { it !== after && it?.isShowing == true && it.findViewById<View>(R.id.embed_direction) != null } }
        return latest()
    }

    /** The ComicInfo.xml of the file repacked beside [book]; null when it has none. */
    private fun repackedInfo(book: File): ComicInfo? {
        val out = File(tmp.root, "${book.nameWithoutExtension} (repacked).cbz")
        assertTrue(out.name, out.exists())
        return ZipFile(out).use { z -> z.getEntry("ComicInfo.xml")?.let { ComicInfo.parse(z.getInputStream(it).readBytes()) } }
    }

    private fun detected(book: File, dir: ReadingDirection) =
        BookFactsCache(context).put(bookId(book), BookFacts(3, 0, DirectionDetection.Detected(dir, DirectionDetection.Source.COVER)))

    @Test
    fun theBoxStartsAsLastConfirmedInAnySheet() {
        val a = book("A.cbz", 1)
        val folder = File(tmp.root, "Pages").apply { mkdirs(); File(this, "01.jpg").writeBytes(ByteArray(500)) }
        actions.rebuild(listOf(a.absolutePath), FileJobs.Rebuild.REPACK)
        val sheet = latest()
        assertFalse(sheet.box().isChecked)
        assertEquals(View.VISIBLE, sheet.findViewById<View>(R.id.convert_embed_review)!!.visibility)
        sheet.box().isChecked = true
        sheet.confirm()
        settle()
        // Confirmed in Repack: Compact starts checked; unchecked there but canceled, Pack still starts checked.
        actions.rebuild(listOf(a.absolutePath), FileJobs.Rebuild.COMPACT)
        val compact = latest()
        assertTrue(compact.box().isChecked)
        compact.box().isChecked = false
        compact.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        actions.pack(listOf(folder), compacted = false)
        val pack = latest()
        assertTrue(pack.box().isChecked)
        // Unchecked and confirmed in Pack: Repack starts unchecked.
        pack.box().isChecked = false
        pack.confirm()
        idleUntil("the folder packed") { File(tmp.root, "Pages.cbz").exists() && FileWork.operations.value.isEmpty() }
        actions.rebuild(listOf(a.absolutePath), FileJobs.Rebuild.REPACK)
        assertFalse(latest().box().isChecked)
    }

    @Test
    fun uncheckedNothingIsEmbedded() {
        val a = book("A.cbz", 2)
        library.setBookLayout(ref(a), FolderLayout.Frozen(ReaderLayout(dir = ReaderLayout.DIR_RTL)))
        actions.rebuild(listOf(a.absolutePath), FileJobs.Rebuild.REPACK)
        latest().confirm()
        settle()
        assertNull(repackedInfo(a))
    }

    /** A CBZ of three pages whose ComicInfo.xml carries another tool's page types. */
    private fun tagged(name: String, seed: Int): File = File(tmp.root, name).apply {
        val info = """<?xml version="1.0" encoding="utf-8"?>
<ComicInfo>
  <Pages>
    <Page Image="0" Type="FrontCover" Key="01.jpg" />
    <Page Image="1" Type="Story  Preview" Key="02.jpg" Bookmark="Ch" />
    <Page Image="2" Key="03.jpg" />
  </Pages>
</ComicInfo>
""".toByteArray()
        val pages = Array(3) { entry("0${it + 1}.jpg", ByteArray(500) { b -> (b + seed * 7 + it).toByte() }) }
        writeBytes(Fixtures.zipBytes(*pages, entry("ComicInfo.xml", info)))
    }

    @Test
    fun aThumbnailLeavesOtherToolsPageTypesAsTheyWereAndGoesOnlyInEmanatasElement() {
        val types = listOf("FrontCover", "Story  Preview", null)
        val plain = tagged("A.cbz", 5)
        val embedded = tagged("B.cbz", 6)
        for (book in listOf(plain, embedded)) library.setCoverPage(ref(book), 2)
        actions.rebuild(listOf(plain.absolutePath), FileJobs.Rebuild.REPACK)
        latest().confirm()
        settle()
        val kept = repackedInfo(plain)!!
        assertEquals(types, kept.pages.map { it.attribute("Type") })
        assertNull(kept.emanata)
        prefs.embedMetadata = true
        actions.rebuild(listOf(embedded.absolutePath), FileJobs.Rebuild.REPACK)
        latest().confirm()
        settle()
        val written = repackedInfo(embedded)!!
        assertEquals(types, written.pages.map { it.attribute("Type") })
        assertEquals("03.jpg", written.emanata!!.cover)
    }

    @Test
    fun unreviewedTheUsersChoicesGoInAndWhatWasDetectedUnvetted() {
        val a = book("A.cbz", 3)
        val b = book("B.cbz", 4)
        library.setBookLayout(ref(a), FolderLayout.Frozen(ReaderLayout(dir = ReaderLayout.DIR_RTL)))
        library.setCoverPage(ref(a), 1)
        detected(b, ReadingDirection.RTL)
        prefs.embedMetadata = true
        actions.rebuild(listOf(a.absolutePath, b.absolutePath), FileJobs.Rebuild.REPACK)
        latest().confirm()
        settle()
        val chosen = repackedInfo(a)!!
        assertEquals(ComicInfo.Manga.YES_RTL, chosen.manga)
        assertEquals(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK, vetted = true), chosen.emanata!!.direction)
        assertEquals("02.jpg", chosen.emanata!!.cover)
        assertEquals(listOf<String?>(null, null, null), chosen.pages.map { it.type })
        assertTrue(chosen.emanata!!.pages != null)
        val found = repackedInfo(b)!!
        // Detected only: in Emanata's data, unvetted, and not in the standard field.
        assertEquals(ComicInfo.Manga.UNKNOWN, found.manga)
        assertEquals(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.DETECTED, vetted = false), found.emanata!!.direction)
    }

    @Test
    fun reviewedValuesAreConfirmedSoVetted() {
        val a = book("A.cbz", 5)
        detected(a, ReadingDirection.RTL)
        actions.rebuild(listOf(a.absolutePath), FileJobs.Rebuild.REPACK)
        val sheet = latest()
        val embed = review(sheet)
        // Pre-filled with the best value, saying where it comes from.
        assertEquals(R.id.embed_rtl, embed.findViewById<RadioGroup>(R.id.embed_direction)!!.checkedRadioButtonId)
        val from = context.getString(R.string.embed_source_detected, context.getString(R.string.direction_from_cover))
        assertEquals(
            context.getString(R.string.direction_info, context.getString(R.string.reading_rtl), from),
            embed.findViewById<TextView>(R.id.embed_direction_source)!!.text.toString()
        )
        assertEquals(View.GONE, embed.findViewById<View>(R.id.embed_cover)!!.visibility)
        assertEquals(View.GONE, embed.findViewById<View>(R.id.embed_rest)!!.visibility)
        assertEquals(context.getString(R.string.embed_title), embed.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        embed.confirm()
        // Confirmed: the box is checked, the sheet still open beneath.
        assertTrue(sheet.box().isChecked)
        assertTrue(sheet.isShowing)
        sheet.confirm()
        settle()
        val info = repackedInfo(a)!!
        assertEquals(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.DETECTED, vetted = true), info.emanata!!.direction)
        assertEquals(ComicInfo.Manga.YES_RTL, info.manga)
    }

    @Test
    fun theRestTakeTheAnswersGiven() {
        val a = book("A.cbz", 6)
        val b = book("B.cbz", 7)
        val c = book("C.cbz", 8)
        detected(a, ReadingDirection.RTL)
        actions.rebuild(listOf(a.absolutePath, b.absolutePath, c.absolutePath), FileJobs.Rebuild.REPACK)
        val sheet = latest()
        val first = review(sheet)
        assertEquals(context.getString(R.string.embed_title_of, 1, 3), first.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        first.confirm()
        // The next book in turn: nothing set or detected for it.
        val second = awaitEmbed(first)
        assertNotSame(first, second)
        assertEquals(R.id.embed_none, second.findViewById<RadioGroup>(R.id.embed_direction)!!.checkedRadioButtonId)
        assertEquals(context.getString(R.string.embed_source_none), second.findViewById<TextView>(R.id.embed_direction_source)!!.text.toString())
        second.findViewById<RadioButton>(R.id.embed_ltr)!!.performClick()
        second.findViewById<MaterialCheckBox>(R.id.embed_rest)!!.isChecked = true
        second.confirm()
        idleUntil("the box checked") { sheet.box().isChecked }
        assertTrue(sheet.isShowing)
        sheet.confirm()
        settle()
        val ltr = BookMetadata.Direction(ReadingDirection.LTR, BookMetadata.From.BOOK, vetted = true)
        assertEquals(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.DETECTED, vetted = true), repackedInfo(a)!!.emanata!!.direction)
        assertEquals(ltr, repackedInfo(b)!!.emanata!!.direction)
        assertEquals(ltr, repackedInfo(c)!!.emanata!!.direction)
        assertEquals(ComicInfo.Manga.NO, repackedInfo(c)!!.manga)
    }

    @Test
    fun theRestKeepWhatWasDetectedUnvettedWhenNoneWasPicked() {
        val a = book("A.cbz", 11)
        val b = book("B.cbz", 12)
        val c = book("C.cbz", 13)
        detected(b, ReadingDirection.RTL)
        detected(c, ReadingDirection.RTL)
        actions.rebuild(listOf(a.absolutePath, b.absolutePath, c.absolutePath), FileJobs.Rebuild.REPACK)
        val sheet = latest()
        val first = review(sheet)
        assertEquals(R.id.embed_none, first.findViewById<RadioGroup>(R.id.embed_direction)!!.checkedRadioButtonId)
        first.findViewById<MaterialCheckBox>(R.id.embed_rest)!!.isChecked = true
        first.confirm()
        idleUntil("the box checked") { sheet.box().isChecked }
        sheet.confirm()
        settle()
        assertNull(repackedInfo(a)?.emanata?.direction)
        // Never seen: detected stays a guess, not the standard field.
        for (book in listOf(b, c)) {
            val info = repackedInfo(book)!!
            assertEquals(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.DETECTED, vetted = false), info.emanata!!.direction)
            assertEquals(ComicInfo.Manga.UNKNOWN, info.manga)
        }
    }

    @Test
    fun packingEmbedsTheFoldersDirection() {
        val dir = File(tmp.root, "Loose").apply { mkdirs() }
        repeat(2) { File(dir, "0$it.jpg").writeBytes(ByteArray(300) { b -> (b + it).toByte() }) }
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction(ReaderLayout.DIR_RTL))
        actions.pack(listOf(dir), compacted = false)
        val sheet = latest()
        assertEquals(View.GONE, sheet.findViewById<View>(R.id.compact_in_place)!!.visibility)
        sheet.box().isChecked = true
        sheet.confirm()
        settle()
        val packed = File(tmp.root, "Loose.cbz")
        idleUntil("the folder packed") { packed.exists() && !dir.exists() }
        val info = ZipFile(packed).use { z -> ComicInfo.parse(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()) }
        assertEquals(ComicInfo.Manga.YES_RTL, info.manga)
        assertEquals(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK, vetted = true), info.emanata!!.direction)
    }

    @Test
    fun aFolderReviewedSaysWhoseDirectionItIs() {
        val parent = File(tmp.root, "Series").apply { mkdirs() }
        val dir = File(parent, "Loose").apply { mkdirs() }
        File(dir, "01.jpg").writeBytes(ByteArray(300) { 3 })
        prefs.perSeries = true
        library.setFolderLayout(parent.absolutePath, FolderLayout.Direction(ReaderLayout.DIR_RTL))
        actions.pack(listOf(dir), compacted = false)
        val sheet = latest()
        val embed = review(sheet)
        val source = context.getString(R.string.direction_info, context.getString(R.string.reading_rtl), context.getString(R.string.embed_source_parent))
        assertEquals(source, embed.findViewById<TextView>(R.id.embed_direction_source)!!.text.toString())
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction(ReaderLayout.DIR_LTR))
        embed.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        val again = review(sheet)
        val own = context.getString(R.string.direction_info, context.getString(R.string.reading_ltr), context.getString(R.string.direction_source_folder))
        assertEquals(own, again.findViewById<TextView>(R.id.embed_direction_source)!!.text.toString())
    }

    @Test
    fun theCoverAndSpreadsGoOnlyWhenKeptAndConvertedFieldsShow() {
        val a = File(tmp.root, "A.cbz")
        java.util.zip.ZipOutputStream(a.outputStream()).use { zip ->
            repeat(3) {
                zip.putNextEntry(java.util.zip.ZipEntry("0${it + 1}.jpg"))
                zip.write(ByteArray(400) { b -> (b * 3 + it).toByte() })
                zip.closeEntry()
            }
            zip.setComment("""{"ComicBookInfo/1.0": {"series": "From CBI", "issue": "4"}}""")
        }
        library.setCoverPage(ref(a), 2)
        library.setSpreadOverrides(ref(a), minty.emanata.data.SpreadOverrides(alone = setOf(0), paired = setOf(1)))
        actions.rebuild(listOf(a.absolutePath), FileJobs.Rebuild.REPACK)
        val sheet = latest()
        val embed = review(sheet)
        val cover = embed.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.embed_cover)!!
        assertEquals(context.getString(R.string.embed_cover, 3), cover.text.toString())
        val spreads = embed.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.embed_spreads)!!
        val res = context.resources
        val parts = res.getQuantityString(R.plurals.embed_spreads_alone, 1, 1) + ", " + res.getQuantityString(R.plurals.embed_spreads_paired, 1, 1)
        assertEquals(context.getString(R.string.embed_spreads, parts), spreads.text.toString())
        val fields = embed.findViewById<TextView>(R.id.embed_fields)!!
        assertEquals(View.VISIBLE, fields.visibility)
        assertTrue(fields.text.toString(), fields.text.toString().endsWith(context.getString(R.string.embed_field, "Series", "From CBI") + "\n" + context.getString(R.string.embed_field, "Number", "4")))
        cover.isChecked = false
        embed.confirm()
        sheet.confirm()
        settle()
        val data = repackedInfo(a)!!.emanata!!
        assertNull(data.cover)
        assertEquals(setOf("01.jpg"), data.alone)
        assertEquals(listOf("02.jpg" to "03.jpg"), data.pairs)
    }

    /** The Embed dialog once shown, the menu item's first. */
    private fun awaitFirstEmbed(): AlertDialog {
        idleUntil("the Embed dialog shown") { ShadowDialog.getLatestDialog().let { it?.isShowing == true && it.findViewById<View>(R.id.embed_direction) != null } }
        return latest()
    }

    @Test
    fun theMenuItemWritesAZipBookInPlaceOnceConfirmed() {
        val a = book("A.cbz", 1)
        val b = book("B.cbz", 2)
        val untouched = b.readBytes()
        actions.embed(listOf(a.absolutePath, b.absolutePath))
        val first = awaitFirstEmbed()
        first.findViewById<RadioButton>(R.id.embed_rtl)!!.isChecked = true
        first.confirm()
        // The second is canceled: only the one confirmed is written.
        val second = awaitEmbed(first)
        second.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        settle()
        assertEquals(listOf("A.cbz", "B.cbz"), tmp.root.list()!!.sorted())
        val info = ZipFile(a).use { z -> ComicInfo.parse(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()) }!!
        assertEquals(ComicInfo.Manga.YES_RTL, info.manga)
        assertEquals(BookMetadata.From.BOOK, info.emanata!!.direction!!.from)
        assertTrue(untouched.contentEquals(b.readBytes()))
    }

    /** Turns the device: the screen and its actions are made anew. */
    private fun turn() {
        val making = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                actions = FileActions(activity as AboutActivity, library, prefs, { "Device" }, {}, {})
            }

            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        context.registerActivityLifecycleCallbacks(making)
        controller.recreate()
        context.unregisterActivityLifecycleCallbacks(making)
    }

    private fun titleOf(dialog: AlertDialog) = dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString()

    private fun directionIn(book: File) = ZipFile(book).use { z -> z.getEntry("ComicInfo.xml")?.let { ComicInfo.parse(z.getInputStream(it).readBytes()) } }?.emanata?.direction

    @Test
    fun aReviewGoesOnAfterARotationWithTheAnswersGiven() {
        val books = (1..4).map { book("$it.cbz", 20 + it) }
        actions.embed(books.map { it.absolutePath })
        val first = awaitFirstEmbed()
        first.findViewById<RadioButton>(R.id.embed_rtl)!!.isChecked = true
        first.confirm()
        val second = awaitEmbed(first)
        turn()
        var confirmed = 0
        actions.resumeEmbed { confirmed++ }
        val again = awaitEmbed(second)
        assertEquals(context.getString(R.string.embed_title_of, 2, 4), titleOf(again))
        again.findViewById<RadioButton>(R.id.embed_ltr)!!.isChecked = true
        again.findViewById<MaterialCheckBox>(R.id.embed_rest)!!.isChecked = true
        // Turned once more as the rest are read.
        again.confirm()
        turn()
        actions.resumeEmbed { confirmed++ }
        idleUntil("the books written") { confirmed == 1 && FileWork.operations.value.isEmpty() }
        val (rtl, ltr) = listOf(ReadingDirection.RTL, ReadingDirection.LTR).map { BookMetadata.Direction(it, BookMetadata.From.BOOK, vetted = true) }
        assertEquals(listOf(rtl, ltr, ltr, ltr), books.map(::directionIn))
        // Answered: nothing is left to go on with.
        turn()
        actions.resumeEmbed { confirmed++ }
        assertNull(EmbedReviews.of(controller.get()).embedding)
        assertEquals(1, confirmed)
    }

    @Test
    fun aConvertSheetsAnswersComeBackWithTheNextSheetOfTheSameBooks() {
        val books = (1..3).map { book("$it.cbz", 30 + it) }
        val paths = books.map { it.absolutePath }
        actions.rebuild(paths, FileJobs.Rebuild.REPACK)
        val first = review(latest())
        first.findViewById<RadioButton>(R.id.embed_rtl)!!.isChecked = true
        first.confirm()
        awaitEmbed(first)
        turn()
        actions.rebuild(paths, FileJobs.Rebuild.REPACK)
        val sheet = latest()
        assertTrue(sheet.box().isChecked)
        val second = review(sheet)
        assertEquals(context.getString(R.string.embed_title_of, 2, 3), titleOf(second))
        second.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        sheet.confirm()
        settle()
        assertEquals(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK, vetted = true), repackedInfo(books[0])!!.emanata!!.direction)
        assertNull(repackedInfo(books[1])?.emanata?.direction)
    }

    @Test
    fun aChoiceMadeAfterTheRotationEndsAConvertSheetsAnswers() {
        val changes = listOf<(File) -> Unit>(
            { library.setBookLayout(ref(it), FolderLayout.Frozen(ReaderLayout(dir = ReaderLayout.DIR_LTR))) },
            { library.setCoverPage(ref(it), 2) }
        )
        val offered = changes.mapIndexed { n, change ->
            val books = (1..2).map { book("$n$it.cbz", 50 + 2 * n + it) }
            val paths = books.map { it.absolutePath }
            actions.rebuild(paths, FileJobs.Rebuild.REPACK)
            val first = review(latest())
            first.findViewById<RadioButton>(R.id.embed_rtl)!!.isChecked = true
            first.confirm()
            awaitEmbed(first)
            turn()
            change(books[0])
            actions.rebuild(paths, FileJobs.Rebuild.REPACK)
            val sheet = latest()
            assertFalse(sheet.box().isChecked)
            val again = review(sheet)
            assertEquals(context.getString(R.string.embed_title_of, 1, 2), titleOf(again))
            again.findViewById<RadioGroup>(R.id.embed_direction)!!.checkedRadioButtonId to again.findViewById<View>(R.id.embed_cover)!!.visibility
        }
        assertEquals(listOf(R.id.embed_ltr to View.GONE, R.id.embed_none to View.VISIBLE), offered)
    }

    @Test
    fun aConvertSheetCanceledForgetsItsAnswers() {
        val paths = (1..2).map { book("$it.cbz", 40 + it).absolutePath }
        actions.rebuild(paths, FileJobs.Rebuild.REPACK)
        val sheet = latest()
        val first = review(sheet)
        first.confirm()
        awaitEmbed(first).getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idleUntil("the box checked") { sheet.box().isChecked }
        sheet.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idleUntil("the sheet closed") { !sheet.isShowing }
        actions.rebuild(paths, FileJobs.Rebuild.REPACK)
        assertFalse(latest().box().isChecked)
        assertEquals(context.getString(R.string.embed_title_of, 1, 2), titleOf(review(latest())))
    }

    @Test
    fun otherFormatsArePointedToRepack() {
        val rar = File(tmp.root, "C.cbr").apply { writeBytes(Fixtures.rar5Bytes(entry("01.jpg", ByteArray(300) { 4 }))) }
        actions.embed(listOf(rar.absolutePath))
        val pointer = latest()
        assertEquals(context.getString(R.string.embed_repack_title), pointer.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        pointer.confirm()
        val sheet = latest()
        assertNotSame(pointer, sheet)
        assertEquals(context.getString(R.string.repack_title_one, "C.cbr"), sheet.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        assertEquals(View.VISIBLE, sheet.box().visibility)
    }
}
