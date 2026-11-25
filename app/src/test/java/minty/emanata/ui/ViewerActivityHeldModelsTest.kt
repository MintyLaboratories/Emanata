package minty.emanata.ui

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.ai.FakeModel
import minty.emanata.ai.Geometry
import minty.emanata.ai.HeldModels
import minty.emanata.ai.LibNcnn
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ReaderAi
import minty.emanata.ai.Session
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.reader.Fixtures
import minty.emanata.testing.idleUntil
import org.junit.After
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
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor

/** The reader's memory trims: hidden, the models held for a return stay open; on the background list they close. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityHeldModelsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).resumeMode = ResumeMode.NO
        // The holder the app's readers share ([ReaderAi.of]), closing on the calling thread and never timing out.
        ReaderAi.shared = HeldModels(Executor { it.run() }, { _, _ -> }, { 0L })
    }

    @After
    fun tearDown() {
        ReaderAi.shared = null
    }

    private fun open(): ViewerActivity {
        val pages = (0 until 3).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }
        val book = Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), *pages.toTypedArray())
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return viewer
    }

    /** A model let go by a reader before, held as the native runtime's: no native model opens in tests. */
    private fun heldModel(): FakeModel {
        val model = FakeModel()
        val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
        ReaderAi.shared!!.hold(upscale, LibNcnn, Session(model, Geometry(2, 0, 3), 48))
        return model
    }

    @Test
    fun hiddenTheReaderKeepsHeldModelsAndOnTheBackgroundListClosesThem() {
        val viewer = open()
        val model = heldModel()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("held while the book is open", model.closed)
        viewer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertFalse("held while hidden", model.closed)
        viewer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertTrue("closed on the background list", model.closed)
    }
}
