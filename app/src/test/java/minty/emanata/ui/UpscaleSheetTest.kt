package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import minty.emanata.R
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.BuiltInModels
import minty.emanata.ai.ChainKind
import minty.emanata.ai.FileSet
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.ModelNames
import minty.emanata.ai.ModelStore
import minty.emanata.ai.OfflineDownloads
import minty.emanata.ai.Oversize
import minty.emanata.ai.PageTimes
import minty.emanata.ai.UpscaleChain
import minty.emanata.compact.LossyJxl
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.UpscalePage
import minty.emanata.data.BookIds
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReaderLayout
import minty.emanata.files.ConvertRates
import minty.emanata.files.FileWork
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.FakeUpscaler
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import okhttp3.OkHttpClient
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The Upscale sheet: the models each book starts from, picks for one run, what it tells of the pages, and what it asks before it goes on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpscaleSheetTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val offline = OfflineDownloads()

    private lateinit var context: Application
    private lateinit var controller: ActivityController<AboutActivity>
    private lateinit var library: Library
    private lateinit var prefs: Prefs
    private lateinit var jobs: FileJobs
    private lateinit var store: ModelStore
    private val two = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
    private val half = ModelCatalog.twoX(four)!!
    private val clean = ModelCatalog.forStep(AiStep.ARTIFACTS).first { it.scale == 1 }
    private var choice: UpscaleSheet.Choice? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("ui", 0).edit().clear().commit()
        ConvertRates.reset(context)
        PageTimes.of(context).clear()
        FileWork.reset()
        library = Library(context)
        prefs = Prefs(context)
        store = ModelStore.of(context)
        val jxl = FakeJxl()
        jobs = FileJobs(context, library, prefs, { FakeUpscaler() }, { jxl })
        controller = Robolectric.buildActivity(AboutActivity::class.java).setup()
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
        ConvertRates.reset(context)
        PageTimes.of(context).clear()
        FileWork.reset()
    }

    private fun install(m: FileSet) {
        store.dir(m).mkdirs()
        for (f in m.files) {
            RandomAccessFile(File(store.dir(m), f.name), "rw").use { it.setLength(f.bytes) }
            File(store.dir(m), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    private fun zip(name: String, vararg pages: Pair<Int, Int>): File = File(tmp.root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            pages.forEachIndexed { i, (w, h) ->
                zip.putNextEntry(ZipEntry("${i + 1}.png"))
                zip.write(FakeUpscaler.png(i + name.hashCode() % 1000, w, h))
                zip.closeEntry()
            }
        }
    }

    /** The sheet for [books] and [folders], once it has read all their pages unless [reading]. */
    private fun sheet(books: List<File>, folders: List<File> = emptyList(), reading: Boolean = false): AlertDialog {
        val known = jobs.upscales.look(books.map { it.absolutePath }, folders.map { it.absolutePath })
        UpscaleSheet(controller.get(), prefs, jobs, EmbedSources(context, library, prefs), known) { choice = it }.show()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        if (!reading) told(dialog)
        return dialog
    }

    /** Waits until [dialog] tells what to expect of every page. */
    private fun told(dialog: AlertDialog) = idleUntil("the pages read and told") {
        dialog.text(R.id.upscale_kept) != context.getString(R.string.upscale_checking) && dialog.text(R.id.convert_estimate) != context.getString(R.string.takes_estimating)
    }

    private fun AlertDialog.line(id: Int): TextView = findViewById(id)!!

    /** What line [id] says; null when it does not show. */
    private fun AlertDialog.text(id: Int): String? = line(id).takeIf { it.visibility == View.VISIBLE }?.text?.toString()

    private fun AlertDialog.shown(id: Int) = findViewById<View>(id)!!.visibility == View.VISIBLE

    private val AlertDialog.go get() = getButton(DialogInterface.BUTTON_POSITIVE)

    /** Picks the row named [name] in the picker that button [id] of this sheet opens. */
    private fun AlertDialog.pick(id: Int, name: String) {
        line(id).performClick()
        val picker = ShadowDialog.getLatestDialog() as AlertDialog
        ModelPickerTest.tap(ModelPickerTest.rows(picker).first { ModelPickerTest.name(it) == name })
        idleUntil("the picker closed") { !picker.isShowing }
    }

    private fun missing(m: minty.emanata.ai.AiModel) = context.getString(R.string.ai_model_missing, ModelNames.short(m))

    // ------------------------------------------------------------------ models

    @Test
    fun aBookStartsFromItsOwnModelsItsFoldersOrTheDefaultsWithAiOnOrOff() {
        prefs.aiEnabled = false
        prefs.setAiModel(AiStep.UPSCALE, two.id, ChainKind.OTHER)
        prefs.setAiModel(AiStep.UPSCALE, four.id, ChainKind.MANGA)
        val book = zip("Book.cbz", 10 to 10)
        fun starts() = jobs.upscales.look(listOf(book.absolutePath), emptyList()).single().chain(prefs).models.map { it.id }
        assertEquals("the default chain", listOf(two.id), starts())
        // Read right to left: the manga chain.
        library.setFolderLayout(tmp.root.absolutePath, FolderLayout.Direction(ReaderLayout.DIR_RTL))
        assertEquals(listOf(four.id), starts())
        library.setChainKind(ref(book), ChainKind.OTHER)
        assertEquals("its own kind first", listOf(two.id), starts())
        library.setFolderAiPicks(tmp.root.absolutePath, AiPicks(mapOf(AiStep.ARTIFACTS to clean.id)))
        assertEquals("its folder's over them", listOf(clean.id, two.id), starts())
        library.setAiPicks(ref(book), AiPicks.NONE.with(AiStep.UPSCALE, four.id))
        assertEquals("its own over all", listOf(four.id), starts())
        // The fallback is the one of its kind.
        prefs.setAiFallback(Prefs.AI_FALLBACK_MAIN, ChainKind.OTHER)
        assertEquals(Oversize.Main, jobs.upscales.look(listOf(book.absolutePath), emptyList()).single().chain(prefs).over)
        val dialog = sheet(listOf(book))
        assertEquals(missing(four), dialog.text(R.id.upscale_upscale))
        assertEquals(context.getString(R.string.upscale_models_hint_one), dialog.text(R.id.upscale_models_hint))
        assertEquals(context.getString(R.string.upscale_warning_neural), dialog.text(R.id.dialog_message))
    }

    @Test
    fun aPickCountsForThisRunAlone() {
        install(half)
        val book = zip("Book.cbz", 100 to 150)
        library.setAiPicks(ref(book), AiPicks.NONE.with(AiStep.UPSCALE, two.id))
        val dialog = sheet(listOf(book))
        dialog.pick(R.id.upscale_upscale, ModelNames.short(half))
        assertEquals(ModelNames.short(half), dialog.text(R.id.upscale_upscale))
        told(dialog)
        dialog.go.performClick()
        assertEquals(listOf(half.id), choice!!.with.chains[book.absolutePath]!!.models.map { it.id })
        assertFalse(dialog.isShowing)
        assertEquals("the book's own stay", two.id, library.aiPicks(ref(book).id)!!.id(AiStep.UPSCALE))
        assertEquals("and Settings'", ModelCatalog.DEFAULT_UPSCALE, prefs.aiModel(AiStep.UPSCALE))
        assertFalse(prefs.aiEnabled && library.aiPicks(ref(book).id) == null)
    }

    @Test
    fun xbrzIsPickedForOneRunWithNothingToDownload() {
        // The default model is missing; the pick needs none.
        val book = zip("Book.cbz", 100 to 150)
        val dialog = sheet(listOf(book))
        assertEquals(missing(two), dialog.text(R.id.upscale_upscale))
        assertEquals("Pages are redrawn by AI; this can't be reversed", dialog.text(R.id.dialog_message))
        dialog.pick(R.id.upscale_upscale, "xBRZ 4×")
        assertEquals("xBRZ 4×", dialog.text(R.id.upscale_upscale))
        // No network redraws them now.
        assertEquals("Pages are redrawn; this can't be reversed", dialog.text(R.id.dialog_message))
        told(dialog)
        assertNull("every page enlarged", dialog.text(R.id.upscale_kept))
        dialog.go.performClick()
        assertFalse("nothing asked", dialog.isShowing)
        assertEquals(listOf(BuiltInModels.XBRZ_4X), choice!!.with.chains[book.absolutePath]!!.models)
    }

    @Test
    fun severalBooksKeepTheirOwnModelsUntilOneIsPickedForAll() {
        for (m in listOf(two, four, half, clean)) install(m)
        val a = zip("A.cbz", 100 to 150)
        val b = zip("B.cbz", 100 to 150)
        library.setAiPicks(ref(a), AiPicks.NONE.with(AiStep.UPSCALE, two.id).with(AiStep.ARTIFACTS, clean.id))
        library.setAiPicks(ref(b), AiPicks.NONE.with(AiStep.UPSCALE, four.id))
        val dialog = sheet(listOf(a, b))
        assertEquals(context.resources.getQuantityString(R.plurals.upscale_title, 2, 2), dialog.text(androidx.appcompat.R.id.alertTitle))
        val own = context.getString(R.string.upscale_each_own)
        assertEquals(own, dialog.text(R.id.upscale_upscale))
        assertEquals(own, dialog.text(R.id.upscale_artifacts))
        assertEquals(context.getString(R.string.upscale_models_hint_many), dialog.text(R.id.upscale_models_hint))
        dialog.pick(R.id.upscale_upscale, ModelNames.short(half))
        assertEquals(ModelNames.short(half), dialog.text(R.id.upscale_upscale))
        assertEquals("only the step picked", own, dialog.text(R.id.upscale_artifacts))
        told(dialog)
        dialog.go.performClick()
        assertEquals(listOf(listOf(clean.id, half.id), listOf(half.id)), listOf(a, b).map { f -> choice!!.with.chains[f.absolutePath]!!.models.map { it.id } })
    }

    @Test
    fun withoutAModelThatEnlargesItCannotBeConfirmed() {
        install(two)
        val a = zip("A.cbz", 100 to 150)
        val b = zip("B.cbz", 100 to 150)
        library.setAiPicks(ref(b), AiPicks.NONE)
        val dialog = sheet(listOf(a, b), reading = true)
        assertFalse(dialog.go.isEnabled)
        assertEquals(context.getString(R.string.upscale_no_model), dialog.text(R.id.upscale_kept))
        assertNull(dialog.text(R.id.convert_estimate))
        dialog.pick(R.id.upscale_upscale, "waifu2x 2× (default)")
        told(dialog)
        idleUntil("it can be confirmed") { dialog.go.isEnabled }
        assertNull(dialog.text(R.id.upscale_kept))
    }

    // ------------------------------------------------------------------ what it tells

    @Test
    fun itTellsTimeSizeAndThePagesNotEnlarged() {
        install(two)
        val book = zip("Scan.cbz", 1000 to 1500, 3000 to 4000, 1000 to 1500, 3000 to 4100)
        library.setHiddenPages(ref(book), setOf(3), 4)
        val dialog = sheet(listOf(book))
        assertEquals(context.getString(R.string.upscale_title_one, "Scan.cbz"), dialog.text(androidx.appcompat.R.id.alertTitle))
        assertTrue(dialog.text(R.id.convert_estimate)!!, dialog.text(R.id.convert_estimate)!!.startsWith("Takes under a minute"))
        assertTrue(dialog.text(R.id.upscale_size)!!.startsWith("New size about "))
        fun kept(n: Int, of: Int) = context.resources.getQuantityString(R.plurals.upscale_kept, n, n, of) + "\n" + context.getString(R.string.upscale_kept_fallback)
        assertEquals(kept(2, 4), dialog.text(R.id.upscale_kept))
        assertTrue(dialog.go.isEnabled)
        // The hidden one left out counts no more.
        dialog.findViewById<MaterialSwitch>(R.id.compact_skip_hidden)!!.isChecked = true
        idleUntil("told again") { dialog.text(R.id.upscale_kept) == kept(1, 3) }
        dialog.cancel()

        // With a fallback every page is enlarged, and nothing is said of any.
        prefs.setAiFallback(Prefs.AI_FALLBACK_MAIN)
        assertNull(sheet(listOf(book)).text(R.id.upscale_kept))
    }

    @Test
    fun theTimeFollowsTheModelsLearnedHere() {
        install(two)
        val book = zip("Slow.cbz", 1000 to 1500, 1000 to 1500)
        repeat(3) { PageTimes.of(context).keep(two, 600_000) }
        val dialog = sheet(listOf(book))
        assertTrue(dialog.text(R.id.convert_estimate)!!, dialog.text(R.id.convert_estimate)!!.startsWith("Takes about 20 min"))
    }

    @Test
    fun aModelTimedWhileReadingTakesThatTimeInAJobToo() {
        prefs.keepSimple = false
        val nomosUni = ModelCatalog.byId("2x-nomosuni-compact-multijpg")!!
        install(nomosUni)
        prefs.setAiModel(AiStep.UPSCALE, nomosUni.id, ChainKind.MANGA)
        prefs.setAiModel(AiStep.UPSCALE, nomosUni.id, ChainKind.OTHER)
        val book = zip("Book.cbz", 1000 to 1500)
        val page = UpscalePage("1.png", 1_000_000, 1000, 1500, animated = false)
        // Before the reader ran it, then as it learned; and 0.58 s a megapixel for the encoder.
        for (ms in listOf(22_000L, 14_500L)) {
            if (ms != nomosUni.readingMs) PageTimes.of(context).keep(nomosUni, ms)
            assertEquals(ms / 1000.0 + 6 * 0.58, jobs.upscales.estimate(UpscaleChain(listOf(nomosUni)), 90, 7).of(page).seconds, 0.01)
            val dialog = sheet(listOf(book))
            assertEquals(ms, dialog.findViewById<AiLoadBar>(R.id.ai_load_bar)!!.pageMs)
            dialog.line(R.id.upscale_upscale).performClick()
            val picker = ShadowDialog.getLatestDialog() as AlertDialog
            val row = ModelPickerTest.rows(picker).first { ModelPickerTest.name(it) == "NomosUni 2×" }
            row.findViewById<View>(R.id.ai_model_info).performClick()
            assertEquals(
                "${ModelText.description(context, nomosUni)}\n${ModelText.slow(context, ms)}", row.findViewById<TextView>(R.id.ai_model_description).text.toString()
            )
            picker.dismiss()
            dialog.dismiss()
        }
    }

    @Test
    fun aBookNoPageOfWhichIsEnlargedCannotBeConfirmed() {
        install(two)
        val dialog = sheet(listOf(zip("Large.cbz", 3000 to 4000)))
        idleUntil("it cannot be confirmed") { !dialog.go.isEnabled }
        assertTrue(dialog.text(R.id.upscale_kept)!!.startsWith("1 of 1 pages won't be enlarged"))
        // Unreadable ones no fallback helps.
        val broken = File(tmp.root, "Broken.cbz").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("1.png"))
                zip.write(ByteArray(50) { 7 })
                zip.closeEntry()
            }
        }
        assertEquals(context.resources.getQuantityString(R.plurals.upscale_kept, 1, 1, 1), sheet(listOf(broken)).text(R.id.upscale_kept))
        // Nor one upscaled before.
        val done = zip("Done.cbz", 100 to 150)
        assertTrue(OutputMarks.write(done, ByteArray(0), listOf(OutputMarks.Operation.UPSCALE), BookIds.xxh3))
        val again = sheet(listOf(done), reading = true)
        assertFalse(again.go.isEnabled)
        assertEquals(context.getString(R.string.rebuild_why_upscaled), again.text(R.id.upscale_kept))
    }

    // ------------------------------------------------------------------ options

    @Test
    fun qualityAndEffortAreAdvancedAndRemembered() {
        install(two)
        val book = zip("Book.cbz", 100 to 150)
        prefs.keepSimple = true
        var dialog = sheet(listOf(book))
        assertFalse(dialog.shown(R.id.upscale_advanced))
        dialog.cancel()
        prefs.keepSimple = false
        dialog = sheet(listOf(book))
        assertTrue(dialog.shown(R.id.upscale_advanced))
        val quality = dialog.findViewById<Slider>(R.id.upscale_quality)!!
        val effort = dialog.findViewById<Slider>(R.id.upscale_effort)!!
        assertEquals(listOf(LossyJxl.QUALITY, LossyJxl.EFFORT), listOf(quality.value.toInt(), effort.value.toInt()))
        quality.value = 80f
        effort.value = 5f
        assertEquals("Quality · 80", dialog.text(R.id.upscale_quality_label))
        assertEquals("Effort · 5", dialog.text(R.id.upscale_effort_label))
        told(dialog)
        dialog.go.performClick()
        assertEquals(80 to 5, choice!!.with.quality to choice!!.with.effort)
        // Set otherwise, they show with Keep it simple on too: nothing unseen changes a run.
        prefs.keepSimple = true
        dialog = sheet(listOf(book))
        assertTrue(dialog.shown(R.id.upscale_advanced))
        assertEquals(80f, dialog.findViewById<Slider>(R.id.upscale_quality)!!.value)
    }

    @Test
    fun inPlaceIsOffEachTimeAndFoldersSayWhatBecomesOfThem() {
        install(two)
        val dir = File(tmp.root, "Loose").apply { mkdirs() }
        File(dir, "1.png").writeBytes(FakeUpscaler.png(1, 100, 150))
        prefs.compactInPlace = true
        val dialog = sheet(emptyList(), listOf(dir))
        assertEquals("Loose", File(jobs.upscales.look(emptyList(), listOf(dir.absolutePath)).single().path).name)
        assertFalse("folders skip no hidden pages", dialog.shown(R.id.compact_skip_hidden))
        assertEquals(context.getString(R.string.upscale_in_place_folder_hint), dialog.text(R.id.compact_in_place_hint))
        assertFalse("as last left for Compact, whose pages can be got back", dialog.findViewById<MaterialSwitch>(R.id.compact_in_place)!!.isChecked)
        dialog.go.performClick()
        assertFalse(choice!!.inPlace)
        assertTrue("Compact's own stays", prefs.compactInPlace)
        assertEquals("what it read goes with it", 1, choice!!.with.books.single().pages!!.size)
        prefs.compactInPlace = false
        val both = sheet(listOf(zip("B.cbz", 100 to 150)), listOf(dir))
        assertTrue(both.shown(R.id.compact_skip_hidden))
        assertTrue(both.text(R.id.compact_in_place_hint)!!.startsWith(context.getString(R.string.compact_in_place_hint)))
        both.findViewById<MaterialSwitch>(R.id.compact_in_place)!!.isChecked = true
        idleUntil("the button") { both.go.isEnabled }
        both.go.performClick()
        assertTrue(choice!!.inPlace)
        assertFalse(prefs.compactInPlace)
    }

    // ------------------------------------------------------------------ models not here

    @Test
    fun modelsNotHereAreAskedForWithTheir2xAndNotNowGoesNowhere() {
        prefs.modelAsk = true
        // Near the cap for the 4x: some pages need its 2x.
        val book = zip("Book.cbz", 1000 to 1500, 2000 to 3000)
        library.setAiPicks(ref(book), AiPicks.NONE.with(AiStep.UPSCALE, four.id))
        val sheet = sheet(listOf(book))
        sheet.go.performClick()
        val ask = ShadowDialog.getLatestDialog() as AlertDialog
        val message = ask.findViewById<TextView>(android.R.id.message)!!.text.toString()
        assertTrue(message, ModelNames.short(four) in message && ModelNames.short(half) in message)
        ask.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idleUntil("it says it has not started") { ShadowToast.getTextOfLatestToast() != null }
        assertEquals("Not started. A model isn't downloaded.", ShadowToast.getTextOfLatestToast())
        assertNull(choice)
        assertTrue("still there, to pick another", sheet.isShowing)
    }

    @Test
    fun itGoesOnOnceTheModelsAreOnTheirWay() {
        prefs.modelAsk = true
        val arrive = CountDownLatch(1)
        ModelDownloads.client = { OkHttpClient.Builder().addInterceptor { arrive.await(); throw IOException("none") }.build() }
        try {
            // Only pages the 2x takes whole: no other model is asked for.
            val book = zip("Book.cbz", 1000 to 1500)
            library.setAiPicks(ref(book), AiPicks.NONE.with(AiStep.UPSCALE, four.id))
            val sheet = sheet(listOf(book))
            sheet.go.performClick()
            val ask = ShadowDialog.getLatestDialog() as AlertDialog
            assertFalse(ModelNames.short(half) in ask.findViewById<TextView>(android.R.id.message)!!.text.toString())
            assertNull("not before the answer", choice)
            ask.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            idleUntil("confirmed") { choice != null }
            assertFalse(sheet.isShowing)
            assertTrue(ModelDownloads.job(four.id) != null)
        } finally {
            arrive.countDown()
        }
    }
}
