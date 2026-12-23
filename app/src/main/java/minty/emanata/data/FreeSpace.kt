package minty.emanata.data

import android.annotation.SuppressLint
import android.content.Context
import android.os.storage.StorageManager
import java.io.File
import java.util.UUID

/**
 * Room for new files on a volume, as Android's storage guide asks: what is free now, else what
 * [StorageManager] can free by deleting other apps' cached files ([StorageManager.getAllocatableBytes]),
 * which [claim] then has it free ([StorageManager.allocateBytes]). A folder on a volume
 * StorageManager cannot size (a share, a drive it does not know) has only what is free now.
 */
class FreeSpace internal constructor(
    private val volumes: Volumes?,
    private val freeNow: (File) -> Long = ::now
) {
    /** What [claim] asks of StorageManager; tests stand in their own. */
    interface Volumes {
        /** The volume [dir] is on; throws when StorageManager knows none. */
        fun of(dir: File): UUID

        /** The bytes this app may take on [volume], cached files deleted. */
        fun allocatable(volume: UUID): Long

        /** Deletes cached files until [bytes] are free to this app on [volume]; throws when it cannot. */
        fun allocate(volume: UUID, bytes: Long)
    }

    /**
     * True when [bytes] more fit where [dir] is: free now, or once StorageManager has deleted cached
     * files, which it then does. Blocking: deleting caches can take a while.
     */
    fun claim(dir: File, bytes: Long): Boolean {
        if (freeNow(dir) >= bytes) return true
        val volumes = volumes ?: return false
        return try {
            val volume = volumes.of(dir)
            if (volumes.allocatable(volume) < bytes) return false
            volumes.allocate(volume, bytes)
            true
        } catch (e: Exception) {
            // A volume StorageManager cannot size or free (IOException, or a refusal) has no more room.
            false
        }
    }

    /** The bytes free where [dir] is now, no cached file deleted. */
    fun free(dir: File): Long = freeNow(dir)

    /** The bytes that fit where [dir] is, counting cached files StorageManager would delete. */
    fun bytes(dir: File): Long {
        val free = freeNow(dir)
        val more = volumes?.let { v -> runCatching { v.allocatable(v.of(dir)) }.getOrNull() } ?: 0L
        return maxOf(free, more)
    }

    private class Platform(private val storage: StorageManager) : Volumes {
        override fun of(dir: File): UUID = storage.getUuidForPath(dir)
        override fun allocatable(volume: UUID): Long = storage.getAllocatableBytes(volume)
        override fun allocate(volume: UUID, bytes: Long) = storage.allocateBytes(volume, bytes)
    }

    companion object {
        /** Free space now only: for JVM tests and folders off the device. */
        val plain = FreeSpace(null)

        fun of(context: Context): FreeSpace =
            FreeSpace(context.getSystemService(StorageManager::class.java)?.let { Platform(it) })

        /**
         * The bytes free where [dir] is now, no cached file deleted (0 when it cannot be asked):
         * for caches, which never push out other apps' caches, for telling whether a write failed
         * for want of space, and for showing a volume's free space.
         */
        @SuppressLint("UsableSpace") // Free space as it is, on purpose; see above.
        fun now(dir: File): Long = runCatching { dir.usableSpace }.getOrDefault(0L)
    }
}
