package minty.emanata.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The model catalog: well-formed entries, from the pinned repository, under licenses the app can use, each within a page's time. */
class ModelCatalogTest {

    private val assetDir = File("src/main/assets/licenses")

    @Test
    fun theCatalogOffersEveryStep() {
        for (step in AiStep.entries) assertTrue(step.name, ModelCatalog.forStep(step).isNotEmpty())
        assertEquals(ModelCatalog.all, AiStep.entries.flatMap { ModelCatalog.forStep(it) }.sortedBy { ModelCatalog.all.indexOf(it) })
    }

    @Test
    fun idsAreUniqueAndSafeAsFolderNames() {
        val ids = ModelCatalog.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (id in ids) assertTrue(id, id.matches(Regex("[a-z0-9][a-z0-9._-]*")) && ".." !in id)
        assertEquals(ModelCatalog.all.map { it.name }.size, ModelCatalog.all.map { it.name }.toSet().size)
    }

    @Test
    fun filesComeFromThePinnedRepositoryWithChecksums() {
        assertTrue(ModelCatalog.BASE.startsWith("https://raw.githubusercontent.com/ollm/opencomic-ai-models/${ModelCatalog.COMMIT}/"))
        assertTrue(ModelCatalog.COMMIT.matches(Regex("[0-9a-f]{40}")))
        assertEquals("${ModelCatalog.HOSTED_REPOSITORY}/resolve/${ModelCatalog.HOSTED_REVISION}/", ModelCatalog.HOSTED_BASE)
        assertTrue(ModelCatalog.HOSTED_REPOSITORY.startsWith("https://huggingface.co/"))
        assertTrue(ModelCatalog.HOSTED_REVISION.matches(Regex("[0-9a-f]{40}")))
        for (m in ModelCatalog.all) {
            assertTrue(m.param.name, m.param.name.endsWith(".param"))
            assertTrue(m.bin.name, m.bin.name.endsWith(".bin"))
            assertEquals(m.param.url.removeSuffix(".param"), m.bin.url.removeSuffix(".bin"))
            val base = if (m.repository == ModelCatalog.HOSTED_REPOSITORY) ModelCatalog.HOSTED_BASE else ModelCatalog.BASE
            for (f in m.files) {
                assertTrue(f.url, f.url.startsWith(base) && f.url.endsWith("/" + f.name))
                assertTrue(f.sha256, f.sha256.matches(Regex("[0-9a-f]{64}")))
                assertTrue(f.name, f.bytes > 0)
            }
            assertTrue("${m.id}: weights are the larger file", m.bin.bytes > m.param.bytes)
        }
    }

    @Test
    fun theTextDetectorIsPinnedToARevisionWithChecksums() {
        val d = ModelCatalog.TEXT_DETECTOR
        assertTrue(ModelCatalog.DETECTOR_REVISION.matches(Regex("[0-9a-f]{40}")))
        assertTrue(ModelCatalog.DETECTOR_REPOSITORY.startsWith("https://huggingface.co/"))
        for (f in d.files) {
            assertTrue(f.url, f.url.startsWith("${ModelCatalog.DETECTOR_REPOSITORY}/resolve/${ModelCatalog.DETECTOR_REVISION}/") && f.url.endsWith("/" + f.name))
            assertTrue(f.sha256, f.sha256.matches(Regex("[0-9a-f]{64}")))
        }
        assertEquals(listOf(d.param, d.bin), d.files)
        assertTrue(d.bin.bytes > d.param.bytes)
        assertEquals(d.param.bytes + d.bin.bytes, d.bytes)
    }

