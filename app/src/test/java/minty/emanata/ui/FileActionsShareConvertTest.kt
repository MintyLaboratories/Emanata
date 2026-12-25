package minty.emanata.ui

import android.app.Application
import android.os.Environment
import android.os.Looper
import android.text.format.Formatter
import android.view.View
import android.widget.RadioButton
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.materialswitch.MaterialSwitch
import minty.emanata.R
import minty.emanata.catalog.CatalogBook
import minty.emanata.catalog.CatalogFolder
import minty.emanata.catalog.CatalogFs
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.CatalogStore
import minty.emanata.catalog.FakeCatalog
import minty.emanata.catalog.Follows
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.ConvertRates
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.net.AesGcmBox
import minty.emanata.net.DocTree
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.FakeWeb
import minty.emanata.net.Metered
import minty.emanata.net.MeteredStart
import minty.emanata.net.RemoteCache
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFs
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Fixtures.entry
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/** The Convert sheet for books on shares: Write back, what it does to In place and the time, a metered connection, and where new files went. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileActionsShareConvertTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var store: ShareStore
    private lateinit var controller: ActivityController<AboutActivity>
    private lateinit var actions: FileActions
    private lateinit var shared: File
    private lateinit var fake: FakeRemoteFs
    private lateinit var output: File
    private val saved = ArrayList<Pair<String, String>>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "shares")) context.getSharedPreferences(name, 0).edit().clear().commit()
        FileWork.reset()
        ConvertRates.reset(context)
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        store = ShareStore(context)
        prefs = Prefs(context)
        output = File(Environment.getExternalStorageDirectory(), "Comics").apply { mkdirs() }
        prefs.outputLocation = output.path
        shared = tmp.newFolder("share")
        for (name in listOf("Book.cbr", "Other.cbr")) File(shared, name).writeBytes(Fixtures.rar5Bytes(*Array(3) { entry("0$it.jpg", ByteArray(4000) { b -> (b + it).toByte() }) }, solid = true))
        val docs = FakeRemoteFs.share().copy(id = "d1", path = DocTree("content://provider/tree/books"))
        store.put(FakeRemoteFs.share())
        store.put(docs)
        fake = FakeRemoteFs(shared)
        Remotes.serve({ store.all() }) { fake }
        controller = Robolectric.buildActivity(AboutActivity::class.java).create()
        actions = actionsOn(controller)
        controller.start().resume()
    }

    @After
    fun tearDown() {
        metered(false)
        settle()
        controller.pause().stop().destroy()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private fun actionsOn(screen: ActivityController<AboutActivity>) =
        FileActions(screen.get(), Library(context), prefs, { "Device" }, {}, {}, onSaved = { text, path -> saved += text to path })

    private fun metered(on: Boolean) {
        Metered.probe = { Metered.Link(connected = true, notMetered = !on, activeMetered = on, cellular = on) }
        Metered.forget()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun settle() = idleUntil("every operation done") { !actions.busy && FileWork.operations.value.isEmpty() }

    private fun shown(): AlertDialog? = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing }

    /** The Repack sheet for [paths]. */
    private fun sheet(vararg paths: String = arrayOf(BOOK)): AlertDialog {
        actions.rebuild(paths.toList(), FileJobs.Rebuild.REPACK)
        return shown()!!
    }

    private fun AlertDialog.inPlace() = findViewById<MaterialSwitch>(R.id.compact_in_place)!!

    private fun AlertDialog.back() = findViewById<MaterialCheckBox>(R.id.convert_write_back)!!

    private fun AlertDialog.time() = findViewById<TextView>(R.id.convert_estimate)!!.text.toString()

    private fun AlertDialog.go() {
        getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
    }

    private fun names() = shared.list()!!.sorted()

    @Test
    fun inPlaceNeedsWriteBackAndComesBackWithItAsItWas() {
        prefs.compactInPlace = true
        val sheet = sheet()
        assertFalse(sheet.inPlace().isEnabled)
        assertFalse(sheet.inPlace().isChecked)
        sheet.back().isChecked = true
        assertTrue(sheet.inPlace().isEnabled)
        assertTrue(sheet.inPlace().isChecked)
        sheet.back().isChecked = false
        assertFalse(sheet.inPlace().isChecked)
        sheet.go()
        settle()
        assertTrue("the choice for the device's books stays", prefs.compactInPlace)
        assertEquals(listOf("Book.cbr", "Other.cbr"), names())
    }

    @Test
    fun withADeviceBookAmongThemInPlaceStaysOffered() {
        val local = tmp.newFile("Local.cbr")
        val sheet = sheet(BOOK, local.path)
        assertTrue(sheet.inPlace().isEnabled)
        sheet.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    }

    @Test
    fun tickedTheChoiceReachesTheJobAndIsRemembered() {
        val sheet = sheet()
        sheet.back().isChecked = true
        sheet.inPlace().isChecked = true
        sheet.go()
        settle()
        assertEquals(listOf("Book.cbz", "Other.cbr"), names())
        assertTrue(store.get("s1")!!.writeBack)
        assertEquals(context.resources.getQuantityString(R.plurals.repacked_count, 1, 1), ShadowToast.getTextOfLatestToast())
        assertEquals(emptyList<Pair<String, String>>(), saved)
        // What the copy here took is the device's speed; the share's is only what crossed.
        val rates = ConvertRates.get(context).encode().lines().map { it.substringBefore('=') }
        assertEquals(listOf("read/share:s1/other", "write/share:s1/upload"), rates.filter { "share:" in it }.sorted())
        assertTrue("$rates", "write/device/repack" in rates)
    }

    @Test
    fun untickedTheMessageSaysWhereTheNewFileIsAndLeadsThere() {
        val sheet = sheet()
        assertEquals(context.getString(R.string.convert_saved_in, "Device / Comics / Converted"), sheet.findViewById<TextView>(R.id.convert_saved_in)!!.text.toString())
        sheet.go()
        settle()
        assertEquals(listOf("Book.cbr", "Other.cbr"), names())
        val made = File(output, "!Converted/Book.cbz")
        assertTrue(made.isFile)
        val repacked = context.resources.getQuantityString(R.plurals.repacked_count, 1, 1)
        assertEquals(listOf("$repacked; 1 new file is in Device / Comics / Converted" to made.absolutePath), saved)
    }

    @Test
    fun theTimeFollowsTheBox() {
        // Slow enough for its upload to show in minutes.
        java.io.RandomAccessFile(File(shared, "Large.cbr"), "rw").use { it.setLength(1_000_000_000) }
        val sheet = sheet("/net/s1/Large.cbr")
        idleUntil("the time told") { sheet.time().any(Char::isDigit) }
        val here = sheet.time()
        sheet.back().isChecked = true
        idleUntil("the time told anew") { sheet.time().any(Char::isDigit) }
        assertTrue("$here, then ${sheet.time()}", sheet.time() != here)
        sheet.back().isChecked = false
        idleUntil("the time told again") { sheet.time().any(Char::isDigit) }
        assertEquals(here, sheet.time())
        sheet.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    }

    @Test
    fun blockedOnAMeteredConnectionNothingIsAsked() {
        metered(true)
        prefs.meteredStart = MeteredStart.BLOCK
        ShadowDialog.reset()
        actions.rebuild(listOf(BOOK), FileJobs.Rebuild.REPACK)
        assertNull(shown())
        assertEquals(context.getString(R.string.convert_blocked), ShadowToast.getTextOfLatestToast())
        // A folder another app serves is left to that app.
        sheet("/net/d1/Book.cbr").getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    }

    @Test
    fun askWeighsTheFetchAndForABookWrittenBackTheUploadAndItsCheck() {
        metered(true)
        prefs.meteredWarnMb = 1
        java.io.RandomAccessFile(File(shared, "Half.cbr"), "rw").use { it.setLength(500_000) }
        // Fetched only: under the size.
        sheet("/net/s1/Half.cbr").go()
        settle()
        assertNull(shown())
        // Written back it crosses three times.
        val sheet = sheet("/net/s1/Half.cbr")
        sheet.back().isChecked = true
        sheet.go()
        idleUntil("asked") { shown() != null }
        val size = Formatter.formatShortFileSize(context, 1_500_000)
        assertEquals(context.getString(R.string.convert_large_msg, size), shown()!!.findViewById<TextView>(android.R.id.message)!!.text.toString())
        shown()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(FileWork.operations.value.isEmpty())
        prefs.meteredStart = MeteredStart.ALLOW
        sheet("/net/s1/Book.cbr").go()
        settle()
        assertTrue(File(shared, "Book.cbz").isFile)
    }

    private object Going : FileWork.Progress {
        override val alive get() = true
        override fun report(done: Long, total: Long) = Unit
        override fun stoppable(can: Boolean) = Unit
        override fun item(name: String, index: Int, count: Int) = Unit
    }

    /** Started off one, and metered by its turn: every kind of Convert stops before a book there. */
    @Test
    fun aQueuedConvertFollowsTheMeteredChoiceAtItsTurn() {
        val library = Library(context)
        val jobs = FileJobs(context, library, prefs)
        val book = cbz()
        folder("Loose")
        val before = names()
        metered(true)
        prefs.meteredWarnMb = 1
        fun run(largeOk: Boolean) = listOf<(FileWork.Progress) -> FileWork.Outcome>(
            { p -> jobs.rebuild(listOf(book), FileJobs.Rebuild.REPACK, false, false, jobs.look(listOf(book)), p, writeBack = setOf("s1"), largeOk = largeOk) },
            { p -> jobs.pack(listOf(FileJobs.PackPlan("/net/s1/Loose", "Loose.cbz")), false, jobs.look(listOf("/net/s1/Loose")), p, writeBack = setOf("s1"), largeOk = largeOk) },
            { p -> jobs.embedInPlace(listOf(book), emptyMap(), jobs.look(listOf(book)), p, largeOk = largeOk) }
        ).map { work -> work(Going) }
        for (outcome in run(largeOk = false)) assertEquals(FileProblem.Kind.LARGE, ((outcome as FileWork.Outcome.Failed).error as FileProblem).kind)
        prefs.meteredStart = MeteredStart.BLOCK
        for (outcome in run(largeOk = true)) assertEquals(RemoteException.Reason.METERED, ((outcome as FileWork.Outcome.Failed).error as RemoteException).reason)
        assertEquals(before, names())
        prefs.meteredStart = MeteredStart.ASK
        for (outcome in run(largeOk = true)) assertTrue("$outcome", outcome is FileWork.Outcome.Done)
    }

    @Test
    fun askWeighsABookListedWithoutASizeToo() {
        metered(true)
        prefs.meteredWarnMb = 1
        java.io.RandomAccessFile(File(shared, "Told.cbr"), "rw").use { it.setLength(1_300_000) }
        val fake = FakeRemoteFs(shared)
        Remotes.serve({ store.all() }) {
            object : RemoteFs by fake {
                override fun stat(path: String) = fake.stat(path)?.copy(size = -1, about = if (path == "Book.cbr") 2_000_000 else -1)
            }
        }
        for ((name, bytes) in listOf("Book.cbr" to 2_000_000L, "Told.cbr" to 1_300_000L)) {
            sheet("/net/s1/$name").go()
            idleUntil("asked about $name") { !actions.busy && shown() != null }
            assertEquals(context.getString(R.string.convert_large_msg, Formatter.formatShortFileSize(context, bytes)), shown()!!.findViewById<TextView>(android.R.id.message)!!.text.toString())
            shown()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            idle()
        }
    }

    @Test
    fun convertAnywayConverts() {
        metered(true)
        prefs.meteredWarnMb = 1
        File(shared, "Book.cbr").writeBytes(Fixtures.rar5Bytes(entry("1.jpg", ByteArray(1_200_000) { it.toByte() })))
        var confirmed = 0
        actions.rebuild(listOf(BOOK), FileJobs.Rebuild.REPACK) { confirmed++ }
        shown()!!.go()
        idleUntil("asked") { shown() != null }
        assertEquals("the selection stays while asked", 0, confirmed)
        shown()!!.go()
        settle()
        assertEquals(1, confirmed)
        assertTrue(File(output, "!Converted/Book.cbz").isFile)
    }

    // ------------------------------------------------------------------ pack

    /** A folder of two images on the share. */
    private fun folder(name: String = "Loose"): File {
        File(shared, name).mkdirs()
        for (i in 1..2) File(shared, "$name/$i.jpg").writeBytes(ByteArray(400_000) { (it * i).toByte() })
        return Remotes.file("/net/s1/$name")
    }

    private fun AlertDialog.message() = (findViewById<TextView>(R.id.dialog_message) ?: findViewById(android.R.id.message)!!).text.toString()

    private fun AlertDialog.savedIn() = findViewById<TextView>(R.id.convert_saved_in)!!

    /** The Pack sheet for [folders]. */
    private fun packSheet(vararg folders: File, compacted: Boolean = false): AlertDialog {
        actions.pack(folders.toList(), compacted)
        return shown()!!
    }

    @Test
    fun packSaysWhetherTheFolderGoesAsTheBoxIs() {
        val plain = packSheet(folder())
        assertEquals("The folder's images become a CBZ", plain.message())
        plain.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        val sheet = packSheet(folder(), compacted = true)
        val warning = "\n\nPixel-perfect and reversible, but older reader apps may not open JPEG XL pages."
        assertEquals("The folder's images become a CBZ.$warning", sheet.message())
        assertEquals("CBZs of folders on shares go to Device / Comics / Converted; the folders there stay as they are", sheet.savedIn().text.toString())
        assertEquals(View.VISIBLE, sheet.savedIn().visibility)
        assertEquals("In place is not for Pack", View.GONE, sheet.inPlace().visibility)
        sheet.back().isChecked = true
        assertEquals("The folder's images become a CBZ beside it. The folder is removed once the CBZ is checked.$warning", sheet.message())
        assertEquals(View.GONE, sheet.savedIn().visibility)
        sheet.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        // One that goes among them: said as before.
        val here = tmp.newFolder("Here").also { File(it, "1.jpg").writeBytes(ByteArray(5) { 1 }) }
        val both = packSheet(folder(), here)
        assertEquals(context.getString(R.string.pack_message), both.message())
        both.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    }

    @Test
    fun tickedPackWritesBackAndTheFolderGoes() {
        folder()
        // Asked about, as it goes with the folder.
        File(shared, "Loose/.cover.jpg").writeBytes(byteArrayOf(1))
        val sheet = packSheet(folder())
        sheet.back().isChecked = true
        sheet.go()
        idleUntil("asked about unusual files") { shown() != null }
        assertEquals(context.getString(R.string.pack_unusual_message, ".cover.jpg (hidden)"), shown()!!.message())
        shown()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        settle()
        assertEquals(listOf("Book.cbr", "Loose.cbz", "Other.cbr"), names())
        assertTrue(store.get("s1")!!.writeBack)
        assertEquals("Packed 1 folder", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun untickedPackAsksNothingOfWhatStaysAndLeadsToTheCbz() {
        folder()
        File(shared, "Loose/.cover.jpg").writeBytes(byteArrayOf(1))
        // Taken beside the folder: not where this one goes.
        File(shared, "Loose.cbz").writeBytes(byteArrayOf(5))
        packSheet(folder()).go()
        settle()
        assertNull(shown())
        assertEquals(listOf("Book.cbr", "Loose", "Loose.cbz", "Other.cbr"), names())
        val made = File(output, "!Converted/Loose.cbz")
        assertTrue(made.isFile)
        assertEquals(listOf("Packed 1 folder; 1 new file is in Device / Comics / Converted" to made.absolutePath), saved)
    }

    @Test
    fun aNameTakenIsAskedAboutWhereTheCbzGoes() {
        val folder = folder()
        val made = File(output, "!Converted/Loose.cbz").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(5)) }
        packSheet(folder).go()
        idleUntil("asked about the name on the device") { shown() != null }
        shown()!!.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        settle()
        assertEquals(1L, made.length())
        assertTrue(File(output, "!Converted/Loose (2).cbz").isFile)
        // On the share the same way, and there it is replaced.
        File(shared, "Loose.cbz").writeBytes(byteArrayOf(5))
        val sheet = packSheet(folder)
        sheet.back().isChecked = true
        sheet.go()
        idleUntil("asked about the name on the share") { shown() != null }
        shown()!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settle()
        assertEquals(listOf("Book.cbr", "Loose.cbz", "Other.cbr"), names())
        assertTrue(File(shared, "Loose.cbz").length() > 800_000)
    }

    @Test
    fun packWeighsTheFolderOnAMeteredConnection() {
        metered(true)
        prefs.meteredWarnMb = 1
        val folder = folder()
        val sheet = packSheet(folder)
        sheet.back().isChecked = true
        sheet.go()
        idleUntil("asked") { shown() != null }
        assertEquals(context.getString(R.string.convert_large_msg, Formatter.formatShortFileSize(context, 2_400_000)), shown()!!.message())
        shown()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(FileWork.operations.value.isEmpty())
        prefs.meteredStart = MeteredStart.BLOCK
        ShadowDialog.reset()
        actions.pack(listOf(folder), compacted = false)
        assertNull(shown())
        assertEquals(context.getString(R.string.convert_blocked), ShadowToast.getTextOfLatestToast())
    }

    /** As by turning the device while the folder is weighed. */
    @Test
    fun aPackConfirmedOnAMeteredConnectionGoesOnThoughTheScreenClosesAtOnce() {
        metered(true)
        val folder = folder()
        // The first screen stays, to be told.
        val closing = Robolectric.buildActivity(AboutActivity::class.java).create()
        actions = actionsOn(closing)
        closing.start().resume()
        val sheet = packSheet(folder)
        sheet.back().isChecked = true
        closing.closeRightAfter { sheet.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
        idleUntil("the folder packed") { names() == listOf("Book.cbr", "Loose.cbz", "Other.cbr") }
        settle()
    }

    // ------------------------------------------------------------------ embed

    /** A CBZ of three pages on the share, with ComicBookInfo in its comment. */
    private fun cbz(name: String = "Book.cbz"): String {
        java.util.zip.ZipOutputStream(File(shared, name).outputStream()).use { zip ->
            repeat(3) {
                zip.putNextEntry(java.util.zip.ZipEntry("0${it + 1}.jpg"))
                zip.write(Random(it).nextBytes(400_000))
                zip.closeEntry()
            }
            zip.setComment("""{"ComicBookInfo/1.0": {"series": "From CBI"}}""")
        }
        return "/net/s1/$name"
    }

    private fun awaitEmbed(): AlertDialog {
        idleUntil("the Embed dialog shown") { shown()?.findViewById<View>(R.id.embed_direction) != null }
        return shown()!!
    }

    private fun embedded(name: String = "Book.cbz") = java.util.zip.ZipFile(File(shared, name)).use { z -> z.getEntry("ComicInfo.xml")?.let { ComicInfo.parse(z.getInputStream(it).readBytes()) } }

    /** Read in place where its server lets it be, else fetched whole: its pages and fields are offered either way. */
    @Test
    fun embedShowsAShareBooksValuesAndWhatItTakes() {
        for (seekable in listOf(true, false)) {
            fake.seekable = seekable
            val path = cbz()
            Library(context).setCoverPage(BookRef(BookIds.peek(File(shared, "Book.cbz")), path), 2)
            actions.embed(listOf(path))
            val dialog = awaitEmbed()
            val note = dialog.findViewById<TextView>(R.id.embed_share_note)!!
            assertEquals(View.VISIBLE, note.visibility)
            val size = Formatter.formatShortFileSize(context, File(shared, "Book.cbz").length())
            assertEquals("On a share: the whole book ($size) is fetched, then uploaded in its place", note.text.toString())
            assertEquals("$seekable", context.getString(R.string.embed_cover, 3), dialog.findViewById<TextView>(R.id.embed_cover)!!.text.toString())
            assertTrue("$seekable", "From CBI" in dialog.findViewById<TextView>(R.id.embed_fields)!!.text)
            dialog.findViewById<RadioButton>(R.id.embed_rtl)!!.isChecked = true
            dialog.go()
            settle()
            assertEquals("Embedded metadata in 1 book", ShadowToast.getTextOfLatestToast())
            assertEquals(ComicInfo.Manga.YES_RTL, embedded()!!.manga)
            assertEquals("03.jpg", embedded()!!.emanata!!.cover)
            assertEquals(listOf("Book.cbr", "Book.cbz", "Other.cbr"), names())
        }
    }

    @Test
    fun inAConvertSheetReviewSaysNothingOfTheTrip() {
        val sheet = sheet(cbz())
        sheet.findViewById<View>(R.id.convert_embed_review)!!.performClick()
        val dialog = awaitEmbed()
        assertEquals(View.GONE, dialog.findViewById<View>(R.id.embed_share_note)!!.visibility)
        assertTrue("From CBI" in dialog.findViewById<TextView>(R.id.embed_fields)!!.text)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    }

    /** Asked before the dialog: the book may have to be fetched to fill it in. */
    @Test
    fun embedWeighsTheTripOnAMeteredConnectionFirst() {
        val path = cbz()
        val size = File(shared, "Book.cbz").length()
        metered(true)
        prefs.meteredWarnMb = 1
        actions.embed(listOf(path))
        idleUntil("asked") { shown() != null }
        assertEquals(context.getString(R.string.convert_large_msg, Formatter.formatShortFileSize(context, size * 3)), shown()!!.message())
        shown()!!.go()
        awaitEmbed().go()
        settle()
        assertTrue(embedded() != null)
        prefs.meteredStart = MeteredStart.BLOCK
        ShadowDialog.reset()
        actions.embed(listOf(path))
        idle()
        assertNull(shown())
        assertEquals(context.getString(R.string.convert_blocked), ShadowToast.getTextOfLatestToast())
    }

    /** A server without ranges sends the book for the dialog too. */
    @Test
    fun embedWeighsWhatFillsTheDialogInWhereBooksComeOnlyWhole() {
        fake.seekable = false
        val path = cbz()
        metered(true)
        prefs.meteredWarnMb = 1
        actions.embed(listOf(path))
        idleUntil("asked") { shown() != null }
        val size = Formatter.formatShortFileSize(context, File(shared, "Book.cbz").length() * 4)
        assertEquals(context.getString(R.string.convert_large_msg, size), shown()!!.message())
        shown()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
    }

    @Test
    fun whatAServerListsWithoutSizesIsWeighedByWhatItSaysWhenAsked() {
        fake.tellsSizes = false
        val path = cbz()
        val size = File(shared, "Book.cbz").length()
        metered(true)
        prefs.meteredWarnMb = 1
        actions.embed(listOf(path))
        idleUntil("asked about the book") { shown() != null }
        assertEquals(context.getString(R.string.convert_large_msg, Formatter.formatShortFileSize(context, size * 3)), shown()!!.message())
        shown()!!.go()
        val dialog = awaitEmbed()
        assertEquals(context.getString(R.string.embed_share_note, Formatter.formatShortFileSize(context, size)), dialog.findViewById<TextView>(R.id.embed_share_note)!!.text.toString())
        dialog.cancel(button = true)
        val sheet = packSheet(folder())
        sheet.back().isChecked = true
        sheet.go()
        idleUntil("asked about the folder") { shown()?.isShowing == true }
        assertEquals(context.getString(R.string.convert_large_msg, Formatter.formatShortFileSize(context, 2_400_000)), shown()!!.message())
        shown()!!.cancel(button = true)
        assertTrue(FileWork.operations.value.isEmpty())
    }

    // ------------------------------------------------------------------ catalogs

    /** A server that neither honors Range nor tells lengths, its CBZ listed as A of 5 MB, and as B without a size. */
    private fun withCatalog(block: (listed: String, unlisted: String) -> Unit) = FakeWeb().use { web ->
        cbz("Served.cbz")
        val bytes = File(shared, "Served.cbz").readBytes()
        web.text("books.example", "/list/f", "")
        web.on("books.example", "/a.cbz") { MockResponse().setChunkedBody(Buffer().write(bytes), 64 * 1024) }
        val address = web.https("books.example", "/a.cbz").toString()
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbz", "A", "a", address, about = 5_000_000), CatalogBook("b.cbz", "B", "b", address)), Follows.BY_NAME)
        val fs = CatalogFs(catalog, CatalogStore(tmp.newFolder(), emptyList()))
        Remotes.serve({ store.all() + CatalogShare.share() }) { if (it.id == CatalogShare.ID) fs else fake }
        prefs.meteredWarnMb = 1
        block(CatalogShare.path("f", "a.cbz"), CatalogShare.path("f", "b.cbz"))
        settle()
    }

    private fun copies() = RemoteCache.dirIn(context.cacheDir).list().orEmpty().toList()

    /** Whether Review in the Convert sheet of the book at [path] offers what is in its file. */
    private fun reviewed(path: String): Boolean {
        val sheet = sheet(path)
        sheet.findViewById<View>(R.id.convert_embed_review)!!.performClick()
        val dialog = awaitEmbed()
        val read = dialog.findViewById<View>(R.id.embed_fields)!!.visibility == View.VISIBLE
        dialog.cancel(button = true)
        sheet.cancel(button = true)
        return read
    }

    @Test
    fun reviewFetchesNoBookThatWouldBeAskedAbout() = withCatalog { listed, unlisted ->
        metered(true)
        assertFalse(reviewed(listed))
        assertFalse("its size not known", reviewed(unlisted))
        assertEquals(emptyList<String>(), copies())
        metered(false)
        assertTrue(reviewed(listed))
        assertEquals(1, copies().size)
        metered(true)
        assertTrue("its copy is kept", reviewed(listed))
    }

    @Test
    fun aCatalogsBookIsWeighedByItsListedSize() = withCatalog { listed, _ ->
        metered(true)
        sheet(listed).go()
        idleUntil("asked") { shown() != null }
        assertEquals(context.getString(R.string.convert_large_msg, Formatter.formatShortFileSize(context, 5_000_000)), shown()!!.message())
        shown()!!.cancel(button = true)
        assertTrue(FileWork.operations.value.isEmpty())
    }

    @Test
    fun embedAsksOnlyAboutBooksThatCanBeReplaced() = withCatalog { listed, unlisted ->
        actions.embed(listOf(listed, unlisted))
        settle()
        assertNull(shown())
        assertEquals(context.getString(R.string.write_back_why_catalog), ShadowToast.getTextOfLatestToast())
        actions.embed(listOf(listed, cbz(), "/net/d1/Book.cbz"))
        val dialog = awaitEmbed()
        assertEquals("Book.cbz", dialog.findViewById<TextView>(R.id.embed_book)!!.text.toString())
        assertEquals(context.getString(R.string.embed_title), dialog.title())
        dialog.go()
        settle()
        assertNull(shown())
        assertTrue(embedded() != null)
        val part = context.resources.getQuantityString(R.plurals.embedded_part, 3, 1, 3)
        assertEquals(context.getString(R.string.file_failed_part, part, context.getString(R.string.file_read_only)), ShadowToast.getTextOfLatestToast())
        assertEquals(emptyList<String>(), copies())
    }

    /** What tells how far reading books for the Embed dialog is, once that takes long. */
    private fun awaitReading(text: String): AlertDialog {
        val step = { shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS) }
        idleUntil("reading told: $text", step) { shown()?.findViewById<TextView>(R.id.import_progress_text)?.text?.startsWith(text) == true }
        return shown()!!
    }

    private fun AlertDialog.cancel(button: Boolean) {
        if (button) getButton(AlertDialog.BUTTON_NEGATIVE).performClick() else cancel()
        idle()
    }

    @Test
    fun readingABookWholeShowsHowFarItIsAndCancels() {
        fake.seekable = false
        val path = cbz()
        val copies = RemoteCache.dirIn(context.cacheDir)
        for (button in listOf(true, false)) {
            val held = CountDownLatch(1)
            // Its last bytes: what comes before them is told.
            fake.slowReads = 1_150_000L..2_000_000L
            fake.slow = held
            actions.embed(listOf(path))
            val reading = awaitReading("Reading Book.cbz…\n")
            reading.cancel(button)
            assertNull(shown())
            held.countDown()
            settle()
            assertNull(shown())
            assertTrue(FileWork.operations.value.isEmpty())
            awaitUntil("nothing half read is kept") { copies.list().orEmpty().none { it.endsWith(".part") } }
            copies.deleteRecursively()
        }
        // Read to its end, it gives way to the Embed dialog.
        val held = CountDownLatch(1)
        fake.slow = held
        actions.embed(listOf(path))
        val reading = awaitReading("Reading Book.cbz…\n")
        held.countDown()
        awaitEmbed().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertFalse(reading.isShowing)
    }

    @Test
    fun canceledWhileTheRestAreReadOnlyTheBooksConfirmedAreWritten() {
        fake.seekable = false
        val paths = listOf(cbz(), cbz("Next.cbz"), cbz("Then.cbz"))
        actions.embed(paths)
        val dialog = awaitEmbed()
        dialog.findViewById<MaterialCheckBox>(R.id.embed_rest)!!.isChecked = true
        val held = CountDownLatch(1)
        fake.step = { what, _ -> if (what == "open Then.cbz") held.await() }
        dialog.go()
        val reading = awaitReading("Reading Then.cbz…")
        assertEquals(context.getString(R.string.embed_title_of, 3, 3), reading.title())
        reading.cancel(button = true)
        fake.step = { _, _ -> }
        held.countDown()
        settle()
        assertEquals("Embedded metadata in 1 book", ShadowToast.getTextOfLatestToast())
        assertTrue(embedded() != null)
        assertNull(embedded("Next.cbz"))
        assertNull(embedded("Then.cbz"))
        // Let them be read, and the rest are written too.
        actions.embed(paths)
        awaitEmbed().run {
            findViewById<MaterialCheckBox>(R.id.embed_rest)!!.isChecked = true
            go()
        }
        idleUntil("queued") { FileWork.operations.value.isNotEmpty() || embedded("Then.cbz") != null }
        settle()
        assertEquals("Embedded metadata in 3 books", ShadowToast.getTextOfLatestToast())
    }

    private fun AlertDialog.title() = findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString()

    /** Tells the [outcome] of work of [kind]. */
    private fun told(outcome: FileWork.Outcome, kind: FileWork.Kind = FileWork.Kind.REPACK): String {
        saved.clear()
        ShadowToast.reset()
        FileWork.start(kind, "Book.cbz", 2) { outcome }
        settle()
        return saved.singleOrNull()?.first ?: ShadowToast.getTextOfLatestToast()
    }

    @Test
    fun eachOutcomeSaysWhereItsFilesAre() {
        val folder = File(output, "!Converted").path
        val files = listOf("$folder/A.cbz", "$folder/B.cbz", "$folder/C.cbz")
        val lost = minty.emanata.net.RemoteException(minty.emanata.net.RemoteException.Reason.UNREACHABLE)
        assertEquals(
            "Couldn't finish: Not reachable; 1 new file couldn't be written back and is in Device / Comics / Converted",
            told(FileWork.Outcome.Failed(lost, 0, 1, summary = FileWork.Summary(0, onDevice = FileWork.OnDevice(folder, files.take(1), instead = 1))))
        )
        assertEquals(files[0], saved.single().second)
        assertEquals(
            "Repacked 3 books as CBZ; 1 new file is in Device / Comics / Converted; 2 new files couldn't be written back and are in Device / Comics / Converted",
            told(FileWork.Outcome.Done(files[0], count = 3, summary = FileWork.Summary(0, onDevice = FileWork.OnDevice(folder, files, instead = 2))))
        )
        assertEquals(
            "Repacked 1 book as CBZ; 1 new file is in Device / Comics / Converted, as Output location can't be written to now",
            told(FileWork.Outcome.Done(files[0], summary = FileWork.Summary(0, onDevice = FileWork.OnDevice(folder, files.take(1), fellBack = true))))
        )
        assertEquals(
            "Repacked 1 book as CBZ; couldn't delete Book.cbr, so it's still there beside its new file",
            told(FileWork.Outcome.Done("/net/s1/Book.cbz", summary = FileWork.Summary(0, originalsKept = listOf("Book.cbr"))))
        )
        // Folders, which may have gone in part.
        fun packed(vararg left: String) = told(FileWork.Outcome.Done("/net/s1/A.cbz", count = 2, summary = FileWork.Summary(0, originalsKept = left.toList())), FileWork.Kind.PACK)
        assertEquals("Packed 2 folders; couldn't delete all of A, so what's left is still there beside its new file", packed("A"))
        assertEquals("Packed 2 folders; couldn't delete all of 2 folders, so what's left is still there beside their new files: A, B", packed("A", "B"))
        // Whole, as their data could not be stored: on a share or the device, by Pack or Upscale.
        fun stayed(kind: FileWork.Kind, vararg left: String) = told(FileWork.Outcome.Done("/net/s1/A.cbz", count = 2, summary = FileWork.Summary(0, unstored = left.toList())), kind)
        assertEquals("Packed 2 folders; A was kept beside its new file, as its favorite and places couldn't be saved; check the free space", stayed(FileWork.Kind.PACK, "A"))
        assertEquals(
            "Upscaled 2 books; 2 folders (A, B) were kept beside their new files, as their favorites and places couldn't be saved; check the free space",
            stayed(FileWork.Kind.UPSCALE, "A", "B")
        )
    }

    private companion object {
        const val BOOK = "/net/s1/Book.cbr"
    }
}
