package minty.emanata.files

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/** Changes the device's storage refuses say when the folder is read-only, as an SD card's before Android 11; renaming by the folder's listing. */
class DeviceSpaceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        DeviceSpace.canWrite = { it.canWrite() }
    }

    /** Every change, each failing for a reason of its own, by the name it is told with. */
    private fun changes(): Map<String, () -> Unit> {
        val dir = tmp.newFolder()
        val full = File(dir, "Full").apply { mkdirs() }
        File(full, "a.cbz").writeText("a")
        val held = File(dir, "Held").apply { mkdirs() }
        val inside = File(held, "b.cbz").apply { writeText("b") }
        val taken = File(dir, "Taken").apply { writeText("t") }
        // A name no file system takes.
        val bad = File(dir, "b".repeat(5000))
        return mapOf(
            full.name to { DeviceSpace.remove(full.path) },
            held.name to { undeletable(inside) { DeviceSpace.delete(held.path) } },
            taken.name to { DeviceSpace.mkdir(taken.path) },
            bad.name to { DeviceSpace.create(bad.path, "b".byteInputStream(), 1, 0) },
            "Book.cbz" to { DeviceSpace.rename(File(dir, "Book.cbz").path, File(dir, "New.cbz").path) }
        )
    }

    /** Runs [block] while [file] cannot be deleted: open, which some systems refuse, in a folder without write access, which others do. */
    private fun undeletable(file: File, block: () -> Unit) = FileInputStream(file).use {
        val dir = file.parentFile!!
        dir.setWritable(false)
        try {
            block()
        } finally {
            dir.setWritable(true)
        }
    }

    @Test
    fun renamingByTheListingTakesANameInAnyCaseForTaken() {
        val dir = tmp.newFolder()
        val book = File(dir, "a.cbz").apply { writeText("a") }
        val other = File(dir, "Other.cbz").apply { writeText("o") }
        assertThrows(FileWork.NameTaken::class.java) { DeviceSpace.renameByListing(book.path, File(dir, "OTHER.cbz").path) }
        assertEquals("a" to "o", book.readText() to other.readText())
        assertTrue(DeviceSpace.renameByListing(book.path, File(dir, "b.cbz").path))
        assertEquals(listOf("Other.cbz", "b.cbz"), dir.list()!!.sorted())
        val gone = assertThrows(FileProblem::class.java) { DeviceSpace.renameByListing(book.path, File(dir, "c.cbz").path) }
        assertEquals(FileProblem.Kind.NOT_RENAMED to "a.cbz", gone.kind to gone.name)
    }

    @Test
    fun aReadOnlyFolderIsNamedAsTheReason() {
        DeviceSpace.canWrite = { false }
        for ((name, change) in changes()) {
            val e = assertThrows(FileProblem::class.java) { change() }
            assertEquals(FileProblem.Kind.READ_ONLY to name, e.kind to e.name)
        }
    }

    @Test
    fun otherFailuresKeepTheirOwnReason() {
        for ((name, change) in changes()) {
            val e = assertThrows(name.take(20), IOException::class.java) { change() }
            assertNotEquals(name.take(20), FileProblem.Kind.READ_ONLY, (e as? FileProblem)?.kind)
            if (e is FileProblem) assertEquals(name, e.name)
        }
    }
}
