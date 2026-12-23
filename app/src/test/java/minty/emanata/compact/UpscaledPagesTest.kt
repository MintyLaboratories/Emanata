package minty.emanata.compact

import minty.emanata.net.ChangeRefused
import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.SyntheticArt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Finished pages kept for a job to go on from: found by what made them, never read damaged, let go of in time. */
class UpscaledPagesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dir get() = File(tmp.root, "pages")
    private val pages by lazy { UpscaledPages(dir) }
    private val page = ByteArray(500) { it.toByte() }

    private fun keyOf(page: ByteArray, recipe: String) = UpscaledPages.keyOf(UpscaledPages.contentOf(page), recipe)

    @Test
    fun aPageIsFoundByItsBytesAndWhatMadeItAlone() {
        val key = keyOf(page, "chain|q90")
        assertNull(pages.get(key))
        val put = pages.put(key, byteArrayOf(1, 2, 3))
        // By another instance, as after the app was stopped.
        val found = UpscaledPages(dir).get(keyOf(page.copyOf(), "chain|q90"))!!
        assertArrayEquals(byteArrayOf(1, 2, 3), found.bytes)
        assertEquals(put.file, found.file)
        assertArrayEquals(found.bytes, found.file.readBytes())
        assertEquals(setOf(key), pages.keys())
        assertNull("another chain or quality", pages.get(keyOf(page, "chain|q80")))
        assertNull("another page", pages.get(keyOf(page.copyOf(499), "chain|q90")))
        assertNotEquals("the two never run into each other", keyOf("b|c".toByteArray(), "a"), keyOf("c".toByteArray(), "a|b"))
    }

    @Test
    fun aHalfWrittenOrDamagedPageIsNeverRead() {
        val key = keyOf(page, "x")
        val file = pages.put(key, ByteArray(100) { 7 }).file
        assertEquals("no other file left", listOf(file), dir.listFiles()!!.toList())
        file.writeBytes(ByteArray(60) { 7 })
        assertNull(pages.get(key))
        assertFalse("gone, to be made again", file.exists())
        // As if stopped while writing.
        File(dir, "$key.tmp").writeBytes(ByteArray(40))
        assertNull(pages.get(key))
        assertEquals("half a page is none", emptySet<String>(), pages.keys())
        assertNotNull(pages.put(key, ByteArray(100) { 7 }))
        assertArrayEquals(ByteArray(100) { 7 }, pages.get(key)!!.bytes)
    }

    @Test
    fun thePagesSidesAreKeptBesideItAndGoWithIt() {
        val key = keyOf(page, "a")
        val art = SyntheticArt.art(64, 300, 5)
        val sides = SpreadSeams.sides(art, 64, 300)!!
        assertNull(pages.sides(key))
        pages.putSides(key, sides)
        assertNull("no page with them", pages.get(key))
        assertEquals(emptySet<String>(), pages.keys())
        assertEquals("not counted among the pages", 0L, pages.bytes(setOf(key)))
        pages.put(key, ByteArray(10))
        val back = UpscaledPages(dir).sides(key)!!
        for ((a, b) in listOf(sides.left to back.left, sides.right to back.right)) {
            assertEquals(a.bands.size, b.bands.size)
            a.bands.zip(b.bands).forEach { (x, y) -> assertArrayEquals(x, y, 0f) }
        }
        // Damaged: none.
        dir.listFiles()!!.first { it.extension == "sides" }.let { f -> f.writeBytes(f.readBytes().also { it[9] = (it[9] + 1).toByte() }) }
        assertNull(pages.sides(key))
        pages.putSides(key, sides)
        pages.forget(setOf(key))
        assertEquals(0, dir.list()!!.size)
    }

    @Test
    fun aFullDeviceRefusesAPageAndKeepsTheRest() {
        var free = Long.MAX_VALUE
        val pages = UpscaledPages(dir) { free }
        val first = keyOf(page, "a")
        pages.put(first, ByteArray(100))
        free = Compactor.SPARE_BYTES + 99
        val refused = assertThrows(ChangeRefused::class.java) { pages.put(keyOf(page, "b"), ByteArray(100)) }
        assertEquals(ChangeRefused.Why.DEVICE_FULL, refused.why)
        assertNotNull(pages.get(first))
        assertEquals(100L, pages.bytes(setOf(first)))
        assertEquals("another book's", 0L, pages.bytes(setOf(keyOf(page, "b"))))
    }

    @Test
    fun pagesGoWithTheirBookAndOnceOldAndWithTheCacheButForARunningJob() {
        val keys = listOf("a", "b", "c").map { keyOf(page, it) }
        for (k in keys) pages.put(k, ByteArray(10))
        pages.forget(setOf(keys[0]))
        assertNull(pages.get(keys[0]))
        val now = System.currentTimeMillis()
        dir.listFiles()!!.first { it.name.startsWith(keys[1]) }.setLastModified(now - UpscaledPages.KEEP_MS)
        UpscaledPages.trim(dir, now)
        assertNull("a week old", pages.get(keys[1]))
        assertNotNull(pages.get(keys[2]))
        UpscaledPages.using { UpscaledPages.clear(dir) }
        assertNotNull("a job reads it", pages.get(keys[2]))
        UpscaledPages.clear(dir)
        assertNull(pages.get(keys[2]))
        assertEquals(0L, pages.bytes(keys.toSet()))
        UpscaledPages.trim(dir)
    }

    @Test
    fun aPageUsedAgainIsYoungAgain() {
        val key = keyOf(page, "a")
        val file = pages.put(key, ByteArray(10)).file
        file.setLastModified(1_000)
        pages.get(key)
        UpscaledPages.trim(dir)
        assertTrue(file.exists())
    }
}
