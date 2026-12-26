package minty.emanata.ui

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import minty.emanata.R
import kotlinx.coroutines.runBlocking
import minty.emanata.ai.BuiltInModels
import minty.emanata.ai.CatalogModel
import minty.emanata.ai.DeviceModels
import minty.emanata.ai.DownloadFailure
import minty.emanata.ai.DownloadState
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.OfflineDownloads
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelImports
import minty.emanata.ai.ModelNames
import minty.emanata.ai.ModelStore
import minty.emanata.ai.Models
import minty.emanata.ai.PageTimes
import minty.emanata.ai.ShaderCatalog
import minty.emanata.ai.UserModel
import minty.emanata.ai.UserModels
import minty.emanata.ai.AiStep
import minty.emanata.data.Prefs
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.RandomAccessFile

/** The model manager: a row per catalog model with its details, state and action, and its attribution. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ModelsActivityTest {

    /** A Download tap starts a download: kept off the network and ended with the test. */
    @get:Rule
    val downloads = OfflineDownloads()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var store: ModelStore

    @Before
    fun setUp() {
        // The app's start tidies the store on the imports' thread: done before this test writes it.
        ModelImports.settle()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        store = ModelStore.of(context)
        store.root.deleteRecursively()
        UserModels.load(store)
        // Rows state this device's page times: none learned before or after a test.
        PageTimes.of(context).clear()
    }

    @After
    fun tearDown() {
        store.root.deleteRecursively()
        UserModels.load(store)
        PageTimes.of(context).clear()
    }

    @Test
    fun theImportSaysToTrustItsModels() {
        val text = open().findViewById<TextView>(R.id.models_import_trust)
        assertTrue(text.isShown)
        assertEquals("Only import models you trust", text.text.toString())
    }

    /** An imported model named [name] at [step], taken in. */
    private fun imported(id: String, name: String, step: AiStep): UserModel {
        val files = store.userFiles(store.staging(id).apply { mkdirs() })
        files.param.writeText("7767517")
        files.bin.writeBytes(ByteArray(2048))
        val m = UserModel(id, name, step, if (step == AiStep.UPSCALE) 2 else 1, 12_000, files.param.length(), 2048, "a".repeat(64), "b".repeat(64))
        store.saveUser(m)
        UserModels.load(store)
        return m
    }

    private fun install(m: CatalogModel) {
        for (f in m.files) {
            store.dir(m).mkdirs()
            RandomAccessFile(File(store.dir(m), f.name), "rw").use { it.setLength(f.bytes) }
            File(store.dir(m), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    /** Every model row in screen order, card by card; not the cover text detector's. */
    private fun allRows(activity: ModelsActivity): List<View> {
        val list = activity.findViewById<LinearLayout>(R.id.models_list)
        return (0 until list.childCount).map { list.getChildAt(it) }.filter { it.id != R.id.cover_text_card }.flatMap { v ->
            val box = v.findViewById<LinearLayout>(R.id.card_rows) ?: return@flatMap emptyList()
            (0 until box.childCount).map { box.getChildAt(it) }
        }
    }

    /** The catalog's single models' rows and those after them: built-in filters and sets in levels left out, wherever their step puts them. */
    private fun rows(activity: ModelsActivity): List<View> = allRows(activity).filter { title(it) !in firstRows }

    private val firstRows: Set<String> get() = (BuiltInModels.all + ModelCatalog.jpegLevels).map { ModelNames.short(context, it) }.toSet()

    private val builtIn: Set<String> get() = BuiltInModels.all.map(ModelNames::short).toSet()

    private fun title(row: View) = row.findViewById<TextView>(R.id.title).text.toString()

    /** The row of the model with [id]: rows follow [Models.forStep], step by step. */
    private fun row(activity: ModelsActivity, id: String): View {
        val at = AiStep.entries.flatMap { Models.forStep(it) }.indexOfFirst { it.id == id }
        assertTrue(id, at >= 0)
        return allRows(activity)[at]
    }

    private fun open(): ModelsActivity {
        val activity = Robolectric.buildActivity(ModelsActivity::class.java).setup().get()
        // The state shows once read off the main thread.
        idleUntil("every model row's state") {
            allRows(activity).filter { title(it) !in builtIn }.all { it.findViewById<MaterialButton>(R.id.action).text.isNotEmpty() } &&
                allRows(activity).filter { title(it) in builtIn }.all { it.findViewById<TextView>(R.id.status).text.isNotEmpty() }
        }
        return activity
    }

    @Test
    fun everyCatalogModelHasARowUnderItsStep() {
        Prefs(context).keepSimple = false
        val activity = open()
        val rows = allRows(activity)
        val all = AiStep.entries.flatMap { Models.forStep(it) }
        assertEquals(BuiltInModels.all.size + ModelCatalog.jpegLevels.size + ModelCatalog.all.size + ShaderCatalog.all.size, rows.size)
        for ((m, row) in all.zip(rows)) {
            assertEquals(View.VISIBLE, row.visibility)
            assertEquals(ModelNames.short(context, m), row.findViewById<TextView>(R.id.title).text.toString())
            // Scale only: size and license show once the row is tapped.
            assertEquals("${m.scale}×", row.findViewById<TextView>(R.id.subtitle).text.toString())
            assertEquals(View.GONE, row.findViewById<View>(R.id.model_info).visibility)
            val blurb = row.findViewById<TextView>(R.id.blurb)
            assertEquals(ModelText.blurb(activity, m), blurb.text.toString())
            assertEquals(m.id, blurb.text.isNotEmpty(), blurb.visibility == View.VISIBLE)
        }
        val waifu2x = row(activity, ModelCatalog.DEFAULT_UPSCALE)
        assertEquals("Faithful, fast and reliable clarity improvement; does little for blurry art or jagged lines (default)", waifu2x.findViewById<TextView>(R.id.blurb).text.toString())
    }

    @Test
    fun theBuiltInFilterLeadsArtifactRemovalSayingBuiltInWithNothingToDownload() {
        val activity = open()
        val row = allRows(activity).first()
        val m = BuiltInModels.QUICK
        assertEquals("Emanata Quick", row.findViewById<TextView>(R.id.title).text.toString())
        assertEquals("1×", row.findViewById<TextView>(R.id.subtitle).text.toString())
        assertFalse(row.findViewById<TextView>(R.id.blurb).text.endsWith("(default)"))
        assertEquals(activity.getString(R.string.ai_builtin), row.findViewById<TextView>(R.id.status).text.toString())
        assertEquals(View.VISIBLE, row.findViewById<View>(R.id.status).visibility)
        assertEquals(View.GONE, row.findViewById<View>(R.id.action).visibility)
        row.performClick()
        val text = row.findViewById<TextView>(R.id.model_info_text).text.toString()
        assertTrue(text, text.startsWith(ModelText.details(activity, m)) && text.contains("nothing to download"))
        assertEquals(View.GONE, row.findViewById<View>(R.id.model_info_link).visibility)
    }

    @Test
    fun theQuickDescreenLeadsDescreenBuiltInOnTheGpu() {
        val activity = open()
        val row = allRows(activity).single { title(it) == "Emanata Quick Descreen" }
        assertEquals(allRows(activity).indexOf(row), Models.forStep(AiStep.ARTIFACTS).size)
        assertEquals(activity.getString(R.string.ai_builtin), row.findViewById<TextView>(R.id.status).text.toString())
        assertEquals(View.GONE, row.findViewById<View>(R.id.action).visibility)
        assertTrue(row.findViewById<TextView>(R.id.blurb).text.startsWith("Quick classical descreen"))
        row.performClick()
        val text = row.findViewById<TextView>(R.id.model_info_text).text.toString()
        assertTrue(text, text.contains("nothing to download") && text.contains("GPU") && !text.contains("JPEG"))
    }

    @Test
    fun theQuickDescreenSaysWhereThisDeviceCannotRunIt() {
        DeviceModels.gles = 0x00030000
        try {
            val activity = open()
            fun status(title: String) = allRows(activity).single { title(it) == title }.findViewById<TextView>(R.id.status).text.toString()
            assertEquals("Emanata Quick Descreen doesn't run on this device, so pages show without it", status("Emanata Quick Descreen"))
            assertEquals(activity.getString(R.string.ai_builtin), status("Emanata Quick"))
        } finally {
            DeviceModels.gles = 0
        }
    }

    @Test
    fun artifactRemovalListsTheJpegCleanupsThenAnime4KsRestores() {
        val activity = open()
        val card = allRows(activity).take(Models.forStep(AiStep.ARTIFACTS).size).map(::title)
        val restores = ShaderCatalog.forStep(AiStep.ARTIFACTS).map(ModelNames::short)
        assertEquals(10, restores.size)
        assertEquals(restores, card.takeLast(restores.size))
        assertEquals("Emanata Quick", card.first())
        assertTrue(card.dropLast(restores.size).none { it in restores })
        assertEquals("Emanata Quick Descreen", title(allRows(activity)[card.size]))
    }

    @Test
    fun theWaifu2xArtSetFollowsTheBuiltInFilterToDownload() {
        val activity = open()
        val row = allRows(activity)[Models.forStep(AiStep.ARTIFACTS).indexOf(ModelCatalog.VGG7_AUTO)]
        val m = ModelCatalog.VGG7_AUTO
        assertEquals("waifu2x art, auto", row.findViewById<TextView>(R.id.title).text.toString())
        assertFalse(row.findViewById<TextView>(R.id.blurb).text.endsWith("(default)"))
        assertEquals(activity.getString(R.string.ai_download), row.findViewById<MaterialButton>(R.id.action).text.toString())
        row.performClick()
        val text = row.findViewById<TextView>(R.id.model_info_text).text.toString()
        assertTrue(text, text.startsWith("waifu2x vgg_7 art, noise level by JPEG quality\n" + ModelText.details(activity, m)))
        assertTrue(text, text.contains("nagadomi") && text.contains(ModelCatalog.HOSTED_REPOSITORY) && text.contains(ModelText.size(activity, m.bytes)))
        assertEquals(View.VISIBLE, row.findViewById<View>(R.id.model_info_link).visibility)
    }

    @Test
    fun keepingItSimpleShowsEveryLevelOfEachShaderFamily() {
        assertTrue(Prefs(context).keepSimple)
        val activity = open()
        for (m in ShaderCatalog.all) {
            assertEquals(m.id, !m.slow, row(activity, m.id).visibility == View.VISIBLE)
        }
    }

    @Test
    fun keepingItSimpleShowsEveryCatalogModelButNomosUniUntilDownloaded() {
        assertTrue(Prefs(context).keepSimple)
        val kept = ModelCatalog.byId("realesr-animevideov3-x2")!!
        install(kept)
        val nomosUni = ModelCatalog.byId("2x-nomosuni-compact-multijpg")!!
        var activity = open()
        for (m in ModelCatalog.all) {
            assertEquals(m.id, if (m == nomosUni) View.GONE else View.VISIBLE, row(activity, m.id).visibility)
        }
        assertTrue(row(activity, kept.id).findViewById<TextView>(R.id.blurb).text.endsWith("Slow (~11 s per page)"))
        install(nomosUni)
        activity = open()
        assertEquals(View.VISIBLE, row(activity, nomosUni.id).visibility)
        assertTrue(row(activity, nomosUni.id).findViewById<TextView>(R.id.blurb).text.endsWith("Slow (~22 s per page)"))
    }

    @Test
    fun aDownloadedModelOffersDeleteTheOthersDownload() {
        val m = ModelCatalog.all.first()
        install(m)
        val activity = open()
        val rows = rows(activity)
        assertEquals(activity.getString(R.string.delete), rows[0].findViewById<MaterialButton>(R.id.action).text.toString())
        assertEquals(activity.getString(R.string.ai_downloaded), rows[0].findViewById<TextView>(R.id.status).text.toString())
        assertEquals(activity.getString(R.string.ai_download), rows[1].findViewById<MaterialButton>(R.id.action).text.toString())
        assertFalse(rows[1].findViewById<TextView>(R.id.status).visibility == View.VISIBLE)
    }

    @Test
    fun aDownloadWaitingForAnOkSaysSoAndItsDownloadTapStartsIt() {
        val m = ModelCatalog.all.first()
        // Asking before downloads (the default): one the user did not confirm waits.
        ModelDownloads.start(store, m)
        assertEquals(DownloadState.Failed(DownloadFailure.UNCONFIRMED), ModelDownloads.state.value.states[m.id])
        val activity = open()
        val row = rows(activity)[0]
        assertEquals(activity.getString(R.string.ai_download_failed_unconfirmed), row.findViewById<TextView>(R.id.status).text.toString())
        val action = row.findViewById<MaterialButton>(R.id.action)
        assertEquals(activity.getString(R.string.ai_download), action.text.toString())
        // The tap is the OK: no dialog, the download starts (and fails offline).
        action.performClick()
        assertTrue(ModelDownloads.state.value.states[m.id] != DownloadState.Failed(DownloadFailure.UNCONFIRMED))
        ModelDownloads.job(m.id)?.let { runBlocking { it.join() } }
        assertEquals(DownloadState.Failed(DownloadFailure.NETWORK), ModelDownloads.state.value.states[m.id])
    }

    @Test
    fun aTapShowsFullNameSizeLicenseAndSourceUnderTheRowAnotherHidesThem() {
        val activity = open()
        val m = ModelCatalog.byId("4x-lsdir-compact-c3")!!
        val row = row(activity, m.id)
        val info = row.findViewById<View>(R.id.model_info)
        assertEquals(View.GONE, info.visibility)
        row.performClick()
        assertEquals(View.VISIBLE, info.visibility)
        assertTrue("no dialog", ShadowDialog.getLatestDialog() == null)
        val text = row.findViewById<TextView>(R.id.model_info_text).text.toString()
        // The full name heads it: the row shows the short one.
        assertEquals("LSDIR 4×", row.findViewById<TextView>(R.id.title).text.toString())
        assertTrue(text, text.startsWith("LSDIR Compact C3 4×\n" + ModelText.details(activity, m)))
        assertTrue(text, text.contains(ModelText.size(activity, m.bytes)) && text.contains(m.source.license))
        assertTrue(text, text.contains(m.source.author) && text.contains(m.source.url) && text.contains(ModelCatalog.REPOSITORY))
        assertEquals(View.VISIBLE, row.findViewById<View>(R.id.model_info_link).visibility)
        row.performClick()
        assertEquals(View.GONE, info.visibility)
        // A shader chain names its own repository.
        val chain = row(activity, ShaderCatalog.all.last().id)
        chain.performClick()
        val said = chain.findViewById<TextView>(R.id.model_info_text).text.toString()
        assertTrue(said, said.contains("bloc97") && said.contains(ShaderCatalog.REPOSITORY) && !said.contains(ModelCatalog.REPOSITORY))
    }

    @Test
    fun aTapSaysToScreenReadersWhetherItShowsOrHidesTheInfo() {
        val activity = open()
        val m = ModelCatalog.all.first()
        val row = rows(activity).first()
        fun label(): String? = AccessibilityNodeInfoCompat.wrap(row.createAccessibilityNodeInfo()).actionList
            .firstOrNull { it.id == AccessibilityNodeInfoCompat.ACTION_CLICK }?.label?.toString()
        assertEquals(activity.getString(R.string.ai_model_more_info, ModelNames.short(m)), label())
        row.performClick()
        assertEquals(activity.getString(R.string.ai_model_less_info, ModelNames.short(m)), label())
    }

    @Test
    fun openRowsStayOpenAcrossRotation() {
        val controller = Robolectric.buildActivity(ModelsActivity::class.java).setup()
        rows(controller.get())[0].performClick()
        controller.recreate()
        val rows = rows(controller.get())
        assertEquals(View.VISIBLE, rows[0].findViewById<View>(R.id.model_info).visibility)
        assertEquals(View.GONE, rows[1].findViewById<View>(R.id.model_info).visibility)
    }

    @Test
    fun importedModelsShowAfterTheCatalogsMarkedAndDeletable() {
        val mine = imported("user-1", "My upscaler", AiStep.UPSCALE)
        val activity = open()
        val rows = rows(activity)
        assertEquals(ModelCatalog.all.size + ShaderCatalog.all.size + 1, rows.size)
        val row = rows.last()
        assertEquals(View.VISIBLE, row.visibility)
        assertEquals("My upscaler", row.findViewById<TextView>(R.id.title).text.toString())
        assertEquals("2× · imported", row.findViewById<TextView>(R.id.subtitle).text.toString())
        row.performClick()
        assertEquals(ModelText.imported(activity, mine), row.findViewById<TextView>(R.id.model_info_text).text.toString())
        assertEquals(View.GONE, row.findViewById<View>(R.id.model_info_link).visibility)
        // Slow here, and shown while keeping it simple.
        assertEquals("Slow (~12 s per page)", row.findViewById<TextView>(R.id.blurb).text.toString())
        assertEquals(activity.getString(R.string.delete), row.findViewById<MaterialButton>(R.id.action).text.toString())

        row.findViewById<MaterialButton>(R.id.action).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val ask = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(ask.findViewById<TextView>(android.R.id.message)!!.text.contains("My upscaler"))
        ask.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        // The delete is queued with the imports' work; the screen hears of it after.
        ModelImports.settle()
        idleUntil("the deleted model's row gone") { UserModels.all.isEmpty() && rows(activity).size == ModelCatalog.all.size + ShaderCatalog.all.size }
        assertTrue(UserModels.all.isEmpty())
        assertFalse(store.userDir(mine.id).exists())
        assertEquals(ModelCatalog.all.size + ShaderCatalog.all.size, rows(activity).size)
    }

    @Test
    fun anImportedModelsRowSaysNoLicense() {
        imported("user-1", "Cleaner", AiStep.DESCREEN)
        val activity = open()
        val row = rows(activity).single { it.findViewById<TextView>(R.id.title).text == "Cleaner" }
        row.performClick()
        val text = row.findViewById<TextView>(R.id.model_info_text).text.toString()
        assertTrue(text, text.contains("no source or license is known") && text.contains("12 s per page on this device when imported"))
    }

    @Test
    fun rowsStateThePageTimeLearnedOnThisDevice() {
        Prefs(context).keepSimple = false
        // LSDIR ran here at 25 s against its catalog's 14 s; Real-ESRGAN 2× never ran: its 10.8 s scales as LSDIR ran, to ~19 s.
        PageTimes.of(context).keep(ModelCatalog.byId("4x-lsdir-compact-c3")!!, 25_000)
        val rows = rows(open())
        fun blurb(title: String) = rows.single { it.findViewById<TextView>(R.id.title).text == title }.findViewById<TextView>(R.id.blurb).text.toString()
        assertTrue(blurb("LSDIR 4×"), blurb("LSDIR 4×").endsWith("\nSlow (~25 s per page)"))
        assertTrue(blurb("Real-ESRGAN 2×"), blurb("Real-ESRGAN 2×").endsWith("\nSlow (~19 s per page)"))
    }

    @Test
    fun anImportedModelStatesItsTimeLearnedHere() {
        val mine = imported("user-1", "My upscaler", AiStep.UPSCALE)
        // Timed at 12 s when imported; the reader has since run it at 20 s a page.
        PageTimes.of(context).keep(mine, 20_000)
        val row = rows(open()).last()
        assertEquals("Slow (~20 s per page)", row.findViewById<TextView>(R.id.blurb).text.toString())
        row.performClick()
        val text = row.findViewById<TextView>(R.id.model_info_text).text.toString()
        assertTrue(text, text.endsWith("About 20 s per page on this device."))
    }
}
