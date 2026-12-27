package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.preference.TwoStatePreference
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.ai.AiChain
import minty.emanata.ai.AiLoad
import minty.emanata.ai.AiModel
import minty.emanata.ai.AiStep
import minty.emanata.ai.AiThresholds
import minty.emanata.ai.BuiltInModels
import minty.emanata.ai.CatalogModel
import minty.emanata.ai.ChainKind
import minty.emanata.ai.DeviceModels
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
import minty.emanata.data.AiSuggest
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.Thrift
import minty.emanata.reader.Fixtures
import minty.emanata.testing.dropImported
import minty.emanata.testing.idleUntil
import minty.emanata.testing.imported
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

/** Settings › Image processing: off by default, a model per step from the catalog, the chain run, battery saver pauses it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsAiTest {

    /** Picking a model starts its download: kept off the network and ended with the test. */
    @get:Rule
    val downloads = OfflineDownloads()

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var store: ModelStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        store = ModelStore.of(context)
        store.root.deleteRecursively()
        // Pickers list models fastest first by this device's page times: none learned.
        PageTimes.of(context).clear()
    }

    @After
    fun tearDown() {
        PageTimes.of(context).clear()
        DeviceModels.gles = 0
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun settings(): PreferenceFragmentCompat {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        idle()
        return activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
    }

    /** Puts [m]'s files in place at their sizes, stamped as a finished download leaves them. */
    private fun install(m: CatalogModel) {
        for (f in m.files) {
            val file = File(store.dir(m), f.name)
            file.parentFile!!.mkdirs()
            RandomAccessFile(file, "rw").use { it.setLength(f.bytes) }
            File(store.dir(m), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
        assertTrue(store.installed(m))
    }

    /** Waits for [pref]'s summary to read [expected]: it shows once the store is read off the main thread. */
    private fun awaitSummary(pref: Preference, expected: String) {
        idleUntil("the summary to read \"$expected\"") { pref.summary?.toString() == expected }
        assertEquals(expected, pref.summary?.toString())
    }

    @Test
    fun aiIsOffByDefaultWithOnlyAnUpscaler() {
        val prefs = Prefs(context)
        assertFalse(prefs.aiEnabled)
        assertNull(prefs.aiModel(AiStep.ARTIFACTS))
        assertNull(prefs.aiModel(AiStep.DESCREEN))
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, prefs.aiModel(AiStep.UPSCALE))
        assertTrue(prefs.saverAi)
        assertFalse(prefs.aiDot)
        assertTrue(prefs.aiPaceWarn)
        assertEquals(AiSuggest.ASK, prefs.aiSuggest)
        // The settings screen writes the same defaults.
        PreferenceManager.setDefaultValues(context, R.xml.settings, true)
        val written = Prefs(context)
        assertFalse(written.aiEnabled)
        assertNull(written.aiModel(AiStep.ARTIFACTS))
        assertNull(written.aiModel(AiStep.DESCREEN))
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, written.aiModel(AiStep.UPSCALE))
        assertTrue(written.saverAi)
        assertFalse(written.aiDot)
        assertTrue(written.aiPaceWarn)
        assertEquals(AiSuggest.ASK, written.aiSuggest)
    }

    @Test
    fun theSettingsScreenShowsEachStepsDefaultWithoutStoringIt() {
        val fragment = settings()
        val stored = PreferenceManager.getDefaultSharedPreferences(context)
        for (step in AiStep.entries) {
            val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(step))!!
            assertEquals(Prefs(context).aiModel(step) ?: Prefs.AI_NONE, pref.value)
            assertFalse("${step.key}: no choice made, none stored", stored.contains(Prefs.aiKey(step)))
        }
        assertEquals("waifu2x-upconv7-2x", fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!.value)
        // A choice is stored.
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        val other = ModelCatalog.forStep(AiStep.UPSCALE).first { it.id != ModelCatalog.DEFAULT_UPSCALE }
        if (pref.callChangeListener(other.id)) pref.value = other.id
        assertEquals(other.id, stored.getString(Prefs.aiKey(AiStep.UPSCALE), null))
    }

    @Test
    fun pickingTheShownDefaultStoresIt() {
        val fragment = settings()
        val stored = PreferenceManager.getDefaultSharedPreferences(context)
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, pref.value)
        if (pref.callChangeListener(ModelCatalog.DEFAULT_UPSCALE)) pref.value = ModelCatalog.DEFAULT_UPSCALE
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, stored.getString(Prefs.aiKey(AiStep.UPSCALE), null))
        // None as well, where none is shown.
        val descreen = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.DESCREEN))!!
        if (descreen.callChangeListener(Prefs.AI_NONE)) descreen.value = Prefs.AI_NONE
        assertEquals(Prefs.AI_NONE, stored.getString(Prefs.aiKey(AiStep.DESCREEN), null))
    }

    /** The upscale step's picker, opened from its preference. */
    private fun openUpscalePicker(fragment: PreferenceFragmentCompat): AlertDialog {
        fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!.performClick()
        idle()
        val shown = fragment.parentFragmentManager.findFragmentByTag(AiChoiceDialog.TAG) as AiChoiceDialog
        return shown.dialog as AlertDialog
    }

    @Test
    fun aStepsPickerShowsItsRowsAndStoresATap() {
        Prefs(context).aiEnabled = true
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        val dialog = openUpscalePicker(fragment)
        val rows = ModelPickerTest.rows(dialog)
        val expected = PickerRows.of(AiStep.UPSCALE, keepSimple = true, current = pref.value, noneName = context.getString(R.string.ai_none))
        assertEquals(expected.map { it.name }, rows.map(ModelPickerTest::name).map { it.removeSuffix(" (default)") })
        assertTrue(ModelPickerTest.checked(waifu2x(dialog)))
        // A tap picks, closes and stores.
        val at = expected.indexOfFirst { it.models.singleOrNull()?.id == "opencomic-ai-upscale-2x-compact-v2" }
        ModelPickerTest.tap(rows[at])
        idle()
        assertFalse(dialog.isShowing)
        assertEquals("opencomic-ai-upscale-2x-compact-v2", pref.value)
        assertEquals("opencomic-ai-upscale-2x-compact-v2", PreferenceManager.getDefaultSharedPreferences(context).getString(Prefs.aiKey(AiStep.UPSCALE), null))
    }

    /** As one a restored backup brought. */
    @Test
    fun aModelThisDeviceCannotRunShowsAsNoneAndStaysStored() {
        val key = Prefs.aiKey(AiStep.DESCREEN)
        val id = BuiltInModels.QUICK_DESCREEN.id
        val stored = { PreferenceManager.getDefaultSharedPreferences(context).getString(key, null) }
        Prefs(context).keepSimple = false
        Prefs(context).aiEnabled = true
        Prefs(context).setAiModel(AiStep.DESCREEN, id)
        for (runs in listOf(false, true)) {
            DeviceModels.gles = if (runs) 0x00030001 else 0x00030000
            val fragment = settings()
            val pref = fragment.findPreference<ListPreference>(key)!!
            awaitSummary(pref, if (runs) "Emanata Quick Descreen" else "None")
            pref.performClick()
            idle()
            val shown = fragment.parentFragmentManager.findFragmentByTag(AiChoiceDialog.TAG) as AiChoiceDialog
            val rows = ModelPickerTest.rows(shown.dialog!!)
            assertEquals(if (runs) "Emanata Quick Descreen" else "None", ModelPickerTest.name(rows.single(ModelPickerTest::checked)))
            shown.dismiss()
            idle()
            assertEquals(id, stored())
        }
    }

    @Test
    fun aStepsPickerAndChoicesListTheFastestHereFirst() {
        // Learned here: OpenComic 4x far faster than its catalog time, CuNNy's lightest far slower.
        PageTimes.of(context).keep(ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!, 100)
        PageTimes.of(context).keep(ModelCatalog.byId("cunny-faster-ds-rp")!!, 8_400)
        Prefs(context).aiEnabled = true
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        assertEquals("opencomic-ai-upscale-4x-compact-v2", pref.entryValues[1].toString())
        assertEquals("OpenComic 4×", ModelPickerTest.name(ModelPickerTest.rows(openUpscalePicker(fragment))[1]))
    }

    @Test
    fun aStepsPickerAndChoicesListImportedModelsFirst() {
        try {
            store.imported("user-slow", "Mine, slow", AiStep.UPSCALE, pageMs = 60_000)
            store.imported("user-quick", "Mine, quick", AiStep.UPSCALE, pageMs = 5_000)
            store.imported("user-clean", "Cleaner", AiStep.ARTIFACTS, pageMs = 10)
            // Learned here: OpenComic 4x far faster than either imported model (CuNNy's lightest far slower), still listed after them.
            PageTimes.of(context).keep(ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!, 100)
            PageTimes.of(context).keep(ModelCatalog.byId("cunny-faster-ds-rp")!!, 8_400)
            Prefs(context).aiEnabled = true
            val fragment = settings()
            val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
            assertEquals(listOf(Prefs.AI_NONE, "user-quick", "user-slow", "opencomic-ai-upscale-4x-compact-v2"), pref.entryValues.take(4).map { it.toString() })
            assertEquals(listOf("Mine, quick", "Mine, slow"), pref.entries.drop(1).take(2).map { it.toString() })
            // Keep it simple is on: the slow imported one shows all the same.
            assertTrue(Prefs(context).keepSimple)
            val rows = ModelPickerTest.rows(openUpscalePicker(fragment)).map(ModelPickerTest::name)
            assertEquals(listOf(context.getString(R.string.ai_none), "Mine, quick", "Mine, slow", "OpenComic 4×"), rows.take(4))
        } finally {
            store.dropImported()
        }
    }

    @Test
    fun aLevelPickedOnASliderIsStoredAndShownNextTime() {
        Prefs(context).aiEnabled = true
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        var dialog = openUpscalePicker(fragment)
        val rows = PickerRows.of(AiStep.UPSCALE, keepSimple = true, current = pref.value, noneName = context.getString(R.string.ai_none))
        val at = rows.indexOfFirst { it.models.firstOrNull()?.id == "anime4k-a-s" }
        val family = ModelPickerTest.rows(dialog)[at]
        // Unpicked, the family shows its largest level.
        assertEquals(4f, ModelPickerTest.slider(family).value)
        ModelPickerTest.slide(family, 1)
        idle()
        // Stored at once, the picker still open.
        assertTrue(dialog.isShowing)
        assertEquals("anime4k-a-m", pref.value)
        assertEquals("anime4k-a-m", PreferenceManager.getDefaultSharedPreferences(context).getString(Prefs.aiKey(AiStep.UPSCALE), null))
        assertTrue(ModelPickerTest.checked(family))
        assertFalse(ModelPickerTest.checked(waifu2x(dialog)))
        dialog.dismiss()
        idle()
        // Opened again, the slider is where it was left.
        dialog = openUpscalePicker(fragment)
        val again = ModelPickerTest.rows(dialog)[at]
        assertEquals(1f, ModelPickerTest.slider(again).value)
        assertTrue(ModelPickerTest.checked(again))
        assertEquals("anime4k-a-m", Prefs(context).aiModel(AiStep.UPSCALE))
    }

    @Test
    fun aLevelStillSettlingIsStoredAsThePickerCloses() {
        Prefs(context).aiEnabled = true
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        val dialog = openUpscalePicker(fragment)
        val rows = PickerRows.of(AiStep.UPSCALE, keepSimple = true, current = pref.value, noneName = context.getString(R.string.ai_none))
        val at = rows.indexOfFirst { it.models.firstOrNull()?.id == "anime4k-b-s" }
        ModelPickerTest.press(ModelPickerTest.rows(dialog)[at], 2)
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, Prefs(context).aiModel(AiStep.UPSCALE))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertFalse(dialog.isShowing)
        assertEquals("anime4k-b-l", pref.value)
        assertEquals("anime4k-b-l", Prefs(context).aiModel(AiStep.UPSCALE))
    }

    @Test
    fun onlyTheLevelPickedLastDownloadsAsThePickerCloses() {
        Prefs(context).aiEnabled = true
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        val dialog = openUpscalePicker(fragment)
        val rows = PickerRows.of(AiStep.UPSCALE, keepSimple = true, current = pref.value, noneName = context.getString(R.string.ai_none))
        val at = rows.indexOfFirst { it.models.firstOrNull()?.id == "anime4k-a-s" }
        fun asked(id: String) = ModelDownloads.state.value.states.containsKey(id)
        // Let go at M, then at L: each is stored, neither downloads while the picker is open.
        ModelPickerTest.slide(ModelPickerTest.rows(dialog)[at], 1)
        ModelPickerTest.slide(ModelPickerTest.rows(dialog)[at], 2)
        idle()
        assertEquals("anime4k-a-l", pref.value)
        assertFalse(asked("anime4k-a-m"))
        assertFalse(asked("anime4k-a-l"))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals("anime4k-a-l", Prefs(context).aiModel(AiStep.UPSCALE))
        // Asking before downloads (the default): L's download waits for an OK.
        assertFalse(asked("anime4k-a-l"))
        downloadAsk(Models.byId("anime4k-a-l")!!).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(asked("anime4k-a-l"))
        assertFalse(asked("anime4k-a-m"))
    }

    @Test
    fun eachChainsFallbackUpscalerOffersNoneTheMainOneThenTheTwoXUpscalersAndDownloadsAPick() {
        Prefs(context).aiEnabled = true
        val fragment = settings()
        for (kind in ChainKind.entries) {
            val pref = fragment.findPreference<ListPreference>(Prefs.fallbackKey(kind))!!
            assertEquals(Prefs.AI_NONE, pref.value)
            assertEquals(Prefs.AI_NONE, Prefs(context).aiFallback(kind))
            assertEquals(context.getString(R.string.ai_fallback_none), pref.entries[0].toString())
            assertEquals(context.getString(R.string.ai_fallback_main), pref.entries[1].toString())
            assertEquals(Prefs.AI_FALLBACK_MAIN, pref.entryValues[1].toString())
            val models = pref.entryValues.drop(2).map { Models.byId(it.toString())!! }
            assertTrue(models.isNotEmpty())
            assertTrue("only 2x upscalers", models.all { it.step == AiStep.UPSCALE && it.scale == 2 })
            assertTrue(models.any { it.id == "opencomic-ai-upscale-2x-compact-v2" })
            assertTrue(pref.summary.toString().startsWith(context.getString(R.string.ai_fallback_none) + "\n"))
        }
        val pref = fragment.findPreference<ListPreference>(Prefs.fallbackKey(ChainKind.MANGA))!!
        val two = ModelCatalog.byId("opencomic-ai-upscale-2x-compact-v2")!!
        if (pref.callChangeListener(two.id)) pref.value = two.id
        idle()
        assertEquals(two.id, Prefs(context).aiFallback(ChainKind.MANGA))
        assertEquals(Prefs.AI_NONE, Prefs(context).aiFallback(ChainKind.OTHER))
        downloadAsk(two).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(ModelDownloads.state.value.states.containsKey(two.id))
    }

    @Test
    fun runningTheMainUpscalerAnywayDownloadsNothing() {
        Prefs(context).aiEnabled = true
        val pref = settings().findPreference<ListPreference>(Prefs.fallbackKey(ChainKind.OTHER))!!
        if (pref.callChangeListener(Prefs.AI_FALLBACK_MAIN)) pref.value = Prefs.AI_FALLBACK_MAIN
        idle()
        assertEquals(Prefs.AI_FALLBACK_MAIN, Prefs(context).aiFallback(ChainKind.OTHER))
        assertTrue(pref.summary.toString().startsWith(context.getString(R.string.ai_fallback_main) + "\n"))
        assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
    }

    /** The dialog asking before [models] download, checked to name them and their size. */
    private fun downloadAsk(vararg models: AiModel): AlertDialog {
        val ask = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(ask.isShowing)
        fun text(id: Int) = ask.findViewById<android.widget.TextView>(id)!!.text.toString()
        assertEquals(context.resources.getQuantityString(R.plurals.ai_download_ask_title, models.size, models.size), text(androidx.appcompat.R.id.alertTitle))
        val size = ModelText.size(context, models.sumOf { (it as FileSet).bytes })
        assertEquals(context.getString(R.string.ai_download_ask_msg, models.joinToString(", ") { ModelNames.short(it) }, size), text(android.R.id.message))
        return ask
    }

    private fun state(m: AiModel) = ModelDownloads.state.value.states[m.id]

    @Test
    fun pickingAModelAsksBeforeItsDownloadNotNowLeavesItWaiting() {
        Prefs(context).aiEnabled = true
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        val m = ModelCatalog.forStep(AiStep.UPSCALE).first { it.id != ModelCatalog.DEFAULT_UPSCALE }
        if (pref.callChangeListener(m.id)) pref.value = m.id
        idle()
        downloadAsk(m).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(m.id, Prefs(context).aiModel(AiStep.UPSCALE))
        assertEquals(DownloadState.Failed(DownloadFailure.UNCONFIRMED), state(m))
        awaitSummary(pref, context.getString(R.string.ai_model_unconfirmed, ModelNames.short(m)))
        // Chosen again: asked again; Download starts it.
        if (pref.callChangeListener(m.id)) pref.value = m.id
        idle()
        downloadAsk(m).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(state(m) != DownloadState.Failed(DownloadFailure.UNCONFIRMED))
    }

    @Test
    fun neverAskingAChosenModelDownloadsAtOnce() {
        Prefs(context).aiEnabled = true
        val fragment = settings()
        fragment.findPreference<ListPreference>(Prefs.KEY_MODEL_ASK)!!.let { if (it.callChangeListener(Prefs.MODEL_NEVER)) it.value = Prefs.MODEL_NEVER }
        assertFalse(Prefs(context).modelAsk)
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        val m = ModelCatalog.forStep(AiStep.UPSCALE).first { it.id != ModelCatalog.DEFAULT_UPSCALE }
        val before = ShadowDialog.getLatestDialog()
        if (pref.callChangeListener(m.id)) pref.value = m.id
        idle()
        assertTrue("no dialog", ShadowDialog.getLatestDialog() === before)
        assertTrue(state(m) != null && state(m) != DownloadState.Failed(DownloadFailure.UNCONFIRMED))
    }

    @Test
    fun turningAiOnAsksOnceForEveryChosenModel() {
        val prefs = Prefs(context)
        prefs.setAiModel(AiStep.ARTIFACTS, ModelCatalog.forStep(AiStep.ARTIFACTS)[0].id)
        val fragment = settings()
        // Manga's chain first, then Everything else's, each by step.
        val chosen = listOf<AiModel>(ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!, ModelCatalog.forStep(AiStep.ARTIFACTS)[0])
        fragment.findPreference<TwoStatePreference>(Prefs.KEY_AI)!!.performClick()
        idle()
        assertTrue(prefs.aiEnabled)
        assertTrue(chosen.none { state(it) != null })
        downloadAsk(*chosen.toTypedArray()).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(chosen.all { state(it) != null && state(it) != DownloadState.Failed(DownloadFailure.UNCONFIRMED) })
    }

    @Test
    fun aChosenModelNotDownloadedWaitsForAnOkAsSettingsOpen() {
        Prefs(context).aiEnabled = true
        val m = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
        val pref = settings().findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        awaitSummary(pref, context.getString(R.string.ai_model_unconfirmed, ModelNames.short(m)))
        assertEquals(DownloadState.Failed(DownloadFailure.UNCONFIRMED), state(m))
    }

    @Test
    fun theDownloadsChoiceSaysWhatItDoesIsFoundAndBackedUp() {
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.KEY_MODEL_ASK)!!
        assertTrue("not under the AI switch", pref.dependency == null)
        assertEquals(Prefs.MODEL_ASK, pref.value)
        assertEquals(context.getString(R.string.model_ask_ask), pref.summary.toString())
        if (pref.callChangeListener(Prefs.MODEL_NEVER)) pref.value = Prefs.MODEL_NEVER
        assertEquals(context.getString(R.string.model_ask_never), pref.summary.toString())
        // Each change reaches the downloads.
        assertFalse(minty.emanata.net.NetPolicy.rules.askModels)
        val index = SettingsSearch.index(fragment.preferenceScreen)
        assertEquals(Prefs.KEY_MODEL_ASK, SettingsSearch.find(index, "model downloads").first().key)
        assertTrue(SettingsSearch.find(index, "never ask").any { it.key == Prefs.KEY_MODEL_ASK })
        val saved = Prefs(context).exportAll()
        assertEquals(Prefs.MODEL_NEVER, saved[Prefs.KEY_MODEL_ASK])
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        assertTrue(Prefs(context).modelAsk)
        Prefs(context).importAll(saved)
        assertFalse(Prefs(context).modelAsk)
    }

    @Test
    fun theSuggestionsChoiceSaysWhatItDoesIsFoundAndBackedUp() {
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.KEY_AI_SUGGEST)!!
        assertEquals(Prefs.KEY_AI, pref.dependency)
        assertTrue("shown under Keep it simple", pref.isVisible)
        assertEquals(AiSuggest.entries.map { it.key }, pref.entryValues.map { it.toString() })
        val summaries = listOf(R.string.pref_ai_suggest_ask, R.string.pref_ai_suggest_auto, R.string.pref_ai_suggest_off)
        for ((choice, summary) in AiSuggest.entries.zip(summaries)) {
            pref.value = choice.key
            assertEquals(choice, Prefs(context).aiSuggest)
            assertEquals(context.getString(summary), pref.summary.toString())
        }
        assertEquals(Prefs.KEY_AI_SUGGEST, SettingsSearch.find(SettingsSearch.index(fragment.preferenceScreen), "suggest models").first().key)
        val saved = Prefs(context).exportAll()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        assertEquals(AiSuggest.ASK, Prefs(context).aiSuggest)
        Prefs(context).importAll(saved)
        assertEquals(AiSuggest.OFF, Prefs(context).aiSuggest)
    }

    /** Opens a book of three pages and waits until everything its open started is done. */
    private fun openBook(): ViewerActivity {
        Prefs(context).resumeMode = ResumeMode.NO
        val pages = (0 until 3).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }
        val book = Fixtures.zip(java.io.File(tmp.newFolder(), "Sample v01.cbz"), *pages.toTypedArray())
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open and all its open started done") { progress.visibility != View.VISIBLE && viewer.openSettled() }
        return viewer
    }

    @Test
    fun aFamilyKeepsItsLevelWhenAnotherRowIsPickedInSettingsAndTheReader() {
        Prefs(context).aiEnabled = true
        val fragment = settings()
        val name = "Anime4K A (sharp) 2×"
        fun family(dialog: android.app.Dialog) = ModelPickerTest.rows(dialog).first { ModelPickerTest.name(it) == name }
        fun asked(id: String) = ModelDownloads.state.value.states.containsKey(id)
        var dialog = openUpscalePicker(fragment)
        ModelPickerTest.slide(family(dialog), 1)
        idle()
        assertEquals("anime4k-a-m", Prefs(context).aiModel(AiStep.UPSCALE))
        // Then waifu2x: picked, closed, downloading.
        ModelPickerTest.tap(waifu2x(dialog))
        idle()
        assertFalse(dialog.isShowing)
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, Prefs(context).aiModel(AiStep.UPSCALE))
        assertTrue(asked(ModelCatalog.DEFAULT_UPSCALE))
        // Opened again, Anime4K A stands at M, unpicked.
        dialog = openUpscalePicker(fragment)
        assertEquals(1f, ModelPickerTest.slider(family(dialog)).value)
        assertFalse(ModelPickerTest.checked(family(dialog)))
        assertTrue(ModelPickerTest.checked(waifu2x(dialog)))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        // Closed without a pick: M neither picked nor downloading.
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, Prefs(context).aiModel(AiStep.UPSCALE))
        assertFalse(asked("anime4k-a-m"))
        // The reader sheet's picker shows the same level, and closed downloads nothing either.
        val viewer = openBook()
        ReaderSheet(viewer).tap(R.id.sheet_ai_upscale)
        val reader = latestDialogOf(viewer) as AlertDialog
        assertEquals(1f, ModelPickerTest.slider(family(reader)).value)
        assertFalse(ModelPickerTest.checked(family(reader)))
        reader.dismiss()
        idle()
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, Prefs(context).aiModel(AiStep.UPSCALE))
        assertFalse(asked("anime4k-a-m"))
    }

    /** The default upscaler's row in [dialog]'s picker. */
    private fun waifu2x(dialog: android.app.Dialog) = ModelPickerTest.rows(dialog).first { ModelPickerTest.name(it) == "waifu2x 2× (default)" }

    private fun scrollOf(dialog: android.app.Dialog) = dialog.findViewById<View>(R.id.ai_model_list)!!.parent as androidx.core.widget.NestedScrollView

    private fun screenY(v: View): Int = IntArray(2).also(v::getLocationOnScreen)[1]

    /** The height the picker's list shows at once. */
    private fun shown(scroll: androidx.core.widget.NestedScrollView) = scroll.height - scroll.paddingTop - scroll.paddingBottom

    @Test
    fun aTappedRowSitsWhereItWasTappedWhenThePickerOpensAgain() {
        Prefs(context).aiEnabled = true
        // The fastest picked: its row is the first.
        val fastest = PickerRows.of(AiStep.UPSCALE, keepSimple = true, current = null, noneName = context.getString(R.string.ai_none))[1]
        Prefs(context).setAiModel(AiStep.UPSCALE, fastest.models.first().id)
        val fragment = settings()
        var dialog = openUpscalePicker(fragment)
        val scroll = scrollOf(dialog)
        // Longer than the window, opened at the top: the row picked shows there.
        assertTrue(scroll.canScrollVertically(1))
        assertEquals(0, scroll.scrollY)
        val rows = ModelPickerTest.rows(dialog)
        val row = rows[rows.size - 2]
        val name = ModelPickerTest.name(row)
        // Scrolled to the row, then tapped.
        scroll.scrollTo(0, row.top - (shown(scroll) - row.height) / 2)
        idle()
        assertTrue(scroll.scrollY > 0)
        val y = screenY(row)
        ModelPickerTest.tap(row)
        idle()
        assertFalse(dialog.isShowing)
        dialog = openUpscalePicker(fragment)
        val again = ModelPickerTest.rows(dialog).first { ModelPickerTest.name(it) == name }
        assertTrue(ModelPickerTest.checked(again))
        assertEquals(y, screenY(again))
    }

    @Test
    fun aPickedRowOutOfSightScrollsTheLeastIntoSight() {
        Prefs(context).aiEnabled = true
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        val last = PickerRows.of(AiStep.UPSCALE, keepSimple = true, current = null, noneName = context.getString(R.string.ai_none)).last()
        if (pref.callChangeListener(last.models.last().id)) pref.value = last.models.last().id
        // First opened on the last row: scrolled just enough to show it whole, at the bottom.
        var dialog = openUpscalePicker(fragment)
        var scroll = scrollOf(dialog)
        var list = dialog.findViewById<View>(R.id.ai_model_list)!!
        var row = ModelPickerTest.rows(dialog).last()
        assertTrue(ModelPickerTest.checked(row))
        assertTrue(scroll.scrollY > 0)
        assertEquals(scroll.scrollY + shown(scroll), list.top + row.bottom)
        // Left at the very bottom, then the first row's model picked elsewhere: scrolled up just enough to show it, at the top.
        scroll.scrollTo(0, list.height)
        idle()
        assertFalse(scroll.canScrollVertically(1))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        val first = PickerRows.of(AiStep.UPSCALE, keepSimple = true, current = null, noneName = context.getString(R.string.ai_none))[1].models.first().id
        if (pref.callChangeListener(first)) pref.value = first
        dialog = openUpscalePicker(fragment)
        scroll = scrollOf(dialog)
        list = dialog.findViewById(R.id.ai_model_list)!!
        row = ModelPickerTest.rows(dialog)[1]
        assertTrue(ModelPickerTest.checked(row))
        assertEquals(list.top + row.top, scroll.scrollY)
        assertTrue(scroll.scrollY > 0)
    }

    @Test
    fun aRebuiltPickerKeepsItsOpenPanels() {
        Prefs(context).aiEnabled = true
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        idle()
        var fragment = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        val dialog = openUpscalePicker(fragment)
        val name = "Anime4K A (sharp) 2×"
        ModelPickerTest.rows(dialog).first { ModelPickerTest.name(it) == name }.findViewById<android.view.View>(R.id.ai_model_info).performClick()
        controller.recreate()
        idle()
        fragment = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        val shown = fragment.parentFragmentManager.findFragmentByTag(AiChoiceDialog.TAG) as AiChoiceDialog
        val row = ModelPickerTest.rows(shown.dialog!!).first { ModelPickerTest.name(it) == name }
        assertEquals(android.view.View.VISIBLE, row.findViewById<android.view.View>(R.id.ai_model_details).visibility)
        val other = ModelPickerTest.rows(shown.dialog!!).first { ModelPickerTest.name(it) == "CuNNy 2×" }
        assertEquals(android.view.View.GONE, other.findViewById<android.view.View>(R.id.ai_model_details).visibility)
    }

    @Test
    fun eachStepOffersNoneThenItsCatalogModels() {
        Prefs(context).keepSimple = false
        val fragment = settings()
        for (kind in ChainKind.entries) for (step in AiStep.entries) {
            val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(step, kind))!!
            val offered = Models.offered(step, keepSimple = false, current = null)
            assertEquals(listOf(Prefs.AI_NONE) + offered.map { it.id }, pref.entryValues.map { it.toString() })
            assertEquals(context.getString(R.string.ai_none), pref.entries[0].toString())
            // Each by its short name.
            for ((i, m) in offered.withIndex()) assertEquals(ModelNames.short(context, m), pref.entries[i + 1].toString())
            assertFalse("needs image processing on", pref.isEnabled)
        }
        fragment.findPreference<Preference>(Prefs.KEY_AI)!!.performClick()
        assertTrue(Prefs(context).aiEnabled)
        for (kind in ChainKind.entries) for (step in AiStep.entries) assertTrue(fragment.findPreference<ListPreference>(Prefs.aiKey(step, kind))!!.isEnabled)
    }

    @Test
    fun slowModelsAreOfferedOnlyWithAdvancedSettingsShown() {
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        val simple = pref.entryValues.map { it.toString() }
        assertEquals(listOf(Prefs.AI_NONE) + Models.offered(AiStep.UPSCALE, keepSimple = true, current = null).map { it.id }, simple)
        val keep = fragment.findPreference<Preference>("pref_keep_simple")!!
        keep.performClick()
        idle()
        assertFalse(Prefs(context).keepSimple)
        assertEquals(listOf(Prefs.AI_NONE) + Models.offered(AiStep.UPSCALE, keepSimple = false, current = null).map { it.id }, pref.entryValues.map { it.toString() })
        assertEquals("Real-ESRGAN 2×", pref.entries[pref.findIndexOfValue("realesr-animevideov3-x2")].toString())
        keep.performClick()
        idle()
        assertEquals(simple, pref.entryValues.map { it.toString() })
    }

    @Test
    fun choicesShowWhetherTheirModelIsDownloaded() {
        val upscalers = ModelCatalog.forStep(AiStep.UPSCALE)
        install(upscalers[0])
        val fragment = settings()
        val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        if (pref.callChangeListener(upscalers[0].id)) pref.value = upscalers[0].id
        // By short name, as the picker's rows.
        awaitSummary(pref, ModelNames.short(upscalers[0]))
        if (pref.callChangeListener(upscalers[1].id)) pref.value = upscalers[1].id
        awaitSummary(pref, context.getString(R.string.ai_model_missing, ModelNames.short(upscalers[1])))
        assertEquals(upscalers[1].id, Prefs(context).aiModel(AiStep.UPSCALE))
        if (pref.callChangeListener(Prefs.AI_NONE)) pref.value = Prefs.AI_NONE
        awaitSummary(pref, context.getString(R.string.ai_none))
        assertNull(Prefs(context).aiModel(AiStep.UPSCALE))
        val manager = fragment.findPreference<Preference>("ai_models")!!
        assertTrue(manager.summary.toString().startsWith(context.resources.getQuantityString(R.plurals.ai_models_summary, 1, 1, "").trimEnd()))
    }

    @Test
    fun aChoiceShowsItsDownloadProgressAsText() {
        val m = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
        assertEquals(context.getString(R.string.ai_none), ModelText.choice(context, null, false, null))
        // Every state by the short name the picker's row shows, never the catalog's full name.
        assertEquals("waifu2x 2×", ModelText.choice(context, m, true, DownloadState.Running(1, 2)))
        assertEquals("waifu2x 2× · downloading 40%", ModelText.choice(context, m, false, DownloadState.Running(40, 100)))
        assertEquals(context.getString(R.string.ai_model_metered, "waifu2x 2×"), ModelText.choice(context, m, false, DownloadState.Failed(DownloadFailure.METERED)))
        assertEquals(context.getString(R.string.ai_model_failed, "waifu2x 2×"), ModelText.choice(context, m, false, DownloadState.Failed(DownloadFailure.NETWORK)))
        assertEquals(context.getString(R.string.ai_model_missing, "waifu2x 2×"), ModelText.choice(context, m, false, null))
        // A family's level by its family and level.
        val level = Models.byId("anime4k-a-m")!!
        assertEquals("Anime4K A (sharp) 2×, M", ModelText.choice(context, level, true, null))
        assertEquals("Anime4K A (sharp) 2×, M · downloading 5%", ModelText.choice(context, level, false, DownloadState.Running(5, 100)))
        // Shown through a summary provider: a ListPreference would read "40%" as a format.
        val pref = settings().findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE))!!
        // Set once the installed models are read off the main thread.
        idleUntil("the picker's summary provider") { pref.summaryProvider != null }
        assertNotNull(pref.summaryProvider)
        pref.summaryProvider = Preference.SummaryProvider<ListPreference> { "waifu2x 2× · downloading 40%" }
        assertEquals("waifu2x 2× · downloading 40%", pref.summary.toString())
    }

    @Test
    fun theAiSummaryShowsTheWholeChainAndWarnsWhenItIsSlow() {
        val prefs = Prefs(context)
        val slowest = AiStep.entries.map { step -> ModelCatalog.forStep(step).maxBy { it.pageMs } }
        val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
        for (m in slowest + upscale) install(m)
        assertTrue(AiChain.slow(AiChain.pageMs(slowest)))
        prefs.aiEnabled = true
        for (m in slowest) prefs.setAiModel(m.step, m.id)
        prefs.setAiModel(AiStep.ARTIFACTS, null, ChainKind.MANGA)
        // The advanced steps show while Keep it simple hides their pickers.
        assertTrue(prefs.keepSimple)
        var ai = settings().findPreference<Preference>(Prefs.KEY_AI)!!
        awaitSummary(ai, ModelText.chains(context, mapOf(ChainKind.MANGA to listOf(upscale), ChainKind.OTHER to slowest)))
        // By short names, as the pickers' rows.
        assertTrue(ai.summary.toString().contains("Everything else: " + slowest.joinToString(" → ", transform = ModelNames::short)))
        assertTrue(ai.summary.toString().contains("Manga: waifu2x 2×"))
        assertFalse(ai.summary.toString().contains(upscale.name))
        assertTrue(ai.summary.toString().endsWith(context.getString(R.string.ai_chain_slow)))
        prefs.setAiModel(AiStep.ARTIFACTS, null)
        prefs.setAiModel(AiStep.DESCREEN, null)
        prefs.setAiModel(AiStep.UPSCALE, upscale.id)
        ai = settings().findPreference<Preference>(Prefs.KEY_AI)!!
        awaitSummary(ai, ModelText.chains(context, mapOf(ChainKind.MANGA to listOf(upscale), ChainKind.OTHER to listOf(upscale))))
        assertFalse(ai.summary.toString().contains(context.getString(R.string.ai_chain_slow)))
        // Either chain slow is warned of.
        for (m in slowest) prefs.setAiModel(m.step, m.id, ChainKind.MANGA)
        ai = settings().findPreference<Preference>(Prefs.KEY_AI)!!
        awaitSummary(ai, ModelText.chains(context, mapOf(ChainKind.MANGA to slowest, ChainKind.OTHER to listOf(upscale))))
        assertTrue(ai.summary.toString().endsWith(context.getString(R.string.ai_chain_slow)))
        ai.performClick()
        awaitSummary(ai, context.getString(R.string.pref_ai_desc))
    }

    @Test
    fun theAiSummaryShowsSizesKeepItSimpleHides() {
        val prefs = Prefs(context)
        prefs.aiEnabled = true
        prefs.aiThresholds = AiThresholds(60, AiThresholds.ALWAYS)
        assertTrue(prefs.keepSimple)
        val fragment = settings()
        val ai = fragment.findPreference<Preference>(Prefs.KEY_AI)!!
        val chain = ModelText.chains(context, ChainKind.entries.associateWith { AiChain.chosen(prefs, it) })
        awaitSummary(ai, chain + "\n" + AiSizeText.changed(context, prefs.aiThresholds))
        // With advanced settings shown, the slider says it.
        fragment.findPreference<TwoStatePreference>("pref_keep_simple")!!.performClick()
        assertFalse(prefs.keepSimple)
        awaitSummary(ai, chain)
    }

    @Test
    fun theAiSummaryShowsTheFallbackUpscalersKeepItSimpleHides() {
        val prefs = Prefs(context)
        prefs.aiEnabled = true
        prefs.setAiFallback(Prefs.AI_FALLBACK_MAIN, ChainKind.MANGA)
        prefs.setAiFallback("opencomic-ai-upscale-2x-compact-v2", ChainKind.OTHER)
        assertTrue(prefs.keepSimple)
        var fragment = settings()
        fun chain() = ModelText.chains(context, ChainKind.entries.associateWith { AiChain.chosen(prefs, it) })
        val manga = "Manga, large pages: Run main upscaler anyway (slow!)"
        awaitSummary(fragment.findPreference(Prefs.KEY_AI)!!, chain() + "\n" + manga + "\nEverything else, large pages: OpenComic 2×")
        // With advanced settings shown, their own rows say it.
        fragment.findPreference<TwoStatePreference>("pref_keep_simple")!!.performClick()
        awaitSummary(fragment.findPreference(Prefs.KEY_AI)!!, chain())
        // A chain without an upscaler has nothing to fall back from.
        prefs.keepSimple = true
        prefs.setAiModel(AiStep.UPSCALE, null, ChainKind.OTHER)
        fragment = settings()
        awaitSummary(fragment.findPreference(Prefs.KEY_AI)!!, chain() + "\n" + manga)
    }

    @Test
    fun batterySaverPausesAiUnlessTheBatterySettingSaysNot() {
        val prefs = Prefs(context)
        assertTrue(Thrift.of(true, prefs).pausedAi)
        assertFalse(Thrift.of(false, prefs).pausedAi)
        prefs.saverAi = false
        assertFalse(Thrift.of(true, prefs).pausedAi)
    }

    @Test
    fun aiChoicesAreBackedUp() {
        val prefs = Prefs(context)
        prefs.aiEnabled = true
        prefs.setAiModel(AiStep.DESCREEN, ModelCatalog.forStep(AiStep.DESCREEN)[0].id)
        prefs.setAiModel(AiStep.UPSCALE, null)
        prefs.setAiModel(AiStep.ARTIFACTS, ModelCatalog.forStep(AiStep.ARTIFACTS)[0].id, ChainKind.MANGA)
        prefs.setAiModel(AiStep.UPSCALE, "opencomic-ai-upscale-2x-compact-v2", ChainKind.MANGA)
        prefs.saverAi = false
        val saved = prefs.exportAll()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        Prefs(context).importAll(saved)
        val back = Prefs(context)
        assertTrue(back.aiEnabled)
        assertEquals(ModelCatalog.forStep(AiStep.DESCREEN)[0].id, back.aiModel(AiStep.DESCREEN))
        assertNull(back.aiModel(AiStep.UPSCALE))
        assertEquals(ModelCatalog.forStep(AiStep.ARTIFACTS)[0].id, back.aiModel(AiStep.ARTIFACTS, ChainKind.MANGA))
        assertNull(back.aiModel(AiStep.DESCREEN, ChainKind.MANGA))
        assertEquals("opencomic-ai-upscale-2x-compact-v2", back.aiModel(AiStep.UPSCALE, ChainKind.MANGA))
        assertFalse(back.saverAi)
    }

    /** Waits for [pref]'s bar to show [expected]: it is set once the store is read off the main thread. */
    private fun awaitLoad(pref: AiLoadPreference, expected: Long) {
        idleUntil("the bar at $expected ms a page") { pref.pageMs == expected }
        assertEquals(expected, pref.pageMs)
    }

    @Test
    fun eachChainsLoadFollowsItsModelsAndTheTimesLearnedHere() {
        val times = PageTimes.of(context)
        times.clear()
        try {
            // Catalog models' times alone: the built-in JPEG cleanup's is not scaled by them.
            for (kind in ChainKind.entries) Prefs(context).setAiModel(AiStep.ARTIFACTS, null, kind)
            val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
            val fragment = settings()
            val manga = fragment.findPreference<AiLoadPreference>("ai_load_manga")!!
            val other = fragment.findPreference<AiLoadPreference>("ai_load_other")!!
            awaitLoad(manga, upscale.pageMs)
            awaitLoad(other, upscale.pageMs)
            // A model picked for manga weighs on manga's bar alone.
            val descreen = ModelCatalog.byId("opencomic-ai-descreen-hard-fast-v3-256")!!
            val pref = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.DESCREEN, ChainKind.MANGA))!!
            if (pref.callChangeListener(descreen.id)) pref.value = descreen.id
            awaitLoad(manga, descreen.pageMs + upscale.pageMs)
            assertEquals(upscale.pageMs, other.pageMs)
            // A time learned here replaces the catalog's, and scales the times of models not learned yet alike.
            times.keep(upscale, 1_234)
            val again = settings()
            awaitLoad(again.findPreference("ai_load_other")!!, 1_234)
            awaitLoad(again.findPreference("ai_load_manga")!!, Math.round(descreen.pageMs * 1_234.0 / upscale.pageMs) + 1_234)
        } finally {
            times.clear()
        }
    }

    @Test
    fun theHeavyChainNoteFollowsTheTimesLearnedHereAndTheBatterySetting() {
        val times = PageTimes.of(context)
        times.clear()
        try {
            Prefs(context).aiEnabled = true
            for (kind in ChainKind.entries) Prefs(context).setAiModel(AiStep.ARTIFACTS, null, kind)
            val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
            val chains = ChainKind.entries.associateWith { listOf<AiModel>(upscale) }
            val slow = context.getString(R.string.ai_chain_slow)
            // Fast by the catalog; slow as learned on this device, its bar red.
            assertFalse(ModelText.chains(context, chains).contains(slow))
            val learned = AiLoad.HEAVY_MS + 1
            times.keep(upscale, learned)
            val fragment = settings()
            awaitLoad(fragment.findPreference("ai_load_other")!!, learned)
            var ai = fragment.findPreference<Preference>(Prefs.KEY_AI)!!
            awaitSummary(ai, ModelText.chains(context, chains, ChainKind.entries.associateWith { learned }))
            assertTrue(ai.summary.toString().endsWith(slow))
            assertEquals(AiLoad.Level.HEAVY, AiLoad.level(learned))
            // With battery saver set not to pause AI, only heat is named, at once and when Settings open again.
            fragment.findPreference<TwoStatePreference>("pref_saver_ai")!!.performClick()
            assertFalse(Prefs(context).saverAi)
            val heat = context.getString(R.string.ai_chain_slow_heat)
            awaitSummary(ai, ModelText.chains(context, chains, ChainKind.entries.associateWith { learned }, saverPausesAi = false))
            ai = settings().findPreference<Preference>(Prefs.KEY_AI)!!
            awaitSummary(ai, ModelText.chains(context, chains, ChainKind.entries.associateWith { learned }, saverPausesAi = false))
            assertTrue(ai.summary.toString().endsWith(heat))
            assertFalse(ai.summary.toString().contains(slow))
        } finally {
            times.clear()
        }
    }

    @Test
    fun bothDefaultChainsStartWithOnlyTheDefaultUpscaler() {
        val prefs = Prefs(context)
        for (kind in ChainKind.entries) {
            assertNull(prefs.aiModel(AiStep.ARTIFACTS, kind))
            assertNull(prefs.aiModel(AiStep.DESCREEN, kind))
            assertEquals(ModelCatalog.DEFAULT_UPSCALE, prefs.aiModel(AiStep.UPSCALE, kind))
        }
        // Everything else keeps the keys of the single default it replaces; manga's carry the kind.
        assertEquals("pref_ai_upscale", Prefs.aiKey(AiStep.UPSCALE))
        assertEquals("pref_ai_upscale", Prefs.aiKey(AiStep.UPSCALE, ChainKind.OTHER))
        assertEquals("pref_ai_manga_upscale", Prefs.aiKey(AiStep.UPSCALE, ChainKind.MANGA))
    }

    @Test
    fun eachDefaultChainHasAHeaderAndItsOwnPickers() {
        val fragment = settings()
        val stored = PreferenceManager.getDefaultSharedPreferences(context)
        val keys = (0 until fragment.preferenceScreen.preferenceCount).flatMap { i ->
            val g = fragment.preferenceScreen.getPreference(i) as? androidx.preference.PreferenceGroup ?: return@flatMap emptyList()
            (0 until g.preferenceCount).map { g.getPreference(it).key }
        }
        // Manga first, then everything else, each header above its steps and its load estimate under them, as in the reader's sheet.
        val order = listOf("ai_chain_manga") + AiStep.entries.map { Prefs.aiKey(it, ChainKind.MANGA) } + "ai_load_manga" +
            "ai_chain_other" + AiStep.entries.map { Prefs.aiKey(it, ChainKind.OTHER) } + "ai_load_other"
        assertEquals(order, keys.filter { it in order })
        assertEquals(context.getString(R.string.ai_chain_manga), fragment.findPreference<Preference>("ai_chain_manga")!!.title.toString())
        assertEquals(context.getString(R.string.ai_chain_other), fragment.findPreference<Preference>("ai_chain_other")!!.title.toString())
        // A manga pick stores under manga's key only.
        val manga = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.UPSCALE, ChainKind.MANGA))!!
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, manga.value)
        assertFalse(stored.contains(Prefs.aiKey(AiStep.UPSCALE, ChainKind.MANGA)))
        if (manga.callChangeListener("opencomic-ai-upscale-2x-compact-v2")) manga.value = "opencomic-ai-upscale-2x-compact-v2"
        assertEquals("opencomic-ai-upscale-2x-compact-v2", Prefs(context).aiModel(AiStep.UPSCALE, ChainKind.MANGA))
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, Prefs(context).aiModel(AiStep.UPSCALE))
        assertFalse(stored.contains(Prefs.aiKey(AiStep.UPSCALE)))
        // Picking manga's shown default stores it there.
        val descreen = fragment.findPreference<ListPreference>(Prefs.aiKey(AiStep.DESCREEN, ChainKind.MANGA))!!
        if (descreen.callChangeListener(Prefs.AI_NONE)) descreen.value = Prefs.AI_NONE
        assertEquals(Prefs.AI_NONE, stored.getString(Prefs.aiKey(AiStep.DESCREEN, ChainKind.MANGA), null))
        assertFalse(stored.contains(Prefs.aiKey(AiStep.DESCREEN)))
    }

    @Test
    fun theAiSummaryFollowsAHiddenSettingChangedFromASearch() {
        val prefs = Prefs(context)
        prefs.aiEnabled = true
        assertTrue(prefs.keepSimple)
        val fragment = settings() as SettingsFragment
        val ai = fragment.findPreference<Preference>(Prefs.KEY_AI)!!
        val chain = ModelText.chains(context, ChainKind.entries.associateWith { AiChain.chosen(prefs, it) })
        awaitSummary(ai, chain)
        fragment.reveal(Prefs.fallbackKey(ChainKind.MANGA))
        val fallback = fragment.findPreference<ListPreference>(Prefs.fallbackKey(ChainKind.MANGA))!!
        assertTrue(fallback.isVisible)
        if (fallback.callChangeListener(Prefs.AI_FALLBACK_MAIN)) fallback.value = Prefs.AI_FALLBACK_MAIN
        val manga = "Manga, large pages: Run main upscaler anyway (slow!)"
        awaitSummary(ai, chain + "\n" + manga)

        val sizes = android.view.LayoutInflater.from(fragment.requireContext()).inflate(R.layout.preference_ai_sizes, null)
        fragment.findPreference<AiSizePreference>("pref_ai_sizes")!!.onBindViewHolder(androidx.preference.PreferenceViewHolder.createInstanceForTests(sizes))
        assertTrue(sizes.findViewById<AiSizeSlider>(R.id.ai_sizes_slider).step(AiSizeSlider.Handle.UPSCALE, -1))
        awaitSummary(ai, chain + "\n" + manga + "\n" + AiSizeText.changed(context, prefs.aiThresholds))
    }
}
