package minty.emanata.ui

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.ai.AiStep
import minty.emanata.ai.BuiltInModels
import minty.emanata.ai.ChainKind
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelNames
import minty.emanata.ai.ModelRefusal
import minty.emanata.ai.ModelSource
import minty.emanata.ai.Models
import minty.emanata.ai.PageTimes
import minty.emanata.ai.ShaderCatalog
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
import org.robolectric.annotation.Config
import java.util.Locale

/** What pickers say about each model: what it does, which is the default, and how slow the slow ones are. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ModelTextTest {

    private val context = ApplicationProvider.getApplicationContext<Application>().apply { setTheme(R.style.Theme_Emanata) }

    /** Choices list models fastest first by this device's page times: none learned before or after a test. */
    @Before
    fun setUp() = PageTimes.of(context).clear()

    @After
    fun tearDown() = PageTimes.of(context).clear()

    private fun blurb(id: String) = ModelText.blurb(context, ModelCatalog.byId(id)!!)

    @Test
    fun eachUpscalerSaysWhatItDoes() {
        assertEquals("Faithful, fast and reliable clarity improvement; does little for blurry art or jagged lines (default)", blurb("waifu2x-upconv7-2x"))
        for (n in 0..3) {
            assertEquals("A balance between faithful and enhanced, sharpening detail; may mildly blur textures", blurb("waifu2x-upconv7-2x-denoise$n"))
        }
        for (x in 2..4) {
            assertEquals("Sharper; may remove noise, ringing and similar flaws in the original; slower than waifu2x" + (if (x == 2) "\nSlow (~16 s per page)" else ""), blurb("opencomic-ai-upscale-${x}x-compact-v2"))
        }
        assertEquals(
            "Sharpest restoration, for vintage or low-resolution webcomics; unfaithful: reimagines fine detail, texture and color\nSlow (~11 s per page)",
            blurb("realesr-animevideov3-x2")
        )
        assertTrue(blurb("realesr-animevideov3-x4").endsWith("\nSlow (~14 s per page)"))
        assertEquals("For soft or lightly compressed pages, cleaner than ArtCNN; less faithful than waifu2x", blurb("cunny-8x32-ds-rp"))
        assertEquals("For soft or lightly compressed pages, sharper than CuNNy; less faithful than waifu2x", blurb("artcnn-c4f32-ds"))
        assertEquals("Best for restoring heavily artifacted or blurry art; slow, may reimagine detail\nSlow (~14 s per page)", blurb("4x-lsdir-compact-c3"))
        assertEquals(
            "Removes JPEG artifacts while keeping colors and most detail; slower than waifu2x, less sharp than LSDIR or Real-ESRGAN\nSlow (~22 s per page)",
            blurb("2x-nomosuni-compact-multijpg")
        )
    }

    @Test
    fun aModelTheReaderCannotOpenIsNamedByItsShortName() {
        val lsdir = ModelCatalog.byId("4x-lsdir-compact-c3")!!
        assertEquals("LSDIR 4× doesn't run on this device, so pages show without it", ModelText.refused(context, lsdir, ModelRefusal.RUNTIME))
        assertTrue(ModelText.refused(context, lsdir, ModelRefusal.MEMORY).startsWith("LSDIR 4× couldn't open: not enough memory"))
        val cunny = ModelCatalog.byId("cunny-4x16-ds-rp")!!
        assertTrue(ModelText.refused(context, cunny, ModelRefusal.RUNTIME).startsWith("CuNNy 2×, 4x16 doesn't run"))
    }

    @Test
    fun anAttributionNamesWhereTheFilesComeFromAndWhatAConversionIs() {
        val cunny = ModelCatalog.byId("cunny-8x32-ds-rp")!!.let { ModelText.attribution(context, it, it.source) }
        assertTrue(cunny, cunny.contains("By funnyplanter, under the LGPL 3.0 or later.") && cunny.contains("https://github.com/funnyplanter/CuNNy"))
        assertTrue(cunny, cunny.contains("Downloaded unchanged from: ${ModelCatalog.HOSTED_REPOSITORY}"))
        assertTrue(cunny, cunny.endsWith("\n\n" + context.getString(ModelSource.CUNNY.conversion!!)) && cunny.contains("CuNNy-<size>-DS"))
        val waifu2x = ModelCatalog.byId("waifu2x-upconv7-2x")!!.let { ModelText.attribution(context, it, it.source) }
        assertTrue(waifu2x, waifu2x.endsWith("Downloaded unchanged from: ${ModelCatalog.REPOSITORY}"))
        assertTrue(waifu2x, waifu2x.contains("By nagadomi; ncnn conversion by nihui, under the MIT License."))
        // Two models of one author, each with the repository it comes from.
        val nomosUni = ModelCatalog.byId("2x-nomosuni-compact-multijpg")!!.let { ModelText.attribution(context, it, it.source) }
        assertTrue(nomosUni, nomosUni.contains("By Philip Hofmann (Helaman), under the CC BY 4.0.") && nomosUni.endsWith("Downloaded unchanged from: ${ModelCatalog.HOSTED_REPOSITORY}"))
        val lsdir = ModelCatalog.byId("4x-lsdir-compact-c3")!!.let { ModelText.attribution(context, it, it.source) }
        assertTrue(lsdir, lsdir.endsWith("Downloaded unchanged from: ${ModelCatalog.REPOSITORY}"))
        // Each says where the conversion scripts are, as the licenses ask.
        for (s in ModelSource.entries) s.conversion?.let { assertTrue(s.name, context.getString(it).contains("conversion script")) }
    }

    @Test
    fun everyShaderLevelSaysWhatItsFamilyDoes() {
        // Best fit, then biggest downside.
        for (m in ShaderCatalog.all) assertEquals(m.id, 2, ModelText.blurb(context, m).split("; ").size)
        assertEquals("For clean art that needs sharper lines; sharpens compression artifacts too", ModelText.blurb(context, ShaderCatalog.byId("anime4k-a-s")!!))
        assertEquals(ModelText.blurb(context, ShaderCatalog.byId("anime4k-c-ul")!!), ModelText.blurb(context, ShaderCatalog.byId("anime4k-c-m")!!))
    }

    @Test
    fun cleanupModelsSayWhatTheyDo() {
        assertEquals("For scanned print with visible dot patterns; softens clean art\nSlow (~15 s per page)", blurb("opencomic-ai-descreen-hard-compact-v2"))
        assertEquals("For scanned print with visible dot patterns\nSlow (~15 s per page)", blurb("opencomic-ai-descreen-hard-fast-v3-256"))
        assertEquals("For blocky, heavily compressed pages; no visible effect on clean ones\nSlow (~15 s per page)", blurb("opencomic-ai-artifact-removal-compact-v2"))
    }

    @Test
    fun aDescriptionIsWhatTheModelDoesWithoutMarks() {
        val waifu2x = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
        assertEquals("Faithful, fast and reliable clarity improvement; does little for blurry art or jagged lines", ModelText.description(context, waifu2x))
        val lsdir = ModelCatalog.byId("4x-lsdir-compact-c3")!!
        assertEquals("Best for restoring heavily artifacted or blurry art; slow, may reimagine detail", ModelText.description(context, lsdir))
        // Every catalog model and shader chain has one.
        for (m in ModelCatalog.all + ShaderCatalog.all) assertTrue(m.id, !ModelText.description(context, m).isNullOrEmpty())
    }

    @Test
    fun xbrzTellsWhatItIsForAndWhoseItIs() {
        for (m in BuiltInModels.forStep(AiStep.UPSCALE)) {
            assertTrue(m.id, ModelText.description(context, m)!!.startsWith("For pixel art"))
            val info = ModelText.info(context, m)
            assertTrue(info, info.startsWith("${m.scale}× · built in") && info.contains("xBRZ by Zenju (GPL 3.0)") && info.contains("nothing to download"))
            assertTrue("what hides the blocks", info.contains("JPEG pages") && info.contains("an Artifact removal or Descreen model"))
        }
        assertEquals(listOf("xBRZ 2×", "xBRZ 4×"), BuiltInModels.forStep(AiStep.UPSCALE).map(ModelNames::short))
        // The one that enlarges twice is a fallback for large pages too.
        val fallbacks = ModelText.fallbacks(context, keepSimple = true, current = null).second
        assertTrue(BuiltInModels.XBRZ_2X.id in fallbacks && BuiltInModels.XBRZ_4X.id !in fallbacks)
    }

    @Test
    fun nomosUniIsOfferedAsAFallbackLikeEveryTwoTimesUpscaler() {
        val (names, ids) = ModelText.fallbacks(context, keepSimple = false, current = null)
        assertEquals("NomosUni 2×", names[ids.indexOf("2x-nomosuni-compact-multijpg")].toString())
        assertEquals(ids - "2x-nomosuni-compact-multijpg", ModelText.fallbacks(context, keepSimple = true, current = null).second)
        assertEquals(Models.offered(AiStep.UPSCALE, false, null).filter { it.scale == 2 }.map { it.id }.toSet(), ids.drop(2).toSet())
    }

    @Test
    fun nomosUniIsDescribedInEveryLanguage() {
        val m = ModelCatalog.byId("2x-nomosuni-compact-multijpg")!!
        val english = ModelText.description(context, m)!!
        val texts = listOf("de", "es", "fr", "ja", "ko", "pl", "uk", "zh-CN").associateWith { tag ->
            val own = context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) })
            ModelText.description(own, m)!!
        }
        assertEquals(texts.size, (texts.values.toSet() - english).size)
        // Names stay as they are.
        for ((tag, text) in texts) for (name in listOf("JPEG", "waifu2x", "LSDIR", "Real-ESRGAN")) assertTrue("$tag: $text", name in text)
    }

    @Test
    fun choicesStartWithNoneAndHideSlowModelsWhileKeepingItSimple() {
        val (simple, simpleIds) = ModelText.choices(context, AiStep.UPSCALE, keepSimple = true, current = null)
        assertEquals(context.getString(R.string.ai_none), simple[0].toString())
        assertEquals(Prefs.AI_NONE, simpleIds[0])
        assertEquals(listOf(Prefs.AI_NONE) + Models.offered(AiStep.UPSCALE, true, null).map { it.id }, simpleIds)
        // Short names, fastest first.
        assertEquals("Anime4K Upscale 2×, S", simple[1].toString())
        assertEquals("waifu2x 2×", simple[simpleIds.indexOf(ModelCatalog.DEFAULT_UPSCALE)].toString())
        val (all, allIds) = ModelText.choices(context, AiStep.UPSCALE, keepSimple = false, current = null)
        assertEquals(Models.forStep(AiStep.UPSCALE).size + 1, allIds.size)
        assertTrue(all.any { it.toString() == "Real-ESRGAN 2×" })
        // A slow model chosen stays listed.
        assertTrue("realesr-animevideov3-x3" in ModelText.choices(context, AiStep.UPSCALE, true, "realesr-animevideov3-x3").second)
    }

    @Test
    fun choicesFollowTheTimesLearnedOnThisDevice() {
        PageTimes.of(context).keep(ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!, 100)
        PageTimes.of(context).keep(ModelCatalog.byId("cunny-faster-ds-rp")!!, 8_400)
        val (names, ids) = ModelText.choices(context, AiStep.UPSCALE, keepSimple = true, current = null)
        assertEquals(listOf(Prefs.AI_NONE) + Models.offered(AiStep.UPSCALE, true, null, PageTimes.of(context)::estimate).map { it.id }, ids)
        assertEquals("OpenComic 4×", names[1].toString())
    }

    @Test
    fun chainLinesNameModelsByTheirShortNames() {
        val other = listOf("opencomic-ai-artifact-removal-compact-v2", "opencomic-ai-descreen-hard-compact-v2", "cunny-4x16-ds-rp").map { Models.byId(it)!! }
        val manga = listOf(ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!)
        val lines = ModelText.chains(context, mapOf(ChainKind.MANGA to manga, ChainKind.OTHER to other)).lines()
        assertEquals(listOf(context.getString(R.string.pref_ai_desc), "Manga: waifu2x 2×", "Everything else: OpenComic → OpenComic v2 → CuNNy 2×, 4x16", ModelText.slowNote(context, saverPausesAi = true)), lines)
        assertEquals("Manga: None", ModelText.chains(context, mapOf(ChainKind.MANGA to emptyList())).lines()[1])
    }

    @Test
    fun slowLinesAndChainNotesStateThisDevicesTimes() {
        val waifu2x = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
        val note = ModelText.slowNote(context, saverPausesAi = true)
        assertFalse(ModelText.blurb(context, waifu2x).contains("Slow"))
        assertFalse(ModelText.chains(context, mapOf(ChainKind.MANGA to listOf(waifu2x))).contains(note))
        // The default upscaler ran here at 24 s a page against its catalog's 3.4 s.
        PageTimes.of(context).keep(waifu2x, 24_000)
        assertEquals(24_000L, ModelText.pageMs(context, waifu2x))
        assertTrue(ModelText.blurb(context, waifu2x).endsWith("\nSlow (~24 s per page)"))
        assertTrue(ModelText.chains(context, mapOf(ChainKind.MANGA to listOf(waifu2x))).endsWith("\n$note"))
        // Slow from 10 s, rounded to the second.
        assertNull(ModelText.slow(context, 9_999))
        assertEquals("Slow (~10 s per page)", ModelText.slow(context, 10_000))
        assertEquals("Slow (~26 s per page)", ModelText.slow(context, 25_500))
    }
}
