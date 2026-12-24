package minty.emanata.catalog

import android.graphics.Bitmap
import android.util.Log
import android.util.LruCache
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetWork
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.net.WebClient
import minty.emanata.reader.Decoders
import minty.emanata.reader.Fit
import minty.emanata.reader.ImageKind
import minty.emanata.reader.Target
import minty.emanata.util.AppDispatchers
import minty.emanata.util.CacheFiles
import minty.emanata.util.Hashes
import java.io.File
import java.util.Collections

/**
 * Covers of what catalog share [shareId] lists, by their addresses: from memory, from a small
 * disk cache under [cacheDir], else asked for, [AT_ONCE] at a time, as covers of share books
 * are ([NetWork.COVER]: not where the network rules or the share's "Load thumbnails" skip
 * them). A cover that fails leaves the catalog as it is; one the server does not have, or that is
 * too large or somewhere not followed, is not asked for again by this object.
 */
class CatalogThumbs(private val cacheDir: File, private val shareId: String) {
    private val gate = Semaphore(AT_ONCE)
    private val memory = object : LruCache<String, Bitmap>(MEMORY_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val none: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** The cover at [address] when it is in memory for a [width] x [height] box. */
    fun shown(address: String, width: Int, height: Int): Bitmap? = memory.get(key(address, width, height))

    /** The cover at [address] filling a [width] x [height] box; null when there is none to show now. */
    suspend fun load(address: String, width: Int, height: Int): Bitmap? {
        shown(address, width, height)?.let { return it }
        if (address in none) return null
        return gate.withPermit {
            withContext(AppDispatchers.io) {
                try {
                    bytesOf(address)?.let { decode(it, width, height) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Never the address: it may hold a key.
                    Log.w(TAG, "No cover: ${e.javaClass.simpleName}")
                    null
                }
            }
        }?.also { memory.put(key(address, width, height), it) }
    }

    private fun key(address: String, width: Int, height: Int) = "$width $height $address"

    private fun decode(bytes: ByteArray, width: Int, height: Int): Bitmap = Decoders.decode(bytes, Target(width, height, Fit.COVER))

    /** The cover's bytes, kept on disk or asked for now; null where it may not be, or there is none. */
    private fun bytesOf(address: String): ByteArray? {
        val file = File(dirIn(cacheDir), CacheFiles.shareTag(Remotes.rootOf(shareId)) + Hashes.sha256Hex(address))
        if (file.isFile) return file.readBytes().also { CacheFiles.touch(file) }
        if (!NetPolicy.may(NetWork.COVER, shareId) || !Remotes.thumbnails(Remotes.rootOf(shareId))) return null
        // Told apart from the catalog failing: many covers are asked for, each on its own. A sign-in
        // turned down is the catalog's all the same: no other cover may try it again.
        val asked = Remotes.catalog(shareId) { fs -> runCatching { fs.catalog.cover(address) }.onFailure { if ((it as? RemoteException)?.lasting == true) throw it } }
        val missing = when (val error = asked.exceptionOrNull()) {
            is RemoteException -> error.reason == RemoteException.Reason.MISSING || error.reason == RemoteException.Reason.DENIED
            else -> error is WebClient.TooLong || error is WebClient.Refused
        }
        val bytes = if (missing) null else asked.getOrThrow()
        if (bytes == null || ImageKind.sniff(bytes) !in KINDS) {
            none += address
            return null
        }
        keep(file, bytes)
        return bytes
    }

    private fun keep(file: File, bytes: ByteArray) {
        runCatching {
            file.parentFile!!.mkdirs()
            val part = File.createTempFile("cover", ".part", file.parentFile)
            part.writeBytes(bytes)
            if (!part.renameTo(file)) part.delete()
            if (++kept % TRIM_EVERY == 0) trim(cacheDir)
        }
    }

    @Volatile
    private var kept = 0

    companion object {
        private const val TAG = "CatalogThumbs"
        const val DIR = "catalog-covers"

        /** Covers asked for at once: one of the requests a catalog takes stays free for its lists. */
        const val AT_ONCE = WebClient.MAX_AT_ONCE - 1

        /** The most bytes one cover may have. */
        const val MAX_BYTES = 2L shl 20
        private const val MEMORY_BYTES = 24 shl 20

        /** What the covers on disk may take; the least recently used go first. */
        @VisibleForTesting
        internal const val MAX_DISK_BYTES = 64L shl 20
        private const val TRIM_EVERY = 50
        private val KINDS = setOf(ImageKind.JPEG, ImageKind.PNG, ImageKind.GIF, ImageKind.WEBP)

        fun dirIn(cacheDir: File) = File(cacheDir, DIR)

        fun trim(cacheDir: File, maxBytes: Long = MAX_DISK_BYTES) = CacheFiles.trim(dirIn(cacheDir), maxBytes)
    }
}
