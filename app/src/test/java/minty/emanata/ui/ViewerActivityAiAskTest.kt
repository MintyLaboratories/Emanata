package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import minty.emanata.R
import minty.emanata.ai.AiStep
import minty.emanata.ai.CatalogModel
import minty.emanata.ai.ChainKind
import minty.emanata.ai.DownloadFailure
import minty.emanata.ai.DownloadState
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.ModelNames
import minty.emanata.ai.ModelStore
import minty.emanata.ai.OfflineDownloads
import minty.emanata.data.PageAction
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.TwoPage
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.RandomAccessFile

/** Under "Ask before each download", the reader asks once per reader for a model it starts itself; Page info's Allow gives the OK. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityAiAskTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** AI on asks for the default upscaler: kept off the network. */
    @get:Rule
    val downloads = OfflineDownloads()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val held = DownloadState.Failed(DownloadFailure.UNCONFIRMED)

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().clear().commit()
        ModelStore.of(context).root.deleteRecursively()
        val prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        prefs.detectDirection = false
        prefs.twoPage = TwoPage.OFF
        prefs.aiEnabled = true
        assertTrue("asks by default", prefs.modelAsk)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private val book by lazy { bookOf(40, 60) }

    /** A book of [pages] pages of [width] x [height]. */
    private fun bookOf(width: Int, height: Int, pages: Int = 4): File =
        Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), *(0 until pages).map { Fixtures.entry("p%02d.png".format(it), TestImages.png(width, height)) }.toTypedArray())

    private fun open(file: File = book): ActivityController<ViewerActivity> {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, file.absolutePath)
        val c = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().windowFocusChanged(true)
        idleUntil("the book open") { c.get().findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && c.get().openSettled() }
        return c
    }

    private fun message(d: android.app.Dialog) = d.findViewById<TextView>(android.R.id.message)?.text?.toString()

    /** The dialogs [viewer] showed asking before [m]'s download alone (by default the default upscaler's). */
    private fun asks(viewer: ViewerActivity, m: CatalogModel = upscale): List<AlertDialog> {
        val text = context.getString(R.string.ai_download_ask_msg, ModelNames.short(m), ModelText.size(context, m.bytes))
        return ShadowDialog.getShownDialogs().filter { it.shownBy(viewer) && message(it) == text }.map { it as AlertDialog }
    }

    /** Waits for the reader's own ask for [m], the one dialog of its kind so far. */
    private fun asked(viewer: ViewerActivity, m: CatalogModel = upscale): AlertDialog {
        idleUntil("the reader asks for the model its pages need") { asks(viewer, m).any { it.isShowing } }
        return asks(viewer, m).single()
    }

    private fun state() = ModelDownloads.state.value.states[upscale.id]

    @Test
    fun theReaderAsksOnceForAModelItStartsAndNotNowHoldsItUntilTheNextReader() {
        val first = open()
        asked(first.get()).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(held, state())
        assertEquals("not asked again in this reader", 1, asks(first.get()).size)
        first.pause().stop().destroy()
        idle()

        val next = open()
        asked(next.get()).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertNotEquals("Download starts it", held, state())
    }

    /** The dialogs [viewer] showed asking before any model's download. */
    private fun allAsks(viewer: ViewerActivity): List<AlertDialog> {
        val end = context.getString(R.string.ai_download_ask_msg, "", "").substringAfterLast(" from ")
        return ShadowDialog.getShownDialogs().filter { it.shownBy(viewer) && message(it)?.endsWith(end) == true }.map { it as AlertDialog }
    }

    @Test
    fun twoModelsMissingAreAskedForInOneDialogOncePerReader() {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first()
        val prefs = Prefs(context)
        for (kind in ChainKind.entries) prefs.setAiModel(AiStep.ARTIFACTS, cleanup.id, kind)
        val both = context.getString(
            R.string.ai_download_ask_msg, "${ModelNames.short(cleanup)}, ${ModelNames.short(upscale)}", ModelText.size(context, cleanup.bytes + upscale.bytes)
        )
        repeat(2) {
            val c = open()
            val viewer = c.get()
            idleUntil("the reader asks for the models its pages need") { allAsks(viewer).isNotEmpty() }
            assertEquals(listOf(both), allAsks(viewer).map(::message))
            allAsks(viewer).single().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            idle()
            val tried = putOff(1)
            viewer.findViewById<ViewPager2>(R.id.viewer_pager).setCurrentItem(1, false)
            idleUntil("page 2 put off for the held models") { putOff(1) > tried }
            idle()
            assertEquals("not asked again in this reader", 1, allAsks(viewer).size)
            c.pause().stop().destroy()
            idle()
        }
    }

    @Test
    fun pageInfoOffersAllowForAHeldModel() {
        val viewer = open().get()
        asked(viewer).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        val info = pageInfo(viewer)
        val text = message(info)!!
        assertTrue(text, text.contains(context.getString(R.string.page_info_ai_held, ModelNames.short(upscale))))
        val allow = info.getButton(AlertDialog.BUTTON_NEUTRAL)
        assertEquals(context.getString(R.string.page_info_ai_allow), allow.text.toString())
        allow.performClick()
        idle()
        assertNotEquals("Allow starts it", held, state())
        assertEquals("no second ask", 1, asks(viewer).size)
    }

    @Test
    fun pageInfoOffersAllowForAHeldFallbackTwoX() {
        val two = ModelCatalog.byId("opencomic-ai-upscale-2x-compact-v2")!!
        val prefs = Prefs(context)
        for (kind in ChainKind.entries) prefs.setAiFallback(two.id, kind)
        ModelDownloads.start(ModelStore.of(context), two)
        assertEquals("held for the OK", held, ModelDownloads.state.value.states[two.id])
        val viewer = open().get()
        asked(viewer).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        val info = pageInfo(viewer)
        val text = message(info)!!
        assertTrue(text, text.contains(context.getString(R.string.page_info_ai_held, "${ModelNames.short(upscale)}, ${ModelNames.short(two)}")))
        info.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        idle()
        assertNotEquals("Allow starts the 2x fallback too", held, ModelDownloads.state.value.states[two.id])
    }

    /** Puts [m]'s files in the store as a finished download would. */
    private fun install(m: CatalogModel) {
        val store = ModelStore.of(context)
        store.dir(m).mkdirs()
        for (f in m.files) {
            RandomAccessFile(File(store.dir(m), f.name), "rw").use { it.setLength(f.bytes) }
            File(store.dir(m), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    /** Pages of 1500 x 1500 shown at 2000 px: the 4x output (36 MP) passes the 32 MP cap, so its 2x choice runs. */
    @Test
    @Config(qualifiers = "w1000dp-h2000dp-xhdpi")
    fun aTwoXChoiceIsAskedForInEachReaderAndAllowedFromPageInfo() {
        val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
        val two = ModelCatalog.twoX(four)!!
        val prefs = Prefs(context)
        for (kind in ChainKind.entries) prefs.setAiModel(AiStep.UPSCALE, four.id, kind)
        install(four)
        val big = bookOf(1500, 1500, pages = 2)
        val first = open(big)
        asked(first.get(), two).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(held, ModelDownloads.state.value.states[two.id])
        val tried = putOff(1)
        first.get().findViewById<ViewPager2>(R.id.viewer_pager).setCurrentItem(1, false)
        idleUntil("page 2 put off for the held 2x") { putOff(1) > tried }
        idle()
        assertEquals("not asked again in this reader", 1, asks(first.get(), two).size)
        first.pause().stop().destroy()
        idle()

        val next = open(big).get()
        asked(next, two).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals("Not now holds it", held, ModelDownloads.state.value.states[two.id])
        val info = pageInfo(next)
        val text = message(info)!!
        assertTrue(text, text.contains(context.getString(R.string.page_info_ai_held, ModelNames.short(two))))
        info.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        idle()
        assertNotEquals("Allow starts it", held, ModelDownloads.state.value.states[two.id])
    }

    /** How many times the reader's AI put off page [index] so far. */
    private fun putOff(index: Int) = ShadowLog.getLogsForTag("ReaderAi").count { it.msg == "page $index: put off" }

    /** Opens Page info of [viewer]'s first page and returns its dialog. */
    private fun pageInfo(viewer: ViewerActivity): AlertDialog {
        viewer.showPageActions(0)
        idle()
        val menu = latestDialogOf(viewer) as AlertDialog
        menu.findViewById<android.view.ViewGroup>(R.id.page_actions_rows)!!.let { rows ->
            (0 until rows.childCount).map { rows.getChildAt(it) }.single { it.tag == PageAction.PAGE_INFO }
        }.performClick()
        idleUntil("Page info shown") { latestDialogOf(viewer) !== menu && !message(latestDialogOf(viewer)).isNullOrEmpty() }
        return latestDialogOf(viewer) as AlertDialog
    }
}
