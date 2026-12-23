package minty.emanata.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OPDS addresses as entered: what is taken, and what of them is never shown. */
class CatalogAddressTest {
    private fun parsed(text: String) = (OpdsAddress.parse(text) as OpdsAddress.Parsed.Valid).address

    private fun problem(text: String) = (OpdsAddress.parse(text) as OpdsAddress.Parsed.Invalid).problem

    @Test
    fun anAddressKeepsItsPathAndQueryAndHidesThem() {
        val address = parsed(" books.example/opds/v1.2/catalog?key=abc%20d ")
        assertEquals(OpdsAddress(true, "books.example", 443, "/opds/v1.2/catalog?key=abc%20d"), address)
        assertEquals("https://books.example/opds/v1.2/catalog?key=abc%20d", address.url.toString())
        assertEquals("https://books.example:443/…", address.toString())
        assertFalse(Share("s", "S", address, "u", "p").toString().contains("abc"))
        assertEquals("/", parsed("https://books.example").feed)
        assertEquals("https://[2001:db8::1]:8443/x", OpdsAddress(true, "2001:db8::1", 8443, "/x").url.toString())
        assertEquals("https://[2001:db8::1]:8443/x", parsed("https://[2001:db8::1]:8443/x").url.toString())
    }

    @Test
    fun plainHttpIsTakenOnlyWithinTheUsersNetwork() {
        for (text in listOf("http://nas:8080/opds", "http://komga.lan/opds", "http://169.254.7.7/opds", "http://box.local/opds")) assertFalse(text, parsed(text).secure)
        for (text in listOf("http://books.example/opds", "http://192.0.2.10/opds", "https://x.onion/opds")) assertEquals(text, SharePath.Problem.INSECURE, problem(text))
    }

    @Test
    fun anAddressThatIsNoneIsTurnedDown() {
        assertEquals(SharePath.Problem.EMPTY, problem("  "))
        for (text in listOf("ftp://books.example/", "https://ann:pw@books.example/", "ann@books.example/opds", "https://", "https://a b/")) {
            assertEquals(text, SharePath.Problem.BAD_HOST, problem(text))
        }
    }

    @Test
    fun longNamesAndQueryValuesCountAsKeys() {
        assertEquals(setOf("0f1e2d3c4b", "a%2Fb9", "a/b9"), parsed("https://b.example/api/opds/0f1e2d3c4b?k=a%2Fb9&v=2").secrets.toSet())
        assertTrue(OpdsAddress(true, "b.example", 443, null).secrets.isEmpty())
    }
}
