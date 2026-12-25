package minty.emanata.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** Moving or deleting many files looks through the covers kept a few times, not for each file. */
class CoversAboveTest {
    private val asked = ArrayList<List<String>>()
    private val covers = CoversAbove { asked += it }

    @Test
    fun coversAreLookedThroughOncePerFolderAndAgainAtTheEnd() {
        for (i in 1..200) covers.changed("/net/s1/From/$i.cbz", "/net/s1/To/$i.cbz")
        assertEquals(listOf(listOf("/net/s1/From/1.cbz", "/net/s1/To/1.cbz")), asked)
        covers.ended()
        assertEquals(2, asked.size)
        assertEquals(setOf("/net/s1/From/1.cbz", "/net/s1/To/1.cbz"), asked.last().toSet())
    }

    @Test
    fun aFolderChangedOnceIsNotLookedForAgain() {
        covers.changed("/net/s1/From/1.cbz")
        covers.changed("/net/s1/To/1.cbz")
        covers.ended()
        assertEquals(listOf(listOf("/net/s1/From/1.cbz"), listOf("/net/s1/To/1.cbz")), asked)
    }
}
