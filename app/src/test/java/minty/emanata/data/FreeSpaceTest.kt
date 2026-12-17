package minty.emanata.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID

class FreeSpaceTest {
    private val dir = File("volume/folder")
    private val volume = UUID(1, 2)

    /** A volume whose cached files can free [cached] bytes beyond [free]; records what was asked. */
    private inner class Fake(var free: Long, val cached: Long, val known: Boolean = true, val refuses: Boolean = false) : FreeSpace.Volumes {
        val allocated = mutableListOf<Long>()

        override fun of(dir: File): UUID = if (known) volume else throw IOException("No volume")
        override fun allocatable(volume: UUID): Long = free + cached
        override fun allocate(volume: UUID, bytes: Long) {
            if (refuses) throw IOException("Refused")
            allocated += bytes
            free = maxOf(free, bytes)
        }
    }

    private fun space(fake: Fake) = FreeSpace(fake) { fake.free }

    @Test
    fun whatIsFreeNowFitsWithoutDeletingCaches() {
        val fake = Fake(free = 100, cached = 1000)
        assertTrue(space(fake).claim(dir, 100))
        assertEquals(emptyList<Long>(), fake.allocated)
    }

    @Test
    fun shortOfFreeSpaceCachesAreDeletedForTheRoom() {
        val fake = Fake(free = 100, cached = 1000)
        assertTrue(space(fake).claim(dir, 600))
        assertEquals(listOf(600L), fake.allocated)
        assertEquals(600L, fake.free)
    }

    @Test
    fun moreThanCachesCanFreeIsRefusedWithoutDeletingAny() {
        val fake = Fake(free = 100, cached = 1000)
        assertFalse(space(fake).claim(dir, 1101))
        assertEquals(emptyList<Long>(), fake.allocated)
    }

    @Test
    fun aVolumeStorageManagerCannotSizeOrFreeHasOnlyWhatIsFree() {
        assertFalse(space(Fake(free = 100, cached = 1000, known = false)).claim(dir, 101))
        assertFalse(space(Fake(free = 100, cached = 1000, refuses = true)).claim(dir, 101))
        assertTrue(space(Fake(free = 100, cached = 1000, known = false)).claim(dir, 100))
        assertEquals(100L, space(Fake(free = 100, cached = 1000, known = false)).bytes(dir))
    }

    @Test
    fun bytesCountWhatDeletingCachesWouldFree() {
        assertEquals(1100L, space(Fake(free = 100, cached = 1000)).bytes(dir))
        // StorageManager keeps a reserve: free now counts when it says less.
        assertEquals(100L, space(Fake(free = 100, cached = -50)).bytes(dir))
    }

    @Test
    fun withoutStorageManagerOnlyWhatIsFreeNowCounts() {
        val plain = FreeSpace(null) { 100L }
        assertTrue(plain.claim(dir, 100))
        assertFalse(plain.claim(dir, 101))
        assertEquals(100L, plain.bytes(dir))
    }
}
