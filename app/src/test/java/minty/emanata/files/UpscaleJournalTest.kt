package minty.emanata.files

import minty.emanata.data.BookId
import minty.emanata.data.ReadingDirection
import minty.emanata.files.UpscaleJournal.Folder
import minty.emanata.files.UpscaleJournal.Item
import minty.emanata.files.UpscaleJournal.Loose
import minty.emanata.files.UpscaleJournal.Packed
import minty.emanata.files.UpscaleJournal.Placed
import minty.emanata.files.UpscaleJournal.Run
import minty.emanata.meta.BookMetadata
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

/** Upscale runs kept until they end: read back as they were, each given once, and how often the app stopped in them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class UpscaleJournalTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private val journal get() = UpscaleJournal(dir)

    private val plain = Run(listOf(Item("/a.cbz", Node("a.cbz", false, 10, 20), listOf("m"), "none"), Item("/b.cbz", null, listOf("m"), "none")), 90, 7, inPlace = false, skipHidden = false)

    @Before
    fun setUp() {
        UpscaleJournal.stopped()
        dir = File(tmp.root, "runs")
    }

    /** The runs left after the app stopped. */
    private fun next(): List<UpscaleJournal.Left> {
        UpscaleJournal.stopped()
        return journal.left()
    }

    @Test
    fun aRunComesBackAsItWas() {
        val packed = Packed(listOf(Loose("1.jpg", 5_000_000_000, 1_700_000_000_123, BookId(-7), 0), Loose(".more/notes.txt", 0, 1, null, null)), 1, listOf(".more/notes.txt"), keep = true)
        val run = Run(
            listOf(
                Item("/x/Ä \"b\".cbz", Node("Ä \"b\".cbz", false, 5_000_000_000, 1_700_000_000_123, isLink = true), listOf("one", "two"), "three", placed = Placed("/x/c.cbz", BookId(-5))),
                Item("/x/dir", Node("dir", true, 0, 7), listOf("two"), "main", Folder("dir.cbz", listOf("notes.txt", ".hidden"), unusualToo = true, keep = false), Placed("/x/dir.cbz", BookId(6), packed))
            ),
            77, 9, inPlace = true, skipHidden = true,
            embed = mapOf(
                "/x/dir" to BookMetadata(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.DETECTED, vetted = true), "2.jpg", setOf("1.jpg"), setOf("3.jpg", "5.jpg"), false, "1.jpg"),
                "/y" to BookMetadata()
            ),
            downloads = listOf("two")
        )
        journal.begin().keep(run)
        assertEquals(run, next().single().run)
        assertEquals("nothing embedded is not the same as nothing reviewed", emptyMap<String, BookMetadata>(), run.copy(embed = emptyMap()).let { journal.begin().keep(it); next().last().run.embed })
    }

    @Test
    fun eachRunLeftIsGivenOnceAndNoneOfThisProcess() {
        val first = journal.begin().apply { keep(plain) }
        val second = journal.begin().apply { keep(plain.copy(quality = 80)) }
        assertTrue("under way here", journal.left().isEmpty())
        UpscaleJournal.stopped()
        assertEquals("in the order asked for", listOf(90, 80), journal.left().map { it.run.quality })
        assertTrue("given already", journal.left().isEmpty())
        first.end()
        assertEquals(listOf(80), next().map { it.run.quality })
        second.end()
        assertTrue(next().isEmpty())
        assertEquals(0, dir.list()!!.size)
    }

    @Test
    fun aRunEndedBeforeItIsKeptNeverIs() {
        val job = journal.begin()
        job.end()
        job.keep(plain)
        job.starts()
        job.done("/a.cbz")
        assertTrue(next().isEmpty())
        assertTrue(dir.list().orEmpty().isEmpty())
    }

    @Test
    fun aDamagedRunIsDroppedWithWhatWasHalfWritten() {
        journal.begin().keep(plain)
        val file = dir.listFiles()!!.single()
        val text = file.readText()
        for (damaged in listOf(text.dropLast(20), "", text.replace("\"v\":2", "\"v\":1"), text.replace("\"quality\":90", "\"quality\":\"high\""))) {
            file.writeText(damaged)
            File(file.path + ".tries").writeText("2")
            File(dir, "0-1.json.tmp").writeText("{")
            File(dir, "0-2.json.tries").writeText("1")
            assertTrue(next().isEmpty())
            assertEquals(damaged, 0, dir.list()!!.size)
        }
    }

    @Test
    fun whatIsDoneIsNotDoneAgain() {
        val job = journal.begin().apply { keep(plain) }
        job.placing("/a.cbz", Placed("/a (upscaled).cbz", BookId(9)))
        assertEquals(listOf(Placed("/a (upscaled).cbz", BookId(9)), null), next().single().run.items.map { it.placed })
        job.done("/a.cbz")
        assertEquals(listOf("/b.cbz"), next().single().run.items.map { it.path })
    }

    @Test
    fun onlyStopsWithoutAFinishedPageCount() {
        journal.begin().keep(plain)
        fun left() = next().single()
        assertEquals(0, left().tries)
        left().job.starts()
        assertEquals(1, left().tries)
        left().job.starts()
        assertEquals(2, left().tries)
        // Stopped while it waited, for the device to cool say: not counted.
        left().job.apply {
            starts()
            waits(true)
        }
        assertEquals(2, left().tries)
        left().job.apply {
            starts()
            waits(true)
            waits(false)
        }
        assertEquals(3, left().tries)
        left().job.apply {
            starts()
            pageMade()
            waits(true)
            waits(false)
        }
        assertEquals("a page finished: from none", 0, left().tries)
    }
}
