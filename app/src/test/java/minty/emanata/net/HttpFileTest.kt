package minty.emanata.net

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

/** A file read over a [WebClient] by ranges: where its requests go after a redirect, and when that fails. */
class HttpFileTest {
    private val web = FakeWeb()
    private val client = WebClient("Books", web.https("books.example"), answerMs = { 10_000L }, base = web.client)
    private val bytes = Random(1).nextBytes(400_000)
    private var version = "\"v1\""

    @After
    fun tearDown() {
        client.close()
        web.close()
    }

    private fun open(path: String = "/b.cbz", listed: () -> Long = { throw IOException("Length unknown") }) =
        HttpFile(client, web.https("books.example", path), path, keepsAddress = true, listed = listed)

    private fun RemoteInput.at(position: Int, count: Int): ByteArray {
        val out = ByteArray(count)
        assertEquals(count, readFully(position.toLong(), out, 0, count))
        return out
    }

    @Test
    fun laterRangesGoStraightToWhereTheRedirectEnded() {
        web.moved("books.example", "/b.cbz", web.https("node1.example", "/x/b.cbz"))
        web.file("node1.example", "/x/b.cbz", bytes)
        open().use { file ->
            assertEquals(bytes.size.toLong(), file.length)
            for (at in listOf(300_000, 100_000)) assertArrayEquals(bytes.copyOfRange(at, at + 1000), file.at(at, 1000))
        }
        assertEquals(1, web.paths("books.example").size)
        assertEquals(3, web.paths("node1.example").size)
    }

    @Test
    fun aFailingNodeSendsTheReadBackToTheFirstAddressOnce() {
        web.moved("books.example", "/b.cbz", web.https("node1.example", "/b.cbz"))
        web.file("node1.example", "/b.cbz", bytes)
        web.file("node2.example", "/b.cbz", bytes)
        open().use { file ->
            web.status("node1.example", "/b.cbz", 503)
            web.moved("books.example", "/b.cbz", web.https("node2.example", "/b.cbz"))
            assertArrayEquals(bytes.copyOfRange(200_000, 201_000), file.at(200_000, 1000))
            assertArrayEquals(bytes.copyOfRange(100_000, 101_000), file.at(100_000, 1000))
            // From now on both fail: asked once each, then told.
            web.status("node2.example", "/b.cbz", 500)
            web.asked.clear()
            assertThrows(IOException::class.java) { file.at(300_000, 1000) }
            assertEquals(listOf("node2.example", "books.example", "node2.example"), web.asked.map { it.host })
        }
    }

    @Test
    fun aFileChangedMeanwhileFails() {
        web.file("books.example", "/b.cbz", bytes, etag = { version })
        open().use { file ->
            version = "\"v2\""
            val e = assertThrows(IOException::class.java) { file.at(200_000, 1000) }
            assertTrue(e.message!!, e.message!!.startsWith("Changed on Books"))
        }
    }

    /** Servers answer a date sent as If-Range, or a weak ETag, with the whole file. */
    @Test
    fun aFileKnownByItsDateOrAWeakTagIsReadInRangesAndFailsOnceChanged() {
        for (header in listOf("Last-Modified", "ETag")) {
            var value = if (header == "ETag") "W/\"v1\"" else "Fri, 02 Jan 2026 10:00:00 GMT"
            web.file("books.example", "/b.cbz", bytes)
            val whole = web.answerOf("books.example", "/b.cbz")
            web.on("books.example", "/b.cbz") { request ->
                assertEquals(null, request.getHeader("If-Range"))
                whole(request).removeHeader("ETag").setHeader(header, value)
            }
            open().use { file ->
                assertArrayEquals(bytes.copyOfRange(200_000, 201_000), file.at(200_000, 1000))
                value = value.replace("v1", "v2").replace("10:00", "10:01")
                val e = assertThrows(IOException::class.java) { file.at(300_000, 1000) }
                assertTrue(e.message!!, e.message!!.startsWith("Changed on Books"))
            }
        }
    }

    @Test
    fun aServerWithoutRangeStreamsAndHoldsNoTurn() {
        web.file("books.example", "/b.cbz", bytes, ranges = false)
        val files = List(WebClient.MAX_AT_ONCE + 1) { open() }
        for (file in files) assertArrayEquals(bytes.copyOfRange(0, 1000), file.at(0, 1000))
        assertArrayEquals(bytes.copyOfRange(390_000, 391_000), files[0].at(390_000, 1000))
        files.forEach { it.close() }
    }

    @Test
    fun aRangeNotAskedForIsRefused() {
        web.on("books.example", "/b.cbz") {
            okhttp3.mockwebserver.MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-399999/400000").setBody(okio.Buffer().write(bytes))
        }
        assertThrows(IOException::class.java) { open() }
    }

    @Test
    fun aFileSentWholeAgainAsAnotherVersionFails() {
        web.file("books.example", "/b.cbz", bytes, ranges = false, etag = { version })
        open().use { file ->
            assertArrayEquals(bytes.copyOfRange(200_000, 201_000), file.at(200_000, 1000))
            // The same version is sent again for a read behind.
            assertArrayEquals(bytes.copyOfRange(100_000, 101_000), file.at(100_000, 1000))
            version = "\"v2\""
            val e = assertThrows(IOException::class.java) { file.at(1_000, 1000) }
            assertTrue(e.message!!, e.message!!.startsWith("Changed on Books"))
        }
    }
}