    @Test
    fun theStoreKeepsEverySetAndNoIdsClash() {
        val ids = ModelCatalog.sets.map { it.id }
        assertEquals(ModelCatalog.all.size + ModelCatalog.jpegLevels.size + ShaderCatalog.all.size + ModelCatalog.tools.size, ids.size)
        assertEquals(ids.size, ids.toSet().size)
        for (id in ids) assertTrue(id, id.matches(Regex("[a-z0-9][a-z0-9._-]*")) && ".." !in id)
        for (reserved in listOf(ModelStore.USER, ModelStore.STAGING, ModelImports.CHECKING)) assertTrue(reserved, reserved !in ids)
        assertTrue(ModelCatalog.TEXT_DETECTOR in ModelCatalog.sets)
        assertTrue(ModelCatalog.all.none { it.id == ModelCatalog.TEXT_DETECTOR.id })
    }

    @Test
    fun cleanupStepsKeepTheSizeAndUpscalersEnlarge() {
        for (m in ModelCatalog.all) {
            if (m.step == AiStep.UPSCALE) assertTrue(m.id, m.scale in 2..4) else assertEquals(m.id, 1, m.scale)
        }
    }

    @Test
    fun theDefaultUpscalerIsInTheCatalog() {
        // waifu2x UpConv7 2x: the fastest upscaler that works well.
        assertEquals("waifu2x-upconv7-2x", ModelCatalog.DEFAULT_UPSCALE)
        assertEquals(AiStep.UPSCALE, ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!.step)
        assertNull(ModelCatalog.byId("none"))
        assertNull(ModelCatalog.byId(null))
        assertNotNull(ModelCatalog.byId(ModelCatalog.all.last().id))
    }

    @Test
    fun everySourceIsFreeToUseAndShipsItsLicense() {
        val free = setOf("CC BY 4.0", "MIT License", "BSD 3-Clause License", "LGPL 3.0 or later")
        for (s in ModelSource.entries) {
            assertTrue(s.license, s.license in free)
            assertTrue(s.url, s.url.startsWith("https://"))
            for (t in s.texts) assertTrue("${s.name}: missing $t", File(assetDir, t).isFile)
            val text = s.texts.joinToString { File(assetDir, it).readText() }
            if (s.license == "CC BY 4.0") assertTrue(s.name, text.contains("Attribution 4.0 International"))
            else assertTrue("${s.name} lacks a copyright line", text.contains("Copyright"))
            if (s.license == "LGPL 3.0 or later") {
                // The LGPL is the GPL plus permissions: both texts ship.
                assertTrue(s.name, text.contains("GNU LESSER GENERAL PUBLIC LICENSE") && text.contains("GNU GENERAL PUBLIC LICENSE\n"))
            }
        }
    }

    @Test
    fun sourcesDownloadFromAPinnedRepository() {
        // Each repository's files come from one pinned revision of it.
        val pinned = mapOf(
            ModelCatalog.REPOSITORY to ModelCatalog.BASE,
            ModelCatalog.HOSTED_REPOSITORY to ModelCatalog.HOSTED_BASE,
            ShaderCatalog.REPOSITORY to ShaderCatalog.BASE
        )
        for (s in ModelSource.entries) {
            assertTrue(s.name, s.models.isNotEmpty())
            for (m in s.models) for (f in (m as FileSet).files) assertTrue(f.url, f.url.startsWith(pinned.getValue(s.repositoryOf(m))))
            assertEquals(s.name, s.models.map(s::repositoryOf).toSet(), s.repositories.toSet())
            // Conversions made for the app come from the repository that also holds their sources.
            assertEquals(s.name, s.repository == ModelCatalog.HOSTED_REPOSITORY, s.conversion != null)
        }
        assertEquals(listOf(ModelSource.CUNNY, ModelSource.ARTCNN, ModelSource.WAIFU2X_VGG7), ModelSource.entries.filter { it.conversion != null })
        // Helaman's come from two: NomosUni from the app's, the other model repository lacks it.
        assertEquals(listOf(ModelSource.HELAMAN), ModelSource.entries.filter { it.repositories.size > 1 })
        assertEquals(setOf(ModelCatalog.REPOSITORY, ModelCatalog.HOSTED_REPOSITORY), ModelSource.HELAMAN.repositories.toSet())
    }

