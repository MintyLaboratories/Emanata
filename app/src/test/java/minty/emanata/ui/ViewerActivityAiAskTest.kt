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
import minty.emanata.R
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
import java.io.File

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

    private val book by lazy {
        Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), *(0 until 4).map { Fixtures.entry("p%02d.png".format(it), TestImages.png(40, 60)) }.toTypedArray())
    }

    private fun open(): ActivityController<ViewerActivity> {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val c = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().windowFocusChanged(true)
        idleUntil("the book open") { c.get().findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && c.get().openSettled() }
        return c
    }

    private fun message(d: android.app.Dialog) = d.findViewById<TextView>(android.R.id.message)?.text?.toString()

    /** The dialogs [viewer] showed asking before the default upscaler's download. */
    private fun asks(viewer: ViewerActivity): List<AlertDialog> {
        val text = context.getString(R.string.ai_download_ask_msg, ModelNames.short(upscale), ModelText.size(context, upscale.bytes))
        return ShadowDialog.getShownDialogs().filter { it.shownBy(viewer) && message(it) == text }.map { it as AlertDialog }
    }

    /** Waits for the reader's own ask, the one dialog of its kind so far. */
    private fun asked(viewer: ViewerActivity): AlertDialog {
        idleUntil("the reader asks for the model its pages need") { asks(viewer).any { it.isShowing } }
        return asks(viewer).single()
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

    @Test
    fun pageInfoOffersAllowForAHeldModel() {
        val viewer = open().get()
        asked(viewer).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        viewer.showPageActions(0)
        idle()
        val menu = latestDialogOf(viewer) as AlertDialog
        menu.findViewById<android.view.ViewGroup>(R.id.page_actions_rows)!!.let { rows ->
            (0 until rows.childCount).map { rows.getChildAt(it) }.single { it.tag == PageAction.PAGE_INFO }
        }.performClick()
        idleUntil("Page info shown") { latestDialogOf(viewer) !== menu && !message(latestDialogOf(viewer)).isNullOrEmpty() }
        val info = latestDialogOf(viewer) as AlertDialog
        val text = message(info)!!
        assertTrue(text, text.contains(context.getString(R.string.page_info_ai_held, ModelNames.short(upscale))))
        val allow = info.getButton(AlertDialog.BUTTON_NEUTRAL)
        assertEquals(context.getString(R.string.page_info_ai_allow), allow.text.toString())
        allow.performClick()
        idle()
        assertNotEquals("Allow starts it", held, state())
        assertEquals("no second ask", 1, asks(viewer).size)
    }
}
