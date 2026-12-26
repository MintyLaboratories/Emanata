package minty.emanata.ui

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import minty.emanata.R
import minty.emanata.ai.AiLoad
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.BuiltInModels
import minty.emanata.ai.ChainKind
import minty.emanata.ai.DeviceModels
import minty.emanata.ai.PageClass
import minty.emanata.ai.DownloadFailure
import minty.emanata.ai.DownloadState
import minty.emanata.ai.FileSet
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.ModelNames
import minty.emanata.ai.ModelStore
import minty.emanata.ai.Models
import minty.emanata.ai.OfflineDownloads
import minty.emanata.ai.PageTimes
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.reader.Fixtures
import minty.emanata.testing.dropImported
import minty.emanata.testing.idleUntil
import minty.emanata.testing.imported
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.RandomAccessFile

/** The reader sheet's AI pickers: each model with what it does, slow ones only with advanced settings shown. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityAiChoicesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Picking a model starts its download: kept off the network and ended with the test. */
    @get:Rule
    val downloads = OfflineDownloads()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        // Every test's book is alike: what one kept for it must not reach the next.
        context.getSharedPreferences("library", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        ModelStore.of(context).root.deleteRecursively()
        // Pickers list models fastest first by this device's page times: none learned.
        PageTimes.of(context).clear()
    }

    @After
    fun tearDown() {
        PageTimes.of(context).clear()
        DeviceModels.gles = 0
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** One book for every reader a test opens: a like book elsewhere would have them ask whether it is a copy. */
    private val book by lazy {
        val pages = (0 until 3).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }
        Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), *pages.toTypedArray())
    }

    /** The folder [book] is in, as the reader keeps a folder's default chain by it. */
    private val folder: String get() = book.parent!!

    /** Opens [book] and waits until everything its open started is done: a late result (its ID, its direction) would land mid-test. */
    private fun open(): ViewerActivity = open(book)

    /** Opens [file] as [open] does [book]. */
    private fun open(file: File): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, file.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open and all its open started done") { progress.visibility != View.VISIBLE && viewer.openSettled() }
        assertTrue("book still opening", progress.visibility != View.VISIBLE && viewer.openSettled())
        return viewer
    }

    /** The upscale picker's dialog, opened from the sheet, and its rows. */
    private fun upscaleChoices(viewer: ViewerActivity): Pair<AlertDialog, List<View>> {
        ReaderSheet(viewer).tap(R.id.sheet_ai_upscale)
        val dialog = latestDialogOf(viewer) as AlertDialog
        return dialog to ModelPickerTest.rows(dialog)
    }

    @Test
    fun upscalersShowShortNamesAndTheSlowOnesWaitForAdvancedSettings() {
        val (dialog, rows) = upscaleChoices(open())
        val none = context.getString(R.string.ai_none)
        assertEquals(PickerRows.of(AiStep.UPSCALE, keepSimple = true, current = null, noneName = none).map { it.name }, rows.map(ModelPickerTest::name).map { it.removeSuffix(" (default)") })
        // The default runs, so it is checked.
        assertTrue(ModelPickerTest.checked(rows.first { ModelPickerTest.name(it) == "waifu2x 2× (default)" }))
        assertEquals(1, rows.count(ModelPickerTest::checked))
        dialog.dismiss()

        prefs.keepSimple = false
        val (_, all) = upscaleChoices(open())
        assertEquals(PickerRows.of(AiStep.UPSCALE, keepSimple = false, current = null, noneName = none).size, all.size)
        assertTrue(all.any { ModelPickerTest.name(it) == "Real-ESRGAN 2×" })
    }

    @Test
    fun theFastestHereComesFirst() {
        // Learned here: OpenComic 4x far faster than its catalog time, CuNNy's lightest far slower.
        PageTimes.of(context).keep(ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!, 100)
        PageTimes.of(context).keep(ModelCatalog.byId("cunny-faster-ds-rp")!!, 8_400)
        val (_, rows) = upscaleChoices(open())
        assertEquals("OpenComic 4×", ModelPickerTest.name(rows[1]))
    }

    @Test
    fun importedModelsComeFirstFastestFirst() {
        val store = ModelStore.of(context)
        try {
            store.imported("user-slow", "Mine, slow", AiStep.UPSCALE, pageMs = 60_000)
            store.imported("user-quick", "Mine, quick", AiStep.UPSCALE, pageMs = 5_000)
            // Learned here: OpenComic 4x far faster than either imported model (CuNNy's lightest far slower), still listed after them.
            PageTimes.of(context).keep(ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!, 100)
            PageTimes.of(context).keep(ModelCatalog.byId("cunny-faster-ds-rp")!!, 8_400)
            assertTrue(prefs.keepSimple)
            val (_, rows) = upscaleChoices(open())
            assertEquals(listOf(context.getString(R.string.ai_none), "Mine, quick", "Mine, slow", "OpenComic 4×"), rows.take(4).map(ModelPickerTest::name))
        } finally {
            store.dropImported()
        }
    }

    @Test
    fun pickingAModelRunsIt() {
        val (dialog, rows) = upscaleChoices(open())
        ModelPickerTest.tap(rows.first { ModelPickerTest.name(it) == "OpenComic 2×" })
        idle()
        assertFalse(dialog.isShowing)
        assertEquals("opencomic-ai-upscale-2x-compact-v2", Prefs(context).aiModel(AiStep.UPSCALE))
        assertTrue(Prefs(context).aiEnabled)
    }

    @Test
    fun aModelThisDeviceCannotRunShowsAsNoneAndStaysPicked() {
        val descreen = BuiltInModels.QUICK_DESCREEN
        prefs.keepSimple = false
        prefs.aiEnabled = true
        prefs.setAiModel(AiStep.DESCREEN, descreen.id)
        for (runs in listOf(false, true)) {
            DeviceModels.gles = if (runs) 0x00030001 else 0x00030000
            val shown = if (runs) "Emanata Quick Descreen" else "None"
            val viewer = open()
            assertEquals(runs, descreen in viewer.aiChainRun().orEmpty())
            val sheet = ReaderSheet(viewer)
            assertEquals(shown, sheet.view<TextView>(R.id.sheet_ai_descreen).text.toString())
            sheet.tap(R.id.sheet_ai_descreen)
            val rows = ModelPickerTest.rows(latestDialogOf(viewer) as AlertDialog)
            assertEquals(shown, ModelPickerTest.name(rows.single(ModelPickerTest::checked)))
            assertEquals(runs, rows.single { ModelPickerTest.name(it) == "Emanata Quick Descreen" }.findViewById<View>(R.id.ai_model_row).isEnabled)
            (latestDialogOf(viewer) as AlertDialog).dismiss()
            idle()
            assertEquals(descreen.id, Prefs(context).aiModel(AiStep.DESCREEN))
        }
    }

    @Test
    fun aLevelPickedOnASliderRunsForThisBookAndStaysPicked() {
        val viewer = open()
        // This book's own picks.
        val sheet = ReaderSheet(viewer).tap(R.id.btn_ai_book)
        sheet.tap(R.id.sheet_ai_upscale)
        val dialog = latestDialogOf(viewer) as AlertDialog
        val family = ModelPickerTest.rows(dialog).first { ModelPickerTest.name(it) == "Anime4K B (clean) 2×" }
        ModelPickerTest.slide(family, 3)
        idle()
        assertTrue(dialog.isShowing)
        dialog.dismiss()
        idle()
        // The book runs it; the default is untouched.
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, Prefs(context).aiModel(AiStep.UPSCALE))
        sheet.tap(R.id.sheet_ai_upscale)
        val again = ModelPickerTest.rows(latestDialogOf(viewer))
        val shown = again.first { ModelPickerTest.name(it) == "Anime4K B (clean) 2×" }
        assertEquals(3f, ModelPickerTest.slider(shown).value)
        assertTrue(ModelPickerTest.checked(shown))
    }

    @Test
    fun aPickerKeepsTheChainItOpenedOnWhenTheDirectionTurnsMeanwhile() {
        val manga = prefs.aiModel(AiStep.UPSCALE, ChainKind.MANGA)
        val viewer = open()
        val sheet = ReaderSheet(viewer).tap(R.id.sheet_ai_upscale)
        val dialog = latestDialogOf(viewer) as AlertDialog
        val family = ModelPickerTest.rows(dialog).first { ModelPickerTest.name(it) == "Anime4K B (clean) 2×" }
        ModelPickerTest.slide(family, 1)
        idle()
        // The book turns right to left (as a late direction detection does) while the picker shows Other's picks.
        sheet.tap(R.id.btn_dir_rtl)
        assertEquals(ChainKind.MANGA, viewer.aiKindRun())
        ModelPickerTest.slide(family, 3)
        idle()
        dialog.dismiss()
        idle()
        assertEquals("anime4k-b-vl", Prefs(context).aiModel(AiStep.UPSCALE, ChainKind.OTHER))
        assertEquals(manga, Prefs(context).aiModel(AiStep.UPSCALE, ChainKind.MANGA))
    }

    private val store get() = ModelStore.of(context)

    private fun level(id: String) = Models.byId(id) as FileSet

    /** Puts [id]'s files in the store as a finished download would. */
    private fun install(id: String) {
        val m = level(id)
        store.dir(m).mkdirs()
        for (f in m.files) {
            RandomAccessFile(File(store.dir(m), f.name), "rw").use { it.setLength(f.bytes) }
            File(store.dir(m), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    private fun asked(id: String) = ModelDownloads.state.value.states.containsKey(id)

    /**
     * Opens [viewer]'s upscale picker, lets the Anime4K B slider go at M, does [between], lets it go
     * at VL ([picked] then), does [atVl] and closes it; returns once VL's download, queued as it closed, failed offline.
     */
    private fun slideMThenVl(
        viewer: ViewerActivity = open(), picked: () -> String? = { Prefs(context).aiModel(AiStep.UPSCALE) }, between: () -> Unit = {}, atVl: () -> Unit = {}
    ) {
        val (dialog, rows) = upscaleChoices(viewer)
        val family = rows.first { ModelPickerTest.name(it) == "Anime4K B (clean) 2×" }
        ModelPickerTest.slide(family, 1)
        idle()
        between()
        ModelPickerTest.slide(family, 3)
        idle()
        assertEquals("anime4k-b-vl", picked())
        atVl()
        dialog.dismiss()
        idle()
        // Asking before downloads (the default): VL's waits for an OK.
        assertFalse(asked("anime4k-b-vl"))
        downloadAsk(viewer, "Anime4K B (clean) 2×, VL").getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        // VL's download, queued as the picker closed, fails offline.
        ModelDownloads.job("anime4k-b-vl")?.let { runBlocking { it.join() } }
        assertTrue(ModelDownloads.state.value.states["anime4k-b-vl"] is DownloadState.Failed)
    }

    /** The reader's dialog asking before [name]'s download. */
    private fun downloadAsk(viewer: ViewerActivity, name: String): AlertDialog {
        val ask = latestDialogOf(viewer) as AlertDialog
        assertTrue(ask.isShowing)
        assertEquals(askText(name), ask.findViewById<TextView>(android.R.id.message)!!.text.toString())
        return ask
    }

    /** What the dialog asking before [name]'s download says. */
    private fun askText(name: String): String {
        val size = ModelText.size(context, (Models.all().first { ModelNames.short(it) == name } as FileSet).bytes)
        return context.getString(R.string.ai_download_ask_msg, name, size)
    }

    /** How many of the reader's dialogs asking before [name]'s download show. */
    private fun asksShowing(viewer: ViewerActivity, name: String) = ShadowDialog.getShownDialogs().count {
        it.isShowing && it.shownBy(viewer) && it.findViewById<TextView>(android.R.id.message)?.text?.toString() == askText(name)
    }

    @Test
    fun aRowTapAsksOnce() {
        val viewer = open()
        val (_, rows) = upscaleChoices(viewer)
        ModelPickerTest.tap(rows.first { ModelPickerTest.name(it) == "OpenComic 2×" })
        idle()
        assertEquals(1, asksShowing(viewer, "OpenComic 2×"))
        downloadAsk(viewer, "OpenComic 2×").getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(0, asksShowing(viewer, "OpenComic 2×"))
    }

    @Test
    fun aPickNotConfirmedWaitsForAnOkAndSaysSo() {
        val viewer = open()
        val (dialog, rows) = upscaleChoices(viewer)
        ModelPickerTest.tap(rows.first { ModelPickerTest.name(it) == "OpenComic 2×" })
        idle()
        assertFalse(dialog.isShowing)
        val m = Models.byId("opencomic-ai-upscale-2x-compact-v2")!!
        downloadAsk(viewer, "OpenComic 2×").getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals("picked all the same", m.id, Prefs(context).aiModel(AiStep.UPSCALE))
        assertEquals(DownloadState.Failed(DownloadFailure.UNCONFIRMED), ModelDownloads.state.value.states[m.id])
        assertEquals(context.getString(R.string.ai_model_unconfirmed, "OpenComic 2×"), ReaderSheet(viewer).view<TextView>(R.id.sheet_ai_upscale).text.toString())
    }

    @Test
    fun theLevelPickedLastDownloadsAsThePickerCloses() {
        slideMThenVl(atVl = { assertFalse(asked("anime4k-b-m")) })
        assertFalse(asked("anime4k-b-m"))
        assertEquals(0L, store.bytesHeld(level("anime4k-b-m")))
    }

    @Test
    fun aLevelPassedOverStopsTheDownloadItsPickBroughtAtOnce() {
        slideMThenVl(
            // The pages shown ask for M, as the reader does for a model its chain runs.
            between = {
                ModelDownloads.start(store, level("anime4k-b-m"), optional = true)
                assertTrue(asked("anime4k-b-m"))
            },
            atVl = { assertFalse(asked("anime4k-b-m")) }
        )
        assertFalse(asked("anime4k-b-m"))
    }

    @Test
    fun aLevelPassedOverIsDeletedWhenItsPickDownloadedIt() {
        slideMThenVl(between = { install("anime4k-b-m") })
        idleUntil("the level deleted") { !store.dir(level("anime4k-b-m")).exists() }
    }

    @Test
    fun aLevelPassedOverStaysWhenTheOtherDefaultChainRunsIt() {
        prefs.setAiModel(AiStep.UPSCALE, "anime4k-b-m", ChainKind.MANGA)
        slideMThenVl(between = { install("anime4k-b-m") })
        assertTrue(store.installed(level("anime4k-b-m")))
    }

    @Test
    fun aLevelPassedOverStaysWhenTheBooksFolderRunsIt() {
        val library = Library(context)
        library.setFolderAiPicks(folder, AiPicks(mapOf(AiStep.UPSCALE to "anime4k-b-m")))
        val viewer = open()
        ReaderSheet(viewer).tap(R.id.btn_ai_book).dialog.dismiss()
        slideMThenVl(viewer, { library.aiPicks(BookIds.known(book)!!)!!.id(AiStep.UPSCALE) }, between = { install("anime4k-b-m") })
        assertTrue(store.installed(level("anime4k-b-m")))
    }

    @Test
    fun aLevelPassedOverKeepsTheDownloadStartedBeforeThePicker() {
        // Parts of a download the user started before, cut short.
        val m = level("anime4k-b-m")
        store.dir(m).mkdirs()
        store.part(m, m.files.first()).writeBytes(ByteArray(16))
        slideMThenVl()
        assertEquals(16L, store.bytesHeld(m))
    }

    private fun kindShown(sheet: ReaderSheet) = sheet.view<MaterialButtonToggleGroup>(R.id.sheet_ai_kind).checkedButtonId

    /** Picks OpenComic 2× in the sheet's upscale picker. */
    private fun pickOpenComic(viewer: ViewerActivity, sheet: ReaderSheet) {
        sheet.tap(R.id.sheet_ai_upscale)
        ModelPickerTest.tap(ModelPickerTest.rows(latestDialogOf(viewer)).first { ModelPickerTest.name(it) == "OpenComic 2×" })
        idle()
    }

    @Test
    fun aBookReadLeftToRightRunsEverythingElseAndAKindPickedGoesToItsFolder() {
        val viewer = open()
        val sheet = ReaderSheet(viewer)
        assertEquals(R.id.btn_ai_other, kindShown(sheet))
        assertEquals(View.VISIBLE, sheet.view<View>(R.id.sheet_ai_kind_row).visibility)
        assertTrue("whole folder by default", sheet.view<MaterialSwitch>(R.id.sheet_ai_kind_folder).isChecked)
        assertTrue(sheet.view<TextView>(R.id.sheet_ai_hint).text.contains(context.getString(R.string.ai_kind_auto_hint)))
        sheet.tap(R.id.btn_ai_manga)
        val library = Library(context)
        assertEquals(ChainKind.MANGA, library.folderChainKind(folder))
        assertNull(library.chainKind(BookIds.known(book)!!))
        assertEquals(R.id.btn_ai_manga, kindShown(sheet))
        assertFalse(sheet.view<TextView>(R.id.sheet_ai_hint).text.contains(context.getString(R.string.ai_kind_auto_hint)))
        // The pickers now change manga's default chain.
        pickOpenComic(viewer, sheet)
        assertEquals("opencomic-ai-upscale-2x-compact-v2", Prefs(context).aiModel(AiStep.UPSCALE, ChainKind.MANGA))
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, Prefs(context).aiModel(AiStep.UPSCALE, ChainKind.OTHER))
        assertTrue(Prefs(context).aiEnabled)
    }

    @Test
    fun keepItSimpleHidesEachChainsAdvancedStepOnly() {
        assertTrue(prefs.keepSimple)
        val sheet = ReaderSheet(open())
        fun shown(id: Int) = sheet.view<View>(id).visibility == View.VISIBLE
        // Everything else: Artifact removal shows, Descreen is advanced.
        assertEquals(R.id.btn_ai_other, kindShown(sheet))
        assertTrue(shown(R.id.sheet_ai_artifacts) && shown(R.id.sheet_ai_artifacts_label))
        assertFalse(shown(R.id.sheet_ai_descreen) || shown(R.id.sheet_ai_descreen_label))
        // Manga: Descreen shows, Artifact removal is advanced.
        sheet.tap(R.id.btn_ai_manga)
        assertTrue(shown(R.id.sheet_ai_descreen) && shown(R.id.sheet_ai_descreen_label))
        assertFalse(shown(R.id.sheet_ai_artifacts) || shown(R.id.sheet_ai_artifacts_label))
        assertTrue(shown(R.id.sheet_ai_upscale))
    }

    @Test
    fun aKindPickedForThisBookAloneLeavesItsFolderAlone() {
        val viewer = open()
        val sheet = ReaderSheet(viewer)
        val library = Library(context)
        val id = BookIds.known(book)!!
        // Off: the kind shown becomes the book's own.
        sheet.tap(R.id.sheet_ai_kind_folder)
        assertFalse(sheet.view<MaterialSwitch>(R.id.sheet_ai_kind_folder).isChecked)
        assertEquals(ChainKind.OTHER, library.chainKind(id))
        sheet.tap(R.id.btn_ai_manga)
        assertEquals(ChainKind.MANGA, library.chainKind(id))
        assertNull(library.folderChainKind(folder))
        // On again: the folder takes the book's kind, which the book no longer keeps.
        sheet.tap(R.id.sheet_ai_kind_folder)
        assertNull(library.chainKind(id))
        assertEquals(ChainKind.MANGA, library.folderChainKind(folder))
        assertEquals(R.id.btn_ai_manga, kindShown(sheet))
    }

    @Test
    fun turningTheFolderSwitchOffAndOnAgainChangesNothing() {
        val viewer = open()
        val sheet = ReaderSheet(viewer)
        val library = Library(context)
        sheet.tap(R.id.sheet_ai_kind_folder).tap(R.id.sheet_ai_kind_folder)
        assertTrue(sheet.view<MaterialSwitch>(R.id.sheet_ai_kind_folder).isChecked)
        assertNull(library.chainKind(BookIds.known(book)!!))
        assertNull("its books still follow their directions", library.folderChainKind(folder))
        assertEquals(R.id.btn_ai_other, kindShown(sheet))
    }

    @Test
    fun aBookReadRightToLeftRunsTheMangaChain() {
        prefs.readingDir = "rtl"
        prefs.detectDirection = false
        val viewer = open()
        val sheet = ReaderSheet(viewer)
        assertEquals(R.id.btn_ai_manga, kindShown(sheet))
        assertEquals("the reader runs it too", ChainKind.MANGA, viewer.aiKindRun())
        pickOpenComic(viewer, sheet)
        assertEquals("opencomic-ai-upscale-2x-compact-v2", Prefs(context).aiModel(AiStep.UPSCALE, ChainKind.MANGA))
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, Prefs(context).aiModel(AiStep.UPSCALE))
        // Its folder's kind wins over its direction.
        sheet.tap(R.id.btn_ai_other)
        assertEquals(R.id.btn_ai_other, kindShown(sheet))
        assertEquals(ChainKind.OTHER, Library(context).folderChainKind(folder))
        assertEquals(ChainKind.OTHER, viewer.aiKindRun())
    }

    @Test
    fun turningABookRightToLeftMakesItManga() {
        val viewer = open()
        val sheet = ReaderSheet(viewer)
        assertEquals(R.id.btn_ai_other, kindShown(sheet))
        assertEquals(ChainKind.OTHER, viewer.aiKindRun())
        assertNotEquals(PageClass.MANGA, viewer.aiShapeRun()?.pageClass)
        sheet.tap(R.id.btn_dir_rtl)
        assertEquals(R.id.btn_ai_manga, kindShown(sheet))
        assertEquals("the reader runs it too", ChainKind.MANGA, viewer.aiKindRun())
        assertEquals("read at B6", PageClass.MANGA, viewer.aiShapeRun()?.pageClass)
        sheet.tap(R.id.btn_dir_ttb)
        assertEquals("top to bottom reads as web", PageClass.WEB, viewer.aiShapeRun()?.pageClass)
    }

    /** A book of three pages whose ComicInfo says `<Manga>[manga]</Manga>`, alone in its folder. */
    private fun marked(manga: String): File {
        val info = "<?xml version=\"1.0\"?><ComicInfo><Manga>$manga</Manga></ComicInfo>".toByteArray()
        val pages = (0 until 3).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }
        return Fixtures.zip(File(tmp.newFolder(), "Marked v01.cbz"), *(pages + Fixtures.entry("ComicInfo.xml", info)).toTypedArray())
    }

    @Test
    fun aLeftToRightBookMarkedMangaReadsAtB6() {
        val viewer = open(marked("Yes"))
        idleUntil("its ComicInfo read") { viewer.aiShapeRun()?.pageClass == PageClass.MANGA }
        assertEquals("read left to right, on its chain", ChainKind.OTHER, viewer.aiKindRun())
    }

    @Test
    fun aRightToLeftMangaInAFolderReadLeftToRightStillReadsAtB6() {
        val book = marked("YesAndRightToLeft")
        Library(context).setFolderLayout(book.parent!!, FolderLayout.Direction("ltr"))
        val viewer = open(book)
        idleUntil("its ComicInfo read") { viewer.aiShapeRun()?.pageClass == PageClass.MANGA }
        assertEquals("read left to right, as its folder says", ChainKind.OTHER, viewer.aiKindRun())
    }

    @Test
    fun theLoadBarFollowsTheChainShown() {
        PageTimes.of(context).clear()
        val viewer = open()
        val sheet = ReaderSheet(viewer)
        val bar = sheet.view<AiLoadBar>(R.id.ai_load_bar)
        val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
        assertEquals(upscale.pageMs, bar.pageMs)
        assertEquals(AiLoadBar.describe(context, upscale.pageMs), bar.contentDescription)
        assertFalse("dimmed while image processing is off", bar.isEnabled)
        pickOpenComic(viewer, sheet)
        assertTrue(bar.isEnabled)
        assertEquals(ModelCatalog.byId("opencomic-ai-upscale-2x-compact-v2")!!.readingMs, bar.pageMs)
        // Manga's chain, still the default one.
        sheet.tap(R.id.btn_ai_manga)
        assertEquals(upscale.pageMs, bar.pageMs)
        // This book's own, with nothing picked.
        Prefs(context).aiEnabled = false
        sheet.tap(R.id.btn_ai_book)
        assertEquals(0L, bar.pageMs)
        assertTrue("the book's own runs", bar.isEnabled)
    }

    @Test
    fun theLoadBarSitsUnderTheModelPickers() {
        val sheet = ReaderSheet(open())
        val row = sheet.view<AiLoadBar>(R.id.ai_load_bar).parent as View
        val picker = sheet.view<View>(R.id.sheet_ai_upscale)
        val column = row.parent as ViewGroup
        assertTrue("in one column", picker.parent === column)
        assertEquals(column.indexOfChild(picker) + 1, column.indexOfChild(row))
    }

    @Test
    fun aHeavyChainNamesHeatAndBatterySaverOnlyWhileTheBatterySettingPausesAi() {
        val times = PageTimes.of(context)
        times.clear()
        try {
            val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
            prefs.aiEnabled = true
            val sheet = ReaderSheet(open())
            val both = context.getString(R.string.ai_chain_slow)
            val heat = context.getString(R.string.ai_chain_slow_heat)
            fun notes() = sheet.view<TextView>(R.id.sheet_ai_hint).text.lines()
            assertFalse("light: no note", notes().any { it == both || it == heat })
            // Heavy as learned on this device; each tap shows the chain again.
            times.keep(upscale, AiLoad.HEAVY_MS + 1)
            sheet.tap(R.id.btn_ai_manga)
            assertTrue(notes().contains(both))
            prefs.saverAi = false
            sheet.tap(R.id.btn_ai_other)
            assertTrue(notes().contains(heat))
            assertFalse(notes().contains(both))
            // With image processing off the default chain does not run: no note.
            prefs.aiEnabled = false
            sheet.tap(R.id.btn_ai_manga)
            assertFalse(notes().any { it == both || it == heat })
        } finally {
            times.clear()
        }
    }

    @Test
    fun aBookWithItsOwnModelsHidesTheDefaultChainChoice() {
        val viewer = open()
        val sheet = ReaderSheet(viewer).tap(R.id.btn_ai_manga).tap(R.id.btn_ai_book)
        assertEquals(View.GONE, sheet.view<View>(R.id.sheet_ai_kind_row).visibility)
        // Its own picks start from the manga chain it ran.
        Prefs(context).setAiModel(AiStep.DESCREEN, "opencomic-ai-descreen-hard-compact-v2", ChainKind.MANGA)
        sheet.tap(R.id.btn_ai_default)
        assertEquals(View.VISIBLE, sheet.view<View>(R.id.sheet_ai_kind_row).visibility)
        Prefs(context).aiEnabled = true
        sheet.tap(R.id.btn_ai_book)
        assertEquals("opencomic-ai-descreen-hard-compact-v2", Library(context).aiPicks(BookIds.known(book)!!)!!.id(AiStep.DESCREEN))
    }

    private val upscaler = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val openComic = ModelCatalog.byId("opencomic-ai-upscale-2x-compact-v2")!!
    private val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first()

    /** A folder's picks of [cleanup] alone. */
    private val cleaned = AiPicks(mapOf(AiStep.ARTIFACTS to cleanup.id))

    private fun scopeShown(sheet: ReaderSheet) = sheet.view<MaterialButtonToggleGroup>(R.id.sheet_ai_scope).checkedButtonId

    private fun hint(sheet: ReaderSheet) = sheet.view<TextView>(R.id.sheet_ai_hint).text.lines()

    private val everythingElse get() = ModelText.kind(context, ChainKind.OTHER)

    /** Another book named [name] in [dir]. */
    private fun another(dir: File, name: String): File =
        Fixtures.zip(File(dir, name), *(0 until 5).map { Fixtures.entry("q%02d.png".format(it), byteArrayOf(0)) }.toTypedArray())

    @Test
    fun modelsPickedForThisFolderRunForEveryBookInItAndNoneElsewhere() {
        prefs.aiEnabled = true
        val library = Library(context)
        val viewer = open()
        val sheet = ReaderSheet(viewer)
        assertEquals(R.id.btn_ai_default, scopeShown(sheet))
        sheet.tap(R.id.btn_ai_folder)
        assertEquals(R.id.btn_ai_folder, scopeShown(sheet))
        assertEquals("none picked yet", AiPicks(), library.folderAiPicks(folder))
        assertEquals("which changes nothing", listOf(upscaler), viewer.aiChainRun())
        assertEquals(View.GONE, sheet.view<View>(R.id.sheet_ai_kind_row).visibility)
        pickOpenComic(viewer, sheet)
        assertEquals("only the step picked", AiPicks(mapOf(AiStep.UPSCALE to openComic.id)), library.folderAiPicks(folder))
        assertEquals("the default stays", upscaler.id, Prefs(context).aiModel(AiStep.UPSCALE))
        assertNull(library.aiPicks(BookIds.known(book)!!))
        assertEquals(listOf(openComic), viewer.aiChainRun())

        val next = open(another(book.parentFile!!, "Sample v02.cbz"))
        assertEquals(listOf(openComic), next.aiChainRun())
        assertEquals(R.id.btn_ai_folder, scopeShown(ReaderSheet(next)))
        val elsewhere = open(another(tmp.newFolder(), "Other v01.cbz"))
        assertEquals(listOf(upscaler), elsewhere.aiChainRun())
        assertEquals(R.id.btn_ai_default, scopeShown(ReaderSheet(elsewhere)))
    }

    @Test
    fun modelsPickedInAnotherWindowRunOnceTheReaderIsTurnedTo() {
        prefs.aiEnabled = true
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        val viewer = controller.get()
        idleUntil("the book open") { viewer.pageAdapter != null && viewer.openSettled() }
        assertEquals(listOf(upscaler), viewer.aiChainRun())
        Library(context).setFolderAiPicks(folder, AiPicks(mapOf(AiStep.UPSCALE to openComic.id)))
        controller.windowFocusChanged(false).windowFocusChanged(true)
        assertEquals(listOf(openComic), viewer.aiChainRun())
    }

    @Test
    fun aClearedLibrarysModelsNoLongerRunForTheOpenBook() {
        prefs.aiEnabled = true
        val library = Library(context)
        library.setFolderAiPicks(folder, AiPicks(mapOf(AiStep.UPSCALE to openComic.id)))
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        val viewer = controller.get()
        idleUntil("the book open") { viewer.pageAdapter != null && viewer.openSettled() }
        assertEquals(listOf(openComic), viewer.aiChainRun())
        controller.pause().stop()
        library.clearLibraryData()
        controller.start().resume()
        idleUntil("the book open again") { viewer.pageAdapter != null && viewer.openSettled() }
        assertEquals(listOf(upscaler), viewer.aiChainRun())
    }

    @Test
    fun anImportedModelDeletedMeanwhileLeavesTheOpenBooksChain() {
        prefs.aiEnabled = true
        try {
            val mine = store.imported("user-9", "Mine", AiStep.ARTIFACTS, pageMs = 10)
            Library(context).setFolderAiPicks(folder, AiPicks(mapOf(AiStep.ARTIFACTS to mine.id)))
            val viewer = open()
            assertEquals(listOf(mine, upscaler), viewer.aiChainRun())
            store.dropImported()
            ModelDownloads.changed()
            idleUntil("the chain without it") { viewer.aiChainRun() == listOf(upscaler) }
        } finally {
            store.dropImported()
        }
    }

    @Test
    fun aBookMadeItsOwnStartsFromWhatItsFolderRuns() {
        prefs.aiEnabled = true
        val library = Library(context)
        library.setFolderAiPicks(folder, cleaned)
        val viewer = open()
        assertEquals(listOf(cleanup, upscaler), viewer.aiChainRun())
        val sheet = ReaderSheet(viewer).tap(R.id.btn_ai_book)
        assertEquals("nothing changes until a model is picked", listOf(cleanup, upscaler), viewer.aiChainRun())
        pickOpenComic(viewer, sheet)
        assertEquals("this book wins", listOf(cleanup, openComic), viewer.aiChainRun())
        assertEquals("over a folder left alone", cleaned, library.folderAiPicks(folder))
    }

    @Test
    fun aBookMadeItsOwnInAFolderWithoutAiStaysWithoutAi() {
        prefs.aiEnabled = true
        Library(context).setFolderAiPicks(folder, AiPicks.NONE)
        val viewer = open()
        assertEquals(emptyList<Any>(), viewer.aiChainRun())
        ReaderSheet(viewer).tap(R.id.btn_ai_book)
        assertEquals(AiPicks.NONE, Library(context).aiPicks(BookIds.known(book)!!))
        assertEquals(emptyList<Any>(), viewer.aiChainRun())
    }

    @Test
    fun defaultHandsABookBackToItsFolderFirstThenDropsTheFoldersModels() {
        prefs.aiEnabled = true
        val library = Library(context)
        library.setFolderAiPicks(folder, cleaned)
        val viewer = open()
        val sheet = ReaderSheet(viewer).tap(R.id.btn_ai_book)
        assertEquals(listOf(context.getString(R.string.ai_scope_book_in_folder_hint)), hint(sheet))
        sheet.tap(R.id.btn_ai_default)
        assertEquals("the folder's other books keep theirs", cleaned, library.folderAiPicks(folder))
        assertNull(library.aiPicks(BookIds.known(book)!!))
        assertEquals(R.id.btn_ai_folder, scopeShown(sheet))
        assertFalse(library.aiSuggestDeclined(folder))
        sheet.tap(R.id.btn_ai_default)
        assertNull(library.folderAiPicks(folder))
        assertEquals(R.id.btn_ai_default, scopeShown(sheet))
        assertEquals(listOf(upscaler), viewer.aiChainRun())
        assertTrue("removed by hand: not suggested again", library.aiSuggestDeclined(folder))
    }

    @Test
    fun aFolderWithNoModelPickedGoesBackToDefaultWithoutTurningSuggestionsDown() {
        val library = Library(context)
        val sheet = ReaderSheet(open()).tap(R.id.btn_ai_folder).tap(R.id.btn_ai_default)
        assertNull(library.folderAiPicks(folder))
        assertFalse(library.aiSuggestDeclined(folder))
        // Under a book's own picks too: Default is one tap away.
        sheet.tap(R.id.btn_ai_folder).tap(R.id.btn_ai_book).tap(R.id.btn_ai_default)
        assertEquals(R.id.btn_ai_default, scopeShown(sheet))
        assertNull(library.folderAiPicks(folder))
        assertFalse(library.aiSuggestDeclined(folder))
    }

    @Test
    fun thisFolderDropsTheBooksOwnModels() {
        prefs.aiEnabled = true
        val library = Library(context)
        library.setFolderAiPicks(folder, cleaned)
        val viewer = open()
        val sheet = ReaderSheet(viewer).tap(R.id.btn_ai_book)
        pickOpenComic(viewer, sheet)
        sheet.tap(R.id.btn_ai_folder)
        assertNull(library.aiPicks(BookIds.known(book)!!))
        assertEquals(cleaned, library.folderAiPicks(folder))
        assertEquals(listOf(cleanup, upscaler), viewer.aiChainRun())
    }

    @Test
    fun theHintNamesTheFoldersModelsAndWhichDefaultTheRestFollow() {
        prefs.aiEnabled = true
        val library = Library(context)
        library.setFolderAiPicks(folder, cleaned.with(AiStep.UPSCALE, null))
        val sheet = ReaderSheet(open())
        val named = "Artifact removal: ${ModelNames.short(cleanup)}, Upscale: None"
        assertEquals(
            listOf(context.getString(R.string.ai_scope_folder_hint, named), context.getString(R.string.ai_scope_folder_rest_hint, everythingElse)), hint(sheet)
        )
        library.setFolderAiPicks(folder, AiPicks.NONE)
        assertEquals("every step picked", 1, hint(ReaderSheet(open())).size)
        library.setFolderAiPicks(folder, AiPicks())
        assertEquals(listOf(context.getString(R.string.ai_scope_folder_empty_hint, everythingElse)), hint(ReaderSheet(open())))
    }

    @Test
    fun aFoldersModelsWaitWhileAiProcessingIsOffAndPickingOneTurnsItOn() {
        Library(context).setFolderAiPicks(folder, cleaned)
        val viewer = open()
        val sheet = ReaderSheet(viewer)
        assertEquals(emptyList<Any>(), viewer.aiChainRun())
        assertTrue(hint(sheet).contains(context.getString(R.string.ai_scope_default_off_hint)))
        assertFalse("dimmed", sheet.view<AiLoadBar>(R.id.ai_load_bar).isEnabled)
        pickOpenComic(viewer, sheet)
        assertTrue(Prefs(context).aiEnabled)
        assertTrue(sheet.view<AiLoadBar>(R.id.ai_load_bar).isEnabled)
        assertFalse(hint(sheet).contains(context.getString(R.string.ai_scope_default_off_hint)))
        assertEquals(listOf(cleanup, openComic), viewer.aiChainRun())
    }

    @Test
    fun modelsABookTookOverFromItsFolderWaitTooAndPickingOneTurnsAiOn() {
        val viewer = open()
        val library = Library(context)
        val id = BookIds.known(book)!!
        library.setAiPicks(BookRef(id, book.absolutePath), cleaned.copy(pauses = true))
        val sheet = ReaderSheet(viewer)
        assertEquals(R.id.btn_ai_book, scopeShown(sheet))
        assertTrue(hint(sheet).contains(context.getString(R.string.ai_scope_default_off_hint)))
        assertFalse("dimmed", sheet.view<AiLoadBar>(R.id.ai_load_bar).isEnabled)
        pickOpenComic(viewer, sheet)
        assertTrue(Prefs(context).aiEnabled)
        assertEquals(cleaned.copy(pauses = true).with(AiStep.UPSCALE, openComic.id), library.aiPicks(id))
        assertEquals(listOf(cleanup, openComic), viewer.aiChainRun())
    }

    /** Picks None in the upscale picker. */
    private fun pickNoUpscaler(viewer: ViewerActivity, sheet: ReaderSheet) {
        sheet.tap(R.id.sheet_ai_upscale)
        ModelPickerTest.tap(ModelPickerTest.rows(latestDialogOf(viewer)).first { ModelPickerTest.name(it) == context.getString(R.string.ai_none) })
        idle()
    }

    @Test
    fun noneForTheLastDefaultModelLeavesAiOnWhileAFolderRunsOne() {
        prefs.aiEnabled = true
        prefs.setAiModel(AiStep.UPSCALE, null, ChainKind.MANGA)
        val library = Library(context)
        library.setFolderAiPicks("/books/elsewhere", cleaned)
        val viewer = open()
        val sheet = ReaderSheet(viewer)
        pickNoUpscaler(viewer, sheet)
        assertTrue("a folder still runs a model", Prefs(context).aiEnabled)
        library.setFolderAiPicks("/books/elsewhere", AiPicks.NONE)
        pickOpenComic(viewer, sheet)
        pickNoUpscaler(viewer, sheet)
        assertFalse("nothing left to run", Prefs(context).aiEnabled)
    }

    /** Leaves both default chains without a model. */
    private fun noDefaultModels() = ChainKind.entries.forEach { prefs.setAiModel(AiStep.UPSCALE, null, it) }

    @Test
    fun noneForAFoldersLastModelTurnsAiOffOnceNothingElseRuns() {
        noDefaultModels()
        val library = Library(context)
        val viewer = open()
        val sheet = ReaderSheet(viewer).tap(R.id.btn_ai_folder)
        pickOpenComic(viewer, sheet)
        assertTrue("the pick turned it on", Prefs(context).aiEnabled)
        library.setFolderAiPicks("/books/elsewhere", cleaned)
        pickNoUpscaler(viewer, sheet)
        assertTrue("another folder still runs a model", Prefs(context).aiEnabled)
        library.setFolderAiPicks("/books/elsewhere", null)
        pickOpenComic(viewer, sheet)
        pickNoUpscaler(viewer, sheet)
        assertFalse("nothing left to run", Prefs(context).aiEnabled)
    }

    @Test
    fun droppingAFoldersModelsTurnsAiOffUnlessADefaultChainRunsOne() {
        prefs.aiEnabled = true
        val library = Library(context)
        library.setFolderAiPicks(folder, cleaned)
        val sheet = ReaderSheet(open()).tap(R.id.btn_ai_default)
        assertTrue("the default chains run models", Prefs(context).aiEnabled)
        noDefaultModels()
        library.setFolderAiPicks(folder, cleaned)
        sheet.tap(R.id.btn_ai_folder).tap(R.id.btn_ai_book).tap(R.id.btn_ai_default)
        assertEquals("back to the folder's", R.id.btn_ai_folder, scopeShown(sheet))
        assertTrue("its models still run", Prefs(context).aiEnabled)
        sheet.tap(R.id.btn_ai_default)
        assertNull(library.folderAiPicks(folder))
        assertFalse("nothing left to run", Prefs(context).aiEnabled)
    }

    @Test
    fun aFolderWithNoModelPickedLeavesAiProcessingAsItIs() {
        noDefaultModels()
        prefs.aiEnabled = true
        ReaderSheet(open()).tap(R.id.btn_ai_folder).tap(R.id.btn_ai_default)
        assertTrue(Prefs(context).aiEnabled)
    }

    @Test
    fun modelsABookTookOverFromItsFolderTurnAiOffAsTheyGo() {
        noDefaultModels()
        val viewer = open()
        val library = Library(context)
        val own = BookRef(BookIds.known(book)!!, book.absolutePath)
        library.setAiPicks(own, AiPicks(pauses = true))
        val sheet = ReaderSheet(viewer)
        pickOpenComic(viewer, sheet)
        assertTrue(Prefs(context).aiEnabled)
        pickNoUpscaler(viewer, sheet)
        assertFalse("None for its last model", Prefs(context).aiEnabled)
        pickOpenComic(viewer, sheet)
        sheet.tap(R.id.btn_ai_default)
        assertNull(library.aiPicks(own.id))
        assertFalse("its models dropped", Prefs(context).aiEnabled)
    }

    @Test
    fun aBookAnotherAppHandedOverHasNoFolderToPickFor() {
        val copy = book.copyTo(File(File(context.cacheDir, "opened").apply { mkdirs() }, book.name), overwrite = true)
        // What a folder of the same path keeps is not this copy's.
        Library(context).setFolderAiPicks(copy.parent!!, cleaned)
        prefs.aiEnabled = true
        val viewer = open(copy)
        val sheet = ReaderSheet(viewer)
        assertFalse(sheet.view<View>(R.id.btn_ai_folder).isEnabled)
        assertTrue(sheet.view<View>(R.id.btn_ai_default).isEnabled)
        assertEquals(R.id.btn_ai_default, scopeShown(sheet))
        assertEquals(listOf(upscaler), viewer.aiChainRun())
    }
}