    @Test
    fun theCuNNyNoticeNamesItsLicenseUpstreamAndSource() {
        val text = File(assetDir, "cunny.txt").readText()
        assertTrue(text.contains("Copyright (c) 2024 funnyplanter"))
        assertTrue(text.contains(ModelSource.CUNNY.url))
        assertTrue(text.contains("GNU Lesser General Public License") && text.contains("version 3 of the License, or (at your option) any later version"))
        assertTrue(text.contains("${ModelCatalog.HOSTED_REPOSITORY} at revision ${ModelCatalog.HOSTED_REVISION}"))
        assertTrue(text.contains("Corresponding Source") && text.contains("CuNNy-8x32-DS.glsl") && text.contains("cn-conversion-script/"))
        // Every size the catalog offers, and the folder of their unmodified shaders.
        for (size in ModelCatalog.CUNNY_LEVELS) assertTrue(size, text.contains(" $size") || text.contains("$size,"))
        assertTrue(text.contains("cunny-ds-shaders/CuNNy-<size>-DS.glsl"))
    }

    @Test
    fun theArtCnnNoticeNamesItsAuthorAsUpstreamDoes() {
        val text = File(assetDir, "artcnn.txt").readText()
        assertTrue(text.startsWith("MIT License") && text.contains("Copyright (c) 2024 João Chrisóstomo"))
        assertTrue(ModelSource.ARTCNN.author.startsWith("João Chrisóstomo"))
    }

    @Test
    fun theNewUpscalersAreTwoTimesAndFasterThanTheDefault() {
        val default = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
        for (m in ModelCatalog.all.filter { it.source == ModelSource.CUNNY || it.source == ModelSource.ARTCNN }) {
            assertEquals(AiStep.UPSCALE, m.step)
            assertEquals(2, m.scale)
            assertTrue(m.id, m.pageMs < default.pageMs)
            assertTrue(m.files.all { it.url.startsWith(ModelCatalog.HOSTED_BASE + m.id + "/") })
        }
    }

    @Test
    fun cunnyAndArtCnnSortByThePageTimesTheirPagesChose() {
        val family = ModelCatalog.all.filter { it.source == ModelSource.CUNNY || it.source == ModelSource.ARTCNN }
        // Bench sessions on AC power, each model in the tile size its pages chose: 4x24 slower than 4x32 (384 or 512 px against 512).
        assertEquals(
            listOf(
                "cunny-faster-ds-rp", "cunny-fast-ds-rp", "cunny-4x12-ds-rp", "cunny-4x16-ds-rp", "artcnn-c4f16-ds", "cunny-4x32-ds-rp",
                "cunny-4x24-ds-rp", "artcnn-c4f32-ds", "cunny-8x32-ds-rp"
            ),
            Models.bySpeed(family) { it.pageMs }.map { it.id }
        )
        // The slowest committed page of four sessions at 384 px: 2,088 ms.
        assertEquals(2_090L, ModelCatalog.byId("cunny-8x32-ds-rp")!!.pageMs)
        assertEquals("8x32: 4.5 stars for speed", 9, ModelRatings.speed(ModelCatalog.byId("cunny-8x32-ds-rp")!!.pageMs))
    }

