package minty.emanata.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SignedNumberTest {

    @Test
    fun valuesAreSignedWithATypographicMinus() {
        assertEquals("+12", SignedNumber.text(12))
        assertEquals("−20", SignedNumber.text(-20))
        assertEquals("0", SignedNumber.text(0))
    }
}
