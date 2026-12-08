package minty.emanata.ai

import minty.emanata.util.Notices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The shader chains offered: Anime4K at its pinned release, seven families in five levels, under its MIT notice. */
class ShaderCatalogTest {

    @Test
    fun everyFamilyComesInEveryLevel() {
        assertEquals(listOf("S", "M", "L", "VL", "UL"), ShaderCatalog.LEVELS)
        val families = ShaderCatalog.all.map { it.level.family }.distinct()
        assertEquals(
            listOf("anime4k-a", "anime4k-b", "anime4k-c", "anime4k-upscale", "anime4k-upscale-denoise", "anime4k-restore", "anime4k-restore-soft"),
            families
        )
        for (f in families) {
            val levels = ShaderCatalog.family(f)
            assertEquals(f, (0..4).toList(), levels.map { it.level.index })
            assertEquals(f, levels.map { "$f-${it.level.name.lowercase()}" }, levels.map { it.id })
            assertTrue(f, levels.all { it.name == "${it.level.familyName}, ${it.level.name}" && it.level.names == ShaderCatalog.LEVELS })
            assertEquals("the AiModel view", levels.map { it.level }, levels.map { (it as AiModel).level })
        }
        // Of the ncnn models, only CuNNy's and ArtCNN's come in sizes, families apart from Anime4K's.
        assertEquals(setOf("cunny-ds", "artcnn-ds"), ModelCatalog.all.mapNotNull { it.level?.family }.toSet())
        assertTrue(families.none { f -> ModelCatalog.all.any { it.level?.family == f } })
        assertEquals(
            listOf(
                ModelBlurb.ANIME4K_A, ModelBlurb.ANIME4K_B, ModelBlurb.ANIME4K_C, ModelBlurb.ANIME4K_UPSCALE, ModelBlurb.ANIME4K_UPSCALE_DENOISE,
                ModelBlurb.ANIME4K_RESTORE, ModelBlurb.ANIME4K_RESTORE_SOFT
            ),
            families.map { f -> ShaderCatalog.family(f).map { it.blurb }.distinct().single() }
        )
    }

    @Test
    fun chainsHoldTheFilesOfTheirMode() {
        fun names(id: String) = ShaderCatalog.byId(id)!!.files.map { it.name }
        assertEquals(listOf("Anime4K_Clamp_Highlights.glsl", "Anime4K_Restore_CNN_UL.glsl", "Anime4K_Upscale_CNN_x2_UL.glsl"), names("anime4k-a-ul"))
        assertEquals(listOf("Anime4K_Clamp_Highlights.glsl", "Anime4K_Restore_CNN_Soft_M.glsl", "Anime4K_Upscale_CNN_x2_M.glsl"), names("anime4k-b-m"))
        assertEquals(listOf("Anime4K_Clamp_Highlights.glsl", "Anime4K_Upscale_Denoise_CNN_x2_S.glsl"), names("anime4k-c-s"))
        assertEquals(listOf("Anime4K_Upscale_CNN_x2_VL.glsl"), names("anime4k-upscale-vl"))
        assertEquals(listOf("Anime4K_Upscale_Denoise_CNN_x2_L.glsl"), names("anime4k-upscale-denoise-l"))
        // The restores alone, at every level: the files modes A and B run.
        for (l in ShaderCatalog.LEVELS) {
            assertEquals(listOf("Anime4K_Restore_CNN_$l.glsl"), names("anime4k-restore-${l.lowercase()}"))
            assertEquals(listOf("Anime4K_Restore_CNN_Soft_$l.glsl"), names("anime4k-restore-soft-${l.lowercase()}"))
            assertEquals(ShaderCatalog.byId("anime4k-a-${l.lowercase()}")!!.files[1], ShaderCatalog.byId("anime4k-restore-${l.lowercase()}")!!.files.single())
            assertEquals(ShaderCatalog.byId("anime4k-b-${l.lowercase()}")!!.files[1], ShaderCatalog.byId("anime4k-restore-soft-${l.lowercase()}")!!.files.single())
        }
    }

    @Test
    fun filesComeUnchangedFromThePinnedRelease() {
        assertTrue(ShaderCatalog.COMMIT.matches(Regex("[0-9a-f]{40}")))
        assertEquals("https://raw.githubusercontent.com/bloc97/Anime4K/${ShaderCatalog.COMMIT}/glsl/", ShaderCatalog.BASE)
        val byName = HashMap<String, ModelFile>()
        for (m in ShaderCatalog.all) {
            // The restores alone clean at 1x; every other chain upscales 2x.
            val restore = m.level.family.startsWith("anime4k-restore")
            assertEquals(m.id, if (restore) AiStep.ARTIFACTS else AiStep.UPSCALE, m.step)
            assertEquals(m.id, if (restore) 1 else 2, m.scale)
            assertEquals(ModelSource.ANIME4K, m.source)
            assertEquals(m.files.sumOf { it.bytes }, m.bytes)
            for (f in m.files) {
                assertTrue(f.url, f.url.startsWith(ShaderCatalog.BASE) && f.url.endsWith("/" + f.name) && f.name.endsWith(".glsl"))
                assertTrue(f.sha256, f.sha256.matches(Regex("[0-9a-f]{64}")))
                assertTrue(f.name, f.bytes > 1000)
                // A file shared by chains is the same file everywhere.
                byName.put(f.name, f)?.let { assertEquals(f.name, it, f) }
            }
            assertEquals(m.files.map { it.name }.size, m.files.map { it.name }.toSet().size)
        }
        assertEquals("one clamp, twenty networks", 21, byName.size)
        assertEquals(byName.size, byName.values.map { it.sha256 }.toSet().size)
    }

