package minty.emanata.net

import android.app.Application
import minty.emanata.data.BookIds
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Fixtures.entry
import minty.emanata.reader.PageSource
import minty.emanata.reader.PageSources
import minty.emanata.testing.Xxh3Port
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import kotlin.random.Random

/** Books on SMB shares, read by the real client against [FakeSmbServer], replaced there as they are opened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SmbBooksTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var files: FakeSmbFiles
    private lateinit var server: FakeSmbServer

    @Before
    fun setUp() {
        BookIds.reset()
        BookIds.hasher = Xxh3Port
        dir = tmp.newFolder("share")
        files = FakeSmbFiles(dir)
        server = FakeSmbServer(listOf(FakeSmbServer.SMB_2_1), sessions = { FakeSmbServer.Answer() }, files = files)
        Remotes.serve(listOf(Share("s1", "Share A", SharePath("127.0.0.1", server.port, "books", ""), "user", "secret"))) { SmbFs(it) }
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        server.close()
        BookIds.reset()
    }

    /** Version [no] of the pages of a book, as long as those of any other. */
    private fun pages(no: Int) = Array(4) { entry("%02d.jpg".format(it), Random(no * 10 + it).nextBytes(5_000)) }

    private fun nested(no: Int) = pages(no).let { all ->
        Fixtures.tarBytes(entry("1.cbt", Fixtures.tarBytes(all[0], all[1])), entry("2.cbt", Fixtures.tarBytes(all[2], all[3])))
    }

    private fun solid(no: Int) = Fixtures.rar5Bytes(*pages(no), solid = true)

    private fun time(no: Int) = 1_600_000_000_000 + no * 60_000

    private fun put(name: String, bytes: ByteArray, time: Long) = assertTrue(File(dir, name).apply { writeBytes(bytes) }.setLastModified(time))

    private fun listed(name: String) = Remotes.list("/net/s1").single { it.name == name }

    /** Which version each page of [source] is of. */
    private fun versionsOf(source: PageSource, of: IntRange) =
        List(source.pageCount) { i -> source.pageBytes(i).let { bytes -> of.single { pages(it)[i].second.contentEquals(bytes) } } }

    /** Replaced at each of the requests of opening it in turn: what was kept of the old book is never shown as the new one's. */
    @Test
    fun aBookReplacedAsItOpensLeavesNothingOfItselfInTheNewOne() {
        for ((name, made) in listOf<Pair<String, (Int) -> ByteArray>>("n.cbt" to ::nested, "s.cbr" to ::solid)) {
            var at = 0
            var no = 0
            // Made once each: a tar holds the time it was made.
            val all = HashMap<Int, ByteArray>()
            fun make(no: Int) = all.getOrPut(no) { made(no) }
            do {
                val old = ++no
                val new = ++no
                assertEquals(make(old).size, make(new).size)
                put(name, make(old), time(old))
                val cacheDir = tmp.newFolder()
                val file = listed(name)
                var asked = 0
                server.around = { _, answer ->
                    synchronized(files) {
                        if (asked++ == at) files.replace(name, make(new), time(new))
                        answer()
                    }
                }
                val read = try {
                    PageSources.open(file, "UTF-8", cacheDir).use { source ->
                        val read = versionsOf(source, old..new)
                        val key = BookIds.keyOf(tmp.newFile().apply { writeBytes(make(read.first())) })
                        assertTrue("$name at $at: ${source.bookKey}", source.bookKey == key || !source.bookKey!!.startsWith("id:"))
                        read
                    }
                } catch (e: IOException) {
                    emptyList()
                }
                assertTrue("$name at $at: $read", read.distinct().size <= 1)
                val replaced = asked > at
                server.around = { _, answer -> answer() }
                val now = if (replaced) new else old
                PageSources.open(listed(name), "UTF-8", cacheDir).use { assertEquals("$name at $at", List(4) { now }, versionsOf(it, old..new)) }
                at++
            } while (replaced)
            assertTrue("$at requests", at > 4)
        }
    }

    /** Windows lists a link with its own time and size, and opens the file it points to. */
    @Test
    fun aBookThatIsALinkKeepsItsIdAsListedAndItsPagesByItsFile() {
        files.tags["s.cbr"] = FakeSmbFiles.LINK_TAG
        files.linkTime = time(-60)
        put("s.cbr", solid(1), time(1))
        val cacheDir = tmp.newFolder()
        val file = listed("s.cbr")
        val id = BookIds.of(file)
        assertEquals(id, BookIds.known(listed("s.cbr")))
        PageSources.open(file, "UTF-8", cacheDir).use { assertArrayEquals(pages(1)[1].second, it.pageBytes(1)) }
        files.replace("s.cbr", solid(2), time(2))
        PageSources.open(listed("s.cbr"), "UTF-8", cacheDir).use { assertEquals(List(4) { 2 }, versionsOf(it, 1..2)) }
    }
}