    @Test
    fun cunnyAndArtCnnComeInSizesLightestFirst() {
        fun family(source: ModelSource) = ModelCatalog.all.filter { it.source == source }
        val cunny = family(ModelSource.CUNNY)
        assertEquals(ModelCatalog.CUNNY_LEVELS.map { "cunny-$it-ds-rp" }, cunny.map { it.id })
        assertEquals(listOf("faster", "fast", "4x12", "4x16", "4x24", "4x32", "8x32"), ModelCatalog.CUNNY_LEVELS)
        val artcnn = family(ModelSource.ARTCNN)
        assertEquals(listOf("artcnn-c4f16-ds", "artcnn-c4f32-ds"), artcnn.map { it.id })
        for ((members, familyName) in listOf(cunny to "CuNNy 2×", artcnn to "ArtCNN 2×")) {
            // One family, each member at its own level, in order; heavier sizes have more weights.
            assertEquals(1, members.map { it.level!!.family }.distinct().size)
            assertEquals(members.indices.toList(), members.map { it.level!!.index })
            assertTrue(members.all { it.level!!.familyName == familyName && it.level!!.names.size == members.size })
            assertEquals(members.sortedBy { it.bin.bytes }, members)
            assertEquals(members.size, members.map { it.blurb }.filterNotNull().size)
        }
        // The 8x32 and C4F32 files are those the catalog had before.
        assertEquals("a28337ff2ea4b8a6bd3458251a62f2f94391d9ac64087dd16d57a022b85cae4f", ModelCatalog.byId("cunny-8x32-ds-rp")!!.bin.sha256)
        assertEquals("71dbfbd804f2d5f2703a961bcaf41fef311f6d79f619701058ffb8e6f81f9cc9", ModelCatalog.byId("artcnn-c4f32-ds")!!.bin.sha256)
        // Every other catalog model comes in one size.
        assertTrue(ModelCatalog.all.filter { it.source != ModelSource.CUNNY && it.source != ModelSource.ARTCNN }.all { it.level == null })
    }

    @Test
    fun everySourceHasModels() {
        for (s in ModelSource.entries) assertTrue(s.name, s.models.isNotEmpty())
    }

    @Test
    fun theOpenComicNoticeNamesItsAuthorAndLicense() {
        val text = File(assetDir, "opencomic-ai-models.txt").readText()
        assertTrue(text.contains("Oleguer Llopart Mora"))
        assertTrue(text.contains("https://creativecommons.org/licenses/by/4.0/"))
    }

    @Test
    fun theNoticesListEveryModelSource() {
        val notices = File("../THIRD-PARTY-NOTICES.md").readText()
        for (s in ModelSource.entries) assertTrue("${s.title} not in THIRD-PARTY-NOTICES.md", notices.contains("| [${s.title}](${s.url}) |"))
    }

    @Test
    fun everyModelTakesAPageWithinTheBudget() {
        for (m in ModelCatalog.all) assertTrue("${m.id}: ${m.pageMs} ms", m.pageMs in 1..ModelCatalog.MAX_PAGE_MS)
        // The medians measured of the built-in filters: 207 to 223 ms and 183 ms, rounded up.
        assertEquals(listOf(230L, 230L, 230L), listOf(BuiltInModels.QUICK, BuiltInModels.QUICK_MANGA, BuiltInModels.QUICK_STRONG).map { it.pageMs })
        assertEquals(190L, BuiltInModels.QUICK_DESCREEN.pageMs)
        // While reading one is past it, yet within the time the reader gives its pages.
        assertEquals(listOf("2x-nomosuni-compact-multijpg"), ModelCatalog.all.filter { it.statedMs > ModelCatalog.MAX_PAGE_MS }.map { it.id })
        for (m in ModelCatalog.all) assertTrue(m.id, m.statedMs <= m.pageMs * ReaderAi.WARM)
    }

    @Test
    fun ncnnConversionsKeepTheirNotices() {
        for (t in listOf("real-esrgan.txt", "waifu2x.txt")) {
            val text = File(assetDir, t).readText()
            assertTrue(t, text.contains("The MIT License") && text.contains("Copyright (c) 2019 nihui"))
        }
    }

