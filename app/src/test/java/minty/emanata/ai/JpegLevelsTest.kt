package minty.emanata.ai

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** A JPEG's quality from its luma table, and the waifu2x vgg_7 art level it picks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class JpegLevelsTest {
    private val auto = ModelCatalog.VGG7_AUTO

    @Test
    fun theQualityOfAnIjgTableIsTheOneItWasMadeFor() {
        for (q in 5..95) assertEquals("q$q", q.toDouble(), JpegQuality.of(ijg(q)).toDouble(), 1.0)
        // Every step 1 (quality 100) and every step 255 (the coarsest) stay on the scale.
        assertTrue(JpegQuality.of(FloatArray(64) { 1f }) >= 98)
        assertEquals(1, JpegQuality.of(FloatArray(64) { 255f }))
    }

    @Test
    fun theQualityOfAFileIsTheOneItWasSavedAt() {
        val art = DeJpegTest.art()
        for (q in listOf(30, 50, 70, 85, 95)) {
            val tables = JpegTables.parse(DeJpegTest.jpeg(art, q))!!
            assertEquals("q$q", q.toDouble(), JpegQuality.of(tables.luma).toDouble(), 1.0)
        }
    }

    @Test
    fun eachQualityRunsTheLevelThatDidBestThere() {
        val expected = mapOf(100 to 0, 85 to 0, 80 to 0, 79 to 1, 70 to 1, 60 to 1, 59 to 2, 50 to 2, 40 to 2, 39 to 3, 10 to 3, 1 to 3)
        for ((q, level) in expected) assertEquals("q$q", level, auto.indexFor(q))
        assertEquals("not a JPEG", 1, auto.indexFor(null))
        val art = DeJpegTest.art()
        assertEquals(auto.levels[2], auto.levelFor(JpegTables.parse(DeJpegTest.jpeg(art, 50))))
        assertEquals(auto.levels[0], auto.levelFor(JpegTables.parse(DeJpegTest.jpeg(art, 90))))
        assertEquals(auto.levels[1], auto.levelFor(null))
    }

    @Test
    fun theAutoSetHoldsEveryLevelAndItsPagesChangeWithTheRule() {
        assertEquals(ModelCatalog.VGG7_LEVELS, auto.levels)
        assertEquals((0..3).map { "waifu2x-vgg7-art-noise$it" }, auto.levels.map { it.id })
        // Pages made before a JPEG XL's own JPEG was read (q1) are made again.
        assertTrue(auto.fingerprint, auto.fingerprint.startsWith("q2:"))
        assertEquals(auto.levels.flatMap { it.files }, auto.files)
        assertEquals(auto.levels.sumOf { it.bytes }, auto.bytes)
        assertEquals(AiStep.ARTIFACTS, auto.step)
        assertEquals(1, auto.scale)
        for (l in auto.levels) assertTrue(l.id, auto.fingerprint.contains(l.fingerprint))
        assertNotEquals(auto.fingerprint, auto.copy(version = auto.version + 1).fingerprint)
    }

    @Test
    fun theLevelsAreHostedConversionsUnderTheirLicense() {
        for (l in auto.levels) {
            assertEquals(ModelSource.WAIFU2X_VGG7, l.source)
            for (f in l.files) assertTrue(f.url, f.url.startsWith(ModelCatalog.HOSTED_BASE + "waifu2x-vgg7-art/"))
            assertTrue(l.id, l.pageMs < ModelCatalog.byId("opencomic-ai-artifact-removal-compact-v2")!!.pageMs)
        }
        // One network: the same layers, the weights told apart.
        assertEquals(1, auto.levels.map { it.param.sha256 }.distinct().size)
        assertEquals(4, auto.levels.map { it.bin.sha256 }.distinct().size)
        val text = File("src/main/assets/licenses/waifu2x-vgg7.txt").readText()
        assertTrue(text.startsWith("The MIT License") && text.contains("Copyright (C) 2015 nagadomi"))
        assertEquals(auto.levels + auto, ModelSource.WAIFU2X_VGG7.models.sortedBy { if (it === auto) 1 else 0 })
    }

    /** The IJG luma table for quality [q], as libjpeg makes it for a baseline file. */
    private fun ijg(q: Int): FloatArray {
        val base = intArrayOf(
            16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56,
            14, 17, 22, 29, 51, 87, 80, 62, 18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92,
            49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99
        )
        val scale = if (q < 50) 5000 / q else 200 - 2 * q
        return FloatArray(64) { ((base[it] * scale + 50) / 100).coerceIn(1, 255).toFloat() }
    }
}
