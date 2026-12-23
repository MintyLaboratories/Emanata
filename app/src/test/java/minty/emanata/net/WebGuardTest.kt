package minty.emanata.net

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The address rules' corners the search site tests do not reach ([SiteIconsTest] has the rest). */
class WebGuardTest {
    private val public = "https://books.example/".toHttpUrl()
    private val own = "http://nas.lan/".toHttpUrl()

    private fun goes(site: String, from: String, to: String) = WebGuard.mayGo(site.toHttpUrl(), from.toHttpUrl(), to.toHttpUrl())

    @Test
    fun neverFromHttpsToHttpEvenWithinTheUsersNetwork() {
        assertFalse(goes("https://nas.lan/", "https://nas.lan/", "http://nas.lan/a"))
        assertTrue(goes("http://nas.lan/", "http://nas.lan/", "https://nas.lan/a"))
        assertTrue(goes("http://nas.lan/", "http://nas.lan/", "http://komga:25600/a"))
    }

    @Test
    fun addressesWrittenOddlyAreRefusedFromAPublicSite() {
        for (host in listOf("127.0.0.1", "169.254.7.9", "[::1]", "[::ffff:127.0.0.1]", "[fd00::1]", "[fe80::1]", "0.0.0.0")) {
            assertFalse(host, WebGuard.mayGo(public, public, "https://$host/a".toHttpUrl()))
        }
        assertTrue(WebGuard.refusedAddress("1.2.3", public = false))
        assertTrue(WebGuard.refusedAddress("010.0.0.1", public = false))
        assertTrue(WebGuard.mayGo(own, own, "http://169.254.7.9/a".toHttpUrl()))
    }

    @Test
    fun anIpv6AddressCarryingOneOfTheUsersNetworkIsRefusedFromAPublicSite() {
        // NAT64 and 6to4 forms of loopback, link-local and broadcast addresses.
        for (host in listOf("[64:ff9b::7f00:1]", "[64:ff9b::a9fe:102]", "[2002:7f00:1::1]", "[2002:a9fe:102::]", "[64:ff9b::ffff:ffff]", "255.255.255.255", "240.0.0.1")) {
            assertTrue(host, WebGuard.refusedAddress(host, public = true))
            assertFalse(host, WebGuard.refusedAddress(host, public = false))
        }
        // The local-use NAT64 prefix: a private address behind a /96, a /48 and a /64.
        for (host in listOf("[64:ff9b:1::c0a8:101]", "[64:ff9b:1:c0a8:1:100::]", "[64:ff9b:1:0:c0:a801:100:0]")) {
            assertTrue(host, WebGuard.refusedAddress(host, public = true))
            assertFalse(host, WebGuard.refusedAddress(host, public = false))
        }
        // Public ones carried the same way, a look-alike prefix, and the range VPN apps give public names.
        for (host in listOf("[64:ff9b::c000:209]", "[64:ff9b:1::c000:209]", "[2002:c000:209::1]", "[64:ff9b:0:1::7f00:1]", "198.18.0.7")) {
            assertFalse(host, WebGuard.refusedAddress(host, public = true))
        }
    }

    @Test
    fun aRefusalIsFoundUnderWhatWrapsIt() {
        class Inside : java.io.IOException(), WebGuard.IntoOwnNetwork
        assertTrue(WebGuard.intoOwnNetwork(java.io.IOException(RuntimeException(Inside()))))
        assertFalse(WebGuard.intoOwnNetwork(java.io.IOException("timeout")))
    }
}
