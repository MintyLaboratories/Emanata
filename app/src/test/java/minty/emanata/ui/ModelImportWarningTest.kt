package minty.emanata.ui

import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.children
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.ai.FakeModel
import minty.emanata.ai.FakeRuntime
import minty.emanata.ai.ImportState
import minty.emanata.ai.ImportWarning
import minty.emanata.ai.LibNcnn
import minty.emanata.ai.ModelImports
import minty.emanata.ai.ModelMemory
import minty.emanata.ai.ModelRefusal
import minty.emanata.ai.ModelStore
import minty.emanata.ai.UserModels
import minty.emanata.ai.fakeFiles
import minty.emanata.testing.close
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Importing a model the check warns of as slow: Import anyway goes on to naming it, Cancel or Back drops it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ModelImportWarningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val store get() = ModelStore.of(context)

    @Before
    fun setUp() {
        // The app's start tidies the store on the imports' thread: done before this test writes it.
        ModelImports.settle()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        store.root.deleteRecursively()
        UserModels.load(store)
        ModelImports.cancel()
        // Every tile takes 2 s on the check's clock: a page of about a minute, warned of as slow.
        val now = AtomicLong()
        ModelImports.clock = now::get
        ModelImports.runtime = FakeRuntime(gpu = null, make = { onGpu, _ -> FakeModel(onGpu = onGpu, onRun = { now.addAndGet(2_000) }) })
        ModelImports.memory = { Long.MAX_VALUE }
    }

    @After
    fun tearDown() {
        // Stopped, it no longer shows this test's import states in the next test's dialogs.
        manager?.pause()?.stop()?.destroy()
        ModelImports.cancel()
        ModelImports.runtime = LibNcnn
        ModelImports.memory = ModelMemory::of
        ModelImports.clock = SystemClock::elapsedRealtime
        store.root.deleteRecursively()
        UserModels.load(store)
    }

    private fun pair(name: String): List<Uri> {
        val dir = tmp.newFolder()
        val files = fakeFiles(dir)
        val param = File(dir, "$name.param").also { files.param.renameTo(it) }
        val bin = File(dir, "$name.bin").also { files.bin.renameTo(it) }
        return listOf(Uri.fromFile(param), Uri.fromFile(bin))
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The model manager, open. */
    private var manager: ActivityController<ModelsActivity>? = null

    /** The model manager open, with a slow model checked: its warning shown. */
    private fun warned(): Pair<ImportState.Fit, AlertDialog> {
        manager = Robolectric.buildActivity(ModelsActivity::class.java).setup()
        ModelImports.start(context, pair("Slow lines"))
        // The check's thread sets the state before the main thread hears of it: wait for the dialog too.
        idleUntil("the slow model's warning") { (ModelImports.state.value as? ImportState.Fit)?.warned == true && warning() != null }
        val fit = ModelImports.state.value as ImportState.Fit
        val dialog = warning()
        assertNotNull("the warning", dialog)
        return fit to dialog!!
    }

    /** The latest dialog when it is the warning, showing; else null. */
    private fun warning(): AlertDialog? = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf {
        it.isShowing && it.getButton(AlertDialog.BUTTON_POSITIVE)?.text?.toString() == context.getString(R.string.ai_import_anyway)
    }

    @Test
    fun theWarningSaysWhyAndOffersImportAnywayOrCancel() {
        val (fit, dialog) = warned()
        assertEquals(setOf(ImportWarning.SLOW), fit.warnings)
        assertEquals("Import Slow lines anyway?", dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        val text = dialog.findViewById<TextView>(android.R.id.message)!!.text.toString()
        assertEquals(context.getString(R.string.ai_import_warn_slow, ModelText.pageSeconds(fit), 30L), text)
        assertEquals(context.getString(R.string.ai_import_anyway), dialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals(context.getString(R.string.cancel), dialog.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
    }

    @Test
    fun importAnywayGoesOnToItsBeforeAndAfterThenToNamingIt() {
        val (fit, dialog) = warned()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(fit.copy(accepted = true), ModelImports.state.value)
        val preview = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(preview.isShowing)
        assertNotNull("the before and after", preview.findViewById(R.id.import_preview_list))
        preview.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val named = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(named.isShowing)
        assertNotNull("the naming dialog", named.findViewById(R.id.import_name))
        assertTrue(store.staging(fit.id).isDirectory)
    }

    @Test
    fun cancelDropsIt() {
        val (fit, dialog) = warned()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(ImportState.Idle, ModelImports.state.value)
        // The drop is queued with the imports' work: wait for it.
        ModelImports.settle()
        assertFalse(store.staging(fit.id).exists())
        assertTrue(UserModels.all.isEmpty())
    }

    @Test
    fun backCancelsToo() {
        val (fit, dialog) = warned()
        dialog.onBackPressed()
        idle()
        assertEquals(ImportState.Idle, ModelImports.state.value)
        assertFalse(dialog.isShowing)
        // The drop is queued with the imports' work: wait for it.
        ModelImports.settle()
        assertFalse(store.staging(fit.id).exists())
    }

    @Test
    fun rotatingKeepsTheWarningAndTheModel() {
        val (fit, dialog) = warned()
        manager!!.recreate()
        idle()
        assertFalse(dialog.isShowing)
        assertEquals(fit, ModelImports.state.value)
        assertTrue(store.staging(fit.id).isDirectory)
        val again = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(again !== dialog && again.isShowing)
        assertEquals("Import Slow lines anyway?", again.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
    }

    @Test
    fun rotatingOnceAcceptedKeepsTheBeforeAndAfterAndTheModel() {
        val (fit, dialog) = warned()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val preview = ShadowDialog.getLatestDialog() as AlertDialog
        manager!!.recreate()
        idle()
        assertEquals(fit.copy(accepted = true), ModelImports.state.value)
        assertTrue(store.staging(fit.id).isDirectory)
        val again = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(again !== preview && again.isShowing)
        assertNotNull("the before and after", again.findViewById(R.id.import_preview_list))
    }

    /** The model manager naming a model that can run at two steps, its name typed over and its second step picked: the dialog, and what it holds. */
    private fun named(): Pair<AlertDialog, Pair<String, String>> {
        // One that keeps the page's size can run at two steps.
        val now = AtomicLong()
        ModelImports.clock = now::get
        ModelImports.runtime = FakeRuntime(gpu = null, make = { onGpu, _ -> FakeModel(scale = 1, onGpu = onGpu, onRun = { now.addAndGet(2_000) }) })
        val (_, dialog) = warned()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val naming = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals("Slow lines", naming.findViewById<TextView>(R.id.import_name)!!.text.toString())
        naming.findViewById<TextView>(R.id.import_name)!!.text = "Ink cleaner"
        val dots = context.getString(R.string.ai_step_descreen)
        naming.findViewById<RadioGroup>(R.id.import_steps)!!.children.first { (it as RadioButton).text.toString() == dots }.performClick()
        return naming to ("Ink cleaner" to dots).also { assertEquals(it, naming.holds()) }
    }

    /** The name and the step in this naming dialog. */
    private fun AlertDialog.holds(): Pair<String, String> {
        val steps = findViewById<RadioGroup>(R.id.import_steps)!!
        return findViewById<TextView>(R.id.import_name)!!.text.toString() to steps.findViewById<RadioButton>(steps.checkedRadioButtonId).text.toString()
    }

    @Test
    fun rotatingWhileNamingItKeepsTheNameTypedAndTheStepPicked() {
        val (naming, typed) = named()
        manager!!.recreate()
        idle()
        val again = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(again !== naming && again.isShowing)
        assertEquals(typed, again.holds())
    }

    @Test
    fun aScreenGoneBeforeItShowsTheNamingAgainKeepsWhatWasTyped() {
        val (naming, typed) = named()
        val state = Bundle()
        manager!!.saveInstanceState(state).close()
        val unseen = Robolectric.buildActivity(ModelsActivity::class.java).create(state)
        idle()
        assertTrue("not shown yet", ShadowDialog.getLatestDialog() === naming)
        val kept = Bundle()
        unseen.saveInstanceState(kept).destroy()
        manager = Robolectric.buildActivity(ModelsActivity::class.java).setup(kept)
        idle()
        val again = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(again !== naming && again.isShowing)
        assertEquals(typed, again.holds())
    }

    @Test
    fun theSlowWarningSaysThePageTime() {
        val fit = ImportState.Fit("user-1", "Slow lines", 2, 44_600, warnings = setOf(ImportWarning.SLOW))
        val text = ModelText.warnings(context, fit)
        assertEquals(context.getString(R.string.ai_import_warn_slow, 45L, 30L), text)
        assertTrue(text, text.contains("about 45 s") && text.contains("more than 30 s"))
        assertTrue(fit.warned)
        assertFalse(fit.copy(accepted = true).warned)
        assertFalse(fit.copy(warnings = emptySet()).warned)
        // Just past the limit: never "about 30 s, more than 30 s".
        assertTrue(ModelText.warnings(context, fit.copy(pageMs = 30_001)).contains("about 31 s"))
    }

    @Test
    fun theNamingSaysTheSecondsTheWarningSaid() {
        val slow = ImportState.Fit("user-1", "Slow", 2, 30_400, warnings = setOf(ImportWarning.SLOW))
        assertTrue(ModelText.warnings(context, slow).contains("about 31 s"))
        assertEquals(31L, ModelText.pageSeconds(slow.copy(accepted = true)))
        assertEquals("not warned of: to the nearest", 30L, ModelText.pageSeconds(slow.copy(warnings = emptySet())))
        assertEquals(30L, ModelText.pageSeconds(slow.copy(pageMs = 29_600, warnings = emptySet())))
    }

    @Test
    fun aModelPastTheReadersLimitIsRefusedSayingSo() {
        val text = ModelText.refusal(context, ImportState.Refused("Glacial", ModelRefusal.TOO_SLOW, 0, 0, 150_000))
        assertTrue(text, text.contains("about 150 s") && text.contains("120 s") && text.contains("none of its pages could show"))
    }
}
