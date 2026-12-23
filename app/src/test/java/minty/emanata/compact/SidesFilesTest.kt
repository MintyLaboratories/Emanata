package minty.emanata.compact

import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.SyntheticArt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The sides of pages being made anew wait in files, not on the heap. */
class SidesFilesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun sides(seed: Long) = SpreadSeams.sides(SyntheticArt.art(64, 300, seed), 64, 300)!!

    private fun assertSame(expected: SpreadSeams.Sides, found: SpreadSeams.Sides) {
        for ((a, b) in listOf(expected.left to found.left, expected.right to found.right)) {
            assertEquals(a.bands.size, b.bands.size)
            a.bands.zip(b.bands).forEach { (x, y) -> assertArrayEquals(x, y, 0f) }
        }
    }

    @Test
    fun eachPagesSidesReadBackUntilTheNextBook() {
        val dir = File(tmp.root, "sides")
        val files = SidesFiles(dir)
        assertNull(files.keep(null)())
        assertFalse("nothing kept, nothing made", dir.exists())
        val told = listOf(sides(1), sides(2))
        val back = told.map(files::keep)
        assertEquals(2, dir.list()!!.size)
        told.zip(back).forEach { (a, b) -> assertSame(a, b()!!) }
        files.clear()
        assertNull(back[0]())
        val next = files.keep(sides(3))
        assertNull("none of the book before", back[0]())
        assertSame(sides(3), next()!!)
    }
}
