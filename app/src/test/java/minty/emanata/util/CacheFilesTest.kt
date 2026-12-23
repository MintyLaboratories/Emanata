package minty.emanata.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** A store is trimmed least recently used first, sparing what it is told to keep. */
class CacheFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun trimDropsTheOldestUntilUnderTheCapAndSparesKeptFiles() {
        val dir = tmp.newFolder("store")
        (1..5).forEach { i -> File(dir, "f$i").apply { writeBytes(ByteArray(10)); setLastModified(i * 1_000_000L) } }
        CacheFiles.trim(dir, maxBytes = 3 * CacheFiles.BLOCK) { it.name == "f1" }
        assertEquals(listOf("f1", "f4", "f5"), dir.list()!!.sorted())
    }

    @Test
    fun aFileIsThereWholeOrAsItWas() {
        val file = File(tmp.root, "store/a.bin")
        assertFalse("cut short", CacheFiles.write(file) { it.write(ByteArray(5)); false })
        assertThrows(IOException::class.java) { CacheFiles.write(file) { it.write(ByteArray(5)); throw IOException() } }
        assertEquals(emptyList<String>(), file.parentFile!!.list()!!.toList())
        assertTrue(CacheFiles.write(file) { it.write(ByteArray(7)); true })
        assertFalse(CacheFiles.write(file) { it.write(ByteArray(5)); false })
        assertEquals(7, file.length())
        assertTrue(CacheFiles.write(file) { it.write(ByteArray(9)); true })
        assertEquals(9, file.length())
        assertEquals(listOf("a.bin"), file.parentFile!!.list()!!.toList())
    }

    @Test
    fun aStoreNotThereIsLeftBe() {
        CacheFiles.trim(File(tmp.root, "absent"), maxBytes = 0)
    }
}