    @Test
    fun upscalersListTheDefaultFirstAndTheSlowLast() {
        val ids = ModelCatalog.forStep(AiStep.UPSCALE).map { it.id }
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, ids.first())
        assertEquals(
            listOf(
                "waifu2x-upconv7-2x", "waifu2x-upconv7-2x-denoise0", "waifu2x-upconv7-2x-denoise1", "waifu2x-upconv7-2x-denoise2",
                "waifu2x-upconv7-2x-denoise3", "opencomic-ai-upscale-2x-compact-v2", "opencomic-ai-upscale-3x-compact-v2",
                "opencomic-ai-upscale-4x-compact-v2", "artcnn-c4f16-ds", "artcnn-c4f32-ds", "cunny-faster-ds-rp", "cunny-fast-ds-rp",
                "cunny-4x12-ds-rp", "cunny-4x16-ds-rp", "cunny-4x24-ds-rp", "cunny-4x32-ds-rp", "cunny-8x32-ds-rp", "realesr-animevideov3-x2", "realesr-animevideov3-x3", "realesr-animevideov3-x4",
                "4x-lsdir-compact-c3", "2x-nomosuni-compact-multijpg"
            ),
            ids
        )
        for (step in AiStep.entries) {
            val slow = ModelCatalog.forStep(step).map { it.slow }
            assertEquals("${step.key}: slow ones last", slow.sorted(), slow)
        }
    }

    @Test
    fun keepItSimpleHidesModelsOfSixteenSecondsAPageOrMore() {
        for (m in ModelCatalog.all) assertEquals(m.id, m.statedMs >= 16_000, m.slow)
        // The catalog's times from 10 s (each model's catalog row), while reading where timed so: one reaches the bar.
        val recorded = mapOf(
            "opencomic-ai-descreen-hard-fast-v3-256" to 15_400L, "realesr-animevideov3-x2" to 10_800L, "realesr-animevideov3-x3" to 11_100L,
            "realesr-animevideov3-x4" to 14_000L, "4x-lsdir-compact-c3" to 14_000L,
            "opencomic-ai-artifact-removal-compact-v2" to 14_800L, "opencomic-ai-descreen-hard-compact-v2" to 14_800L,
            "opencomic-ai-upscale-2x-compact-v2" to 15_700L, "2x-nomosuni-compact-multijpg" to 22_000L
        )
        assertEquals(recorded, ModelCatalog.all.filter { it.statedMs >= 10_000 }.associate { it.id to it.statedMs })
        assertEquals(listOf("2x-nomosuni-compact-multijpg"), ModelCatalog.all.filter { it.slow }.map { it.id })
        assertEquals(11L, ModelCatalog.byId("realesr-animevideov3-x2")!!.pageSeconds)
        assertEquals(15L, ModelCatalog.byId("opencomic-ai-descreen-hard-fast-v3-256")!!.pageSeconds)
        assertEquals(14L, ModelCatalog.byId("4x-lsdir-compact-c3")!!.pageSeconds)
    }

    @Test
    fun eachModelSaysWhatItDoes() {
        fun blurbOf(id: String) = ModelCatalog.byId(id)!!.blurb
        assertEquals(ModelBlurb.WAIFU2X, blurbOf("waifu2x-upconv7-2x"))
        for (n in 0..3) assertEquals(ModelBlurb.WAIFU2X_DENOISE, blurbOf("waifu2x-upconv7-2x-denoise$n"))
        for (x in 2..4) assertEquals(ModelBlurb.OPENCOMIC_UPSCALE, blurbOf("opencomic-ai-upscale-${x}x-compact-v2"))
        for (x in 2..4) assertEquals(ModelBlurb.REAL_ESRGAN_ANIME, blurbOf("realesr-animevideov3-x$x"))
        assertEquals(ModelBlurb.DESCREEN_V2, blurbOf("opencomic-ai-descreen-hard-compact-v2"))
        assertEquals(ModelBlurb.DESCREEN_V3, blurbOf("opencomic-ai-descreen-hard-fast-v3-256"))
        assertEquals(ModelBlurb.ARTIFACT_REMOVAL, blurbOf("opencomic-ai-artifact-removal-compact-v2"))
        assertEquals(ModelBlurb.ARTIFACT_REMOVAL_V3, blurbOf("opencomic-ai-artifact-removal-balanced-v3-ps"))
        for (size in ModelCatalog.CUNNY_LEVELS) assertEquals(ModelBlurb.CUNNY, blurbOf("cunny-$size-ds-rp"))
        for (size in ModelCatalog.ARTCNN_LEVELS) assertEquals(ModelBlurb.ARTCNN, blurbOf("artcnn-${size.lowercase()}-ds"))
        assertEquals(ModelBlurb.LSDIR, blurbOf("4x-lsdir-compact-c3"))
        assertEquals(ModelBlurb.NOMOSUNI, blurbOf("2x-nomosuni-compact-multijpg"))
    }

    @Test
    fun keepItSimpleOffersEveryCatalogModelButNomosUni() {
        val nomosUni = ModelCatalog.byId("2x-nomosuni-compact-multijpg")!!
        for (step in AiStep.entries) {
            val all = ModelCatalog.forStep(step)
            assertEquals(all, ModelCatalog.offered(step, keepSimple = false, current = null))
            assertEquals(all - nomosUni, ModelCatalog.offered(step, keepSimple = true, current = ModelCatalog.defaultFor(step)))
        }
        // Once chosen it stays offered.
        assertTrue(nomosUni in ModelCatalog.offered(AiStep.UPSCALE, keepSimple = true, current = nomosUni.id))
        // Both descreens are offered without advanced settings, v3 too.
        val descreens = listOf("opencomic-ai-descreen-hard-compact-v2", "opencomic-ai-descreen-hard-fast-v3-256")
        assertEquals(descreens, ModelCatalog.offered(AiStep.DESCREEN, true, null).map { it.id })
        assertEquals(descreens, ModelCatalog.offered(AiStep.DESCREEN, false, null).map { it.id })
    }

    @Test
    fun nomosUniIsHelamansTwoTimesUpscalerAndNoDefault() {
        val m = ModelCatalog.byId("2x-nomosuni-compact-multijpg")!!
        assertEquals(AiStep.UPSCALE, m.step)
        assertEquals(2, m.scale)
        assertEquals(ModelSource.HELAMAN, m.source)
        assertEquals(ModelCatalog.HOSTED_BASE + "2xnomosuni-compact-multijpg/2xNomosUni_compact_multijpg_fp16.bin", m.bin.url)
        assertEquals(1_205_752L + 3_940L, m.bytes)
        // Timed on the reference tablet, alone and while reading.
        assertEquals(9_800L to 22_000L, m.pageMs to m.readingMs)
        assertFalse(ModelCatalog.isDefault(m.id))
        // Another network than LSDIR 4x: it does not run in its place by itself.
        assertNull(ModelCatalog.twoX(ModelCatalog.byId("4x-lsdir-compact-c3")!!))
    }

    @Test
    fun balancedV3RunsUntiledWithItsReachAndIsNoDefault() {
        val m = ModelCatalog.byId("opencomic-ai-artifact-removal-balanced-v3-ps")!!
        assertEquals(AiStep.ARTIFACTS, m.step)
        assertEquals(1, m.scale)
        assertEquals(ModelSource.OPENCOMIC, m.source)
        assertEquals(Untiled(reach = 120), m.untiled)
        assertEquals(ModelCatalog.BASE + "artifact-removal/models/opencomic-ai-artifact-removal-balanced-v3-ps.bin", m.bin.url)
        assertEquals(8_435_508L + 34_114L, m.bytes)
        // Timed untiled at 3 s against Fast v2's 5.1 s, so listed before it.
        assertTrue(m.pageMs < ModelCatalog.byId("opencomic-ai-artifact-removal-compact-v2")!!.pageMs)
        assertFalse(m.slow)
        assertNull(ModelCatalog.defaultFor(AiStep.ARTIFACTS))
        assertTrue(m in ModelCatalog.offered(AiStep.ARTIFACTS, keepSimple = true, current = null))
        // Only it runs untiled.
        assertEquals(listOf(m), ModelCatalog.all.filter { it.untiled != null })
    }
}