    @Test
    fun aChainsFingerprintChangesWithAnyOfItsFilesAndTheRunner() {
        val a = ShaderCatalog.byId("anime4k-a-ul")!!
        val b = ShaderCatalog.byId("anime4k-b-ul")!!
        assertTrue(a.fingerprint != b.fingerprint)
        val parts = a.fingerprint.split(':')
        assertEquals("r${ShaderSource.RUNNER}", parts.first())
        assertEquals(a.files.map { it.sha256.take(16) }, parts.drop(1))
    }

    @Test
    fun idsDoNotClashWithTheCatalogsOrTheStores() {
        val ids = ShaderCatalog.all.map { it.id }
        assertEquals(35, ids.size)
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.none { ModelCatalog.byId(it) != null })
        for (m in ShaderCatalog.all) assertEquals(m, Models.byId(m.id))
        for (id in ids) assertTrue(id, id.matches(Regex("[a-z0-9][a-z0-9._-]*")))
        assertTrue(ShaderCatalog.all.all { it in ModelCatalog.sets })
        assertNull(ShaderCatalog.byId(null))
    }

    @Test
    fun pickersOfferEveryLevel() {
        assertEquals(25, ShaderCatalog.forStep(AiStep.UPSCALE).size)
        val restores = ShaderCatalog.forStep(AiStep.ARTIFACTS)
        assertEquals(listOf("anime4k-restore", "anime4k-restore-soft"), restores.map { it.level.family }.distinct())
        assertEquals(10, restores.size)
        assertTrue(ShaderCatalog.forStep(AiStep.DESCREEN).isEmpty())
        for (simple in listOf(true, false)) {
            // Among the ncnn upscalers by speed, before the slow ones.
            val offered = Models.offered(AiStep.UPSCALE, keepSimple = simple, current = null)
            assertEquals("anime4k-upscale-s", offered.first().id)
            val slow = offered.map { it.slow }
            assertEquals(slow.sorted(), slow)
            assertTrue("kept simple: $simple", offered.containsAll(ShaderCatalog.forStep(AiStep.UPSCALE)))
            // Artifact removal offers the JPEG cleanups fastest first, then the restores as a group of their own, fastest first.
            val cleanups = Models.offered(AiStep.ARTIFACTS, keepSimple = simple, current = null)
            val jpeg = cleanups.dropLast(restores.size)
            assertEquals("kept simple: $simple", restores.toSet(), cleanups.takeLast(restores.size).toSet())
            assertTrue("kept simple: $simple", jpeg.isNotEmpty() && jpeg.none { it in restores })
            assertEquals("anime4k-restore-s", cleanups[jpeg.size].id)
            assertTrue("after the cleanups though faster", restores.first().pageMs < jpeg.first().pageMs)
            for (group in listOf(jpeg, cleanups.takeLast(restores.size))) {
                val times = group.map { it.pageMs }.filter { it > 0 }
                assertEquals(times.sorted(), times)
            }
        }
    }

    @Test
    fun everyChainTakesAPageWithinTheBudget() {
        for (m in ShaderCatalog.all) assertTrue("${m.id}: ${m.pageMs} ms", m.pageMs in 1..ModelCatalog.MAX_PAGE_MS)
        for (f in ShaderCatalog.all.map { it.level.family }.distinct()) {
            val times = ShaderCatalog.family(f).map { it.pageMs }
            assertEquals("$f: heavier levels take longer", times.sorted(), times)
        }
        assertTrue(ShaderCatalog.all.none { it.slow })
        // Chains of one network shape take the same time; C runs Upscale + Denoise's network after the clamp.
        fun times(f: String) = ShaderCatalog.family(f).map { it.pageMs }
        assertEquals(times("anime4k-a"), times("anime4k-b"))
        assertEquals(times("anime4k-upscale"), times("anime4k-upscale-denoise"))
        assertEquals(times("anime4k-restore"), times("anime4k-restore-soft"))
        assertTrue(times("anime4k-c").zip(times("anime4k-upscale-denoise")).all { (c, d) -> c >= d })
        // A restore writes a quarter of the pixels Upscale writes at its level.
        assertTrue(times("anime4k-restore").zip(times("anime4k-upscale")).all { (r, u) -> r < u })
    }

    @Test
    fun anime4ksNoticeIsShippedListedAndInTheNotices() {
        val s = ModelSource.ANIME4K
        assertEquals("MIT License", s.license)
        assertEquals(ShaderCatalog.REPOSITORY, s.repository)
        val text = File("src/main/assets/licenses/anime4k.txt").readText()
        assertTrue(text.startsWith("MIT License") && text.contains("Copyright (c) 2019 bloc97"))
        val notice = Notices.models.single { it.name == "Anime4K" }
        assertTrue(notice.note!!, notice.note!!.contains("Anime4K A (sharp) 2× (S/M/L/VL/UL)"))
        assertTrue(notice.note!!.contains("from ${ShaderCatalog.REPOSITORY} and run on this device only"))
        assertTrue(Notices.models.single { it.name == "waifu2x" }.note!!.contains("from ${ModelCatalog.REPOSITORY}"))
        assertTrue(File("../THIRD-PARTY-NOTICES.md").readText().contains("| [Anime4K](https://github.com/bloc97/Anime4K) | bloc97 | MIT |"))
    }
}
