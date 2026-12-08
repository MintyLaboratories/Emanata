package minty.emanata.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AheadSlotTest {

    private val freed = ArrayList<String>()
    private val slot = AheadSlot<String> { freed += it }

    @Test
    fun aRunItDoesNotFitFreesIt() {
        slot.put("page")
        assertNull(slot.take { false })
        assertEquals(listOf("page"), freed)
        assertNull("empty after", slot.take { true })
        slot.drop()
        assertEquals("freed once", listOf("page"), freed)
    }

    @Test
    fun aRunItFitsTakesItUnfreed() {
        slot.put("page")
        assertEquals("page", slot.take { it == "page" })
        slot.drop()
        assertEquals(emptyList<String>(), freed)
    }

    @Test
    fun anotherPageOrADropFreesWhatItHolds() {
        slot.put("first")
        slot.put("second")
        assertEquals(listOf("first"), freed)
        slot.drop()
        slot.drop()
        assertEquals(listOf("first", "second"), freed)
    }
}
