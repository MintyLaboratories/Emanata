package minty.emanata.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import minty.emanata.net.ChangeRefused
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Books open in the reader keep their files, and a file taking a book's place never holds up who only tells one open. */
class OpenBooksTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dir = File("shelf").absolutePath
    private val book = File(dir, "Book.cbz").path
    private val other = File(dir, "Other.cbz").path

    @Test
    fun anOpenBookIsNotReplacedUntilClosedAsOftenAsOpened() {
        OpenBooks.opened(book)
        OpenBooks.opened(book)
        OpenBooks.closed(book)
        for (tried in listOf({ OpenBooks.unlessOpen(book) { } }, { OpenBooks.unlessOpenIn(dir) { } })) {
            assertEquals(ChangeRefused.Why.IN_READER, assertThrows(ChangeRefused::class.java) { tried() }.why)
        }
        assertEquals(1, OpenBooks.unlessOpen(other) { 1 })
        OpenBooks.closed(book)
        assertEquals(2, OpenBooks.unlessOpenIn(dir) { 2 })
    }

    @Test
    fun aBookOpenedWhileItIsReplacedIsToldAtOnceAndWaitedForApart() {
        for (folder in listOf(false, true)) {
            val placing = CountDownLatch(1)
            val go = CountDownLatch(1)
            val work = thread {
                val block = { placing.countDown(); go.await() }
                if (folder) OpenBooks.unlessOpenIn(dir, block) else OpenBooks.unlessOpen(book, block)
            }
            placing.await()
            // On this thread, the file still being placed.
            OpenBooks.opened(book)
            assertTrue(OpenBooks.isOpen(book))
            runBlocking {
                withTimeout(10_000) { OpenBooks.whenPlaced(File("elsewhere/Book.cbz").absolutePath) }
                val placed = async(Dispatchers.IO) { OpenBooks.whenPlaced(book) }
                yield()
                assertFalse(placed.isCompleted)
                go.countDown()
                withTimeout(10_000) { placed.await() }
            }
            work.join()
            OpenBooks.closed(book)
        }
    }

    @Test
    fun aFolderWithAnOpenBookAnywhereBelowIsNotTakenAway() {
        val above = File("shelf").absoluteFile.parent!!
        OpenBooks.opened(book)
        for (path in listOf(book, dir, above)) {
            assertEquals(ChangeRefused.Why.IN_READER, assertThrows(ChangeRefused::class.java) { OpenBooks.unlessOpenUnder(listOf(other, path)) { } }.why)
        }
        assertEquals(1, OpenBooks.unlessOpenUnder(listOf(other, dir + "2")) { 1 })
        OpenBooks.closed(book)
        assertEquals(2, OpenBooks.unlessOpenUnder(listOf(above)) { 2 })
    }

    @Test
    fun aFileFollowedIsUnsureAfterEachAttemptUntilFoundTheSame() {
        val file = tmp.newFile("Book.cbz").apply { writeText("one") }
        val watch = OpenBooks.watch(file)
        watch.look()
        OpenBooks.unlessOpen(other) { }
        assertFalse(watch.isUnsure)
        OpenBooks.unlessOpenIn(file.parent!!) { assertTrue(OpenBooks.isPlacing(file.path)) }
        assertTrue(watch.isUnsure)
        assertTrue(watch.isSame())
        assertFalse(watch.isUnsure)
        assertThrows(IllegalStateException::class.java) { OpenBooks.unlessOpen(file.path) { file.writeText("other"); error("lost") } }
        assertTrue(watch.isUnsure)
        assertFalse(watch.isSame())
        assertTrue(watch.isUnsure)
        watch.look()
        assertFalse(watch.isUnsure)
        OpenBooks.unlessOpenUnder(listOf(file.path)) { assertTrue(file.delete()) }
        assertFalse(watch.isSame())
        assertTrue(watch.isUnsure)
    }

    @Test
    fun aFailureLetsGoOfTheBook() {
        assertThrows(IllegalStateException::class.java) { OpenBooks.unlessOpen(book) { error("lost") } }
        runBlocking { withTimeout(10_000) { OpenBooks.whenPlaced(book) } }
    }
}
