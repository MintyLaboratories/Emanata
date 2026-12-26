package minty.emanata.ai

import android.app.ActivityManager
import android.app.Application
import android.content.pm.ConfigurationInfo
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Emanata Quick Descreen on devices with and without OpenGL ES 3.1. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeviceModelsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val descreen = BuiltInModels.QUICK_DESCREEN
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
    }

    @After
    fun tearDown() {
        DeviceModels.gles = 0
    }

    /** The system tells of OpenGL ES [version], and the app asks. */
    private fun device(version: Int) {
        shadowOf(context.getSystemService(ActivityManager::class.java)).setDeviceConfigurationInfo(ConfigurationInfo().apply { reqGlEsVersion = version })
        DeviceModels.init(context)
    }

    @Test
    fun theQuickDescreenAloneNeedsOpenGlEs31() {
        for ((version, runs) in listOf(ES_2 to false, ES_3 to false, ES_3_1 to true, ES_3_2 to true)) {
            device(version)
            assertEquals(version.toString(16), runs, DeviceModels.runs(descreen))
            assertTrue((Models.all() - descreen).all(DeviceModels::runs))
        }
        device(0)
        assertTrue("untold: its own context finds out", DeviceModels.runs(descreen))
    }

    @Test
    fun oneThisDeviceCannotRunCountsAsNoneAndStaysKept() {
        prefs.aiEnabled = true
        prefs.setAiModel(AiStep.UPSCALE, BuiltInModels.XBRZ_2X.id)
        prefs.setAiModel(AiStep.DESCREEN, descreen.id)
        val saved = prefs.exportAll()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        device(ES_3)
        Prefs(context).importAll(saved)
        val own = AiPicks(mapOf(AiStep.DESCREEN to descreen.id))
        fun chains() = listOf(AiChain.chosen(prefs), AiChain.forBook(prefs, null, folder = own), UpscaleChain.of(prefs, AiPicks.of(prefs), ChainKind.OTHER).models)

        assertNull(Models.at(AiStep.DESCREEN, descreen.id))
        assertEquals(List(3) { listOf(BuiltInModels.XBRZ_2X) }, chains())
        for (kind in ChainKind.entries) prefs.setAiModel(AiStep.UPSCALE, null, kind)
        assertTrue("nothing left to run", AiChain.noneChosen(prefs, listOf(own)))

        assertEquals("still kept", descreen.id, prefs.aiModel(AiStep.DESCREEN))
        assertEquals("a book's own picks take it over", descreen.id, AiChain.startingPicks(prefs).id(AiStep.DESCREEN))
        device(ES_3_1)
        assertEquals("where it runs it counts again", List(3) { listOf(descreen) }, chains())
        assertFalse(AiChain.noneChosen(prefs))
    }

    @Test
    fun itIsNeitherADefaultNorSuggested() {
        assertFalse(ModelCatalog.isDefault(descreen.id))
        for (kind in ChainKind.entries) {
            assertFalse(descreen.id in AiPicks.of(prefs, kind).ids.values)
            assertTrue(AiSuggestion.cleanup(kind) != descreen)
        }
    }

    private companion object {
        const val ES_2 = 0x00020000
        const val ES_3 = 0x00030000
        const val ES_3_1 = 0x00030001
        const val ES_3_2 = 0x00030002
    }
}
