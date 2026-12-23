package minty.emanata.files

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Changes the device's storage refuses say when the folder is read-only, as an SD card's before Android 11. */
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
        val taken = File(dir, "Taken").apply { writeText("t") }
        // A name no file system takes.
        val bad = File(dir, "b".repeat(5000))
        return mapOf(
            full.name to { DeviceSpace.remove(full.path) },
            taken.name to { DeviceSpace.mkdir(taken.path) },
            bad.name to { DeviceSpace.create(bad.path, "b".byteInputStream(), 1, 0) },
            "Book.cbz" to { DeviceSpace.rename(File(dir, "Book.cbz").path, File(dir, "New.cbz").path) }
        )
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
            assertFalse(name.take(20), e is FileProblem)
        }
    }
}
