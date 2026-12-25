package minty.emanata.ui

import minty.emanata.ui.ListPlaces.Place
import minty.emanata.ui.ListPlaces.Shown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ListPlacesTest {
    private val places = ListPlaces()
    private val browse = Shown(0, "/a/b")
    private val history = Shown(2, null)
    private val bookmarks = Shown(3, null)

    private fun at(position: Int) = Place("k$position", "k${position + 1}", position, -5, null)

    @Test
    fun eachTabComesBackToItsOwnPlace() {
        places.switch(browse, history, at(7))
        assertEquals(ListPlaces.TOP, places.take())
        assertNull("told once", places.take())
        places.switch(history, bookmarks, at(9))
        assertEquals(ListPlaces.TOP, places.take())
        places.switch(bookmarks, browse, null)
        assertEquals(at(7), places.take())
        // A folder opened keeps the tabs'.
        places.switch(browse, Shown(0, "/c"), at(8))
        assertEquals(ListPlaces.TOP, places.take())
        places.switch(Shown(0, "/c"), history, at(1))
        assertEquals(at(9), places.take())
        // Left at its top, it opens there.
        places.switch(history, bookmarks, null)
        places.take()
        places.switch(bookmarks, history, at(3))
        assertEquals(ListPlaces.TOP, places.take())
    }

    /** The list on screen is still that of the tab before. */
    @Test
    fun aTabLeftBeforeItShowedKeepsThePlaceItHad() {
        places.switch(history, browse, at(9))
        places.take()
        places.switch(browse, history, at(7))
        places.switch(history, browse, at(7))
        assertEquals(at(7), places.take())
        places.switch(browse, history, at(7))
        assertEquals(at(9), places.take())
    }

    @Test
    fun aScreenMadeAnewIsToldWhereTheListItShowsWas() {
        places.stop(history, at(4))
        assertNull(places.back(browse))
        places.stop(history, at(4))
        assertEquals(at(4), places.back(history))
        assertNull(places.back(history))
        // One still being listed is not the list on screen.
        places.switch(history, browse, at(4))
        places.stop(browse, at(4))
        assertNull(places.back(browse))
    }

    @Test
    fun aPlaceFollowsItsItem() {
        val place = Place("c", "d", 2, 0, null)
        fun now(vararg keys: String) = place.positionNow(0, { false }) { keys.indexOf(it) }
        assertEquals(2, now("a", "b", "c", "d"))
        assertEquals(4, now("x", "y", "a", "b", "c", "d"))
        assertEquals("those before it went", 0, now("c", "d"))
        assertEquals("another came after it", 1, now("a", "c", "x", "d"))
        assertEquals("it alone went to the front", 2, now("c", "a", "b", "d"))
        assertEquals("and others too", 3, now("c", "x", "a", "b", "d"))
        assertEquals("it went", 3, now("x", "a", "b", "d"))
        assertEquals("both went", 2, now("a", "b", "e"))
        // Below the Recent row.
        assertEquals(3, Place("b", "c", 3, 0, null).positionNow(1, { it == 0 }) { listOf("-", "b", "x", "a", "c").indexOf(it) })
    }

    /** Rows named "-" are headers. */
    @Test
    fun aHeaderStaysBeforeItsItems() {
        fun now(place: Place, vararg keys: String) = place.positionNow(if (keys[0] == "-") 1 else 0, { keys[it] == "-" }) { keys.indexOf(it) }
        val recent = Place(null, "a", 0, -20, null)
        assertEquals(0, now(recent, "-", "a", "b"))
        assertEquals("the header went", 0, now(recent, "a", "b"))
        assertEquals("its first item went", 0, now(recent, "-", "b"))
        val section = Place(null, "c", 3, -10, null)
        assertEquals(3, now(section, "-", "a", "b", "-", "c", "d"))
        assertEquals("another came above", 4, now(section, "-", "x", "a", "b", "-", "c", "d"))
        assertEquals("sections went", 2, now(section, "a", "b", "c", "d"))
        assertEquals("it was closed", 3, now(section, "-", "a", "b", "-", "-", "e"))
    }
}
