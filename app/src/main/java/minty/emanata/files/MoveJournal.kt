package minty.emanata.files

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Folders on their way to another path, each kept in [dir] on the device from just before it
 * goes until all that is kept by its path has followed it: the app stopping in between, or a
 * share not telling whether it went, is made good later.
 */
internal class MoveJournal(private val dir: File) {
    /** The folder at [old] goes to [new], over what is there when it [replaces] that. */
    class Entry(val old: String, val new: String, val replaces: Boolean, internal val file: File)

    /** Keeps the move on the device's storage before returning it; [entries] leaves it out until it is [release]d. Null where it cannot be kept, as with no space left. */
    fun add(old: String, new: String, replaces: Boolean): Entry? {
        val file = File(dir, "${System.nanoTime()}$SUFFIX")
        synchronized(working) { working += file.path }
        try {
            dir.mkdirs()
            FileOutputStream(file).use { out ->
                out.write(JSONObject().put(OLD, old).put(NEW, new).put(REPLACES, replaces).toString().toByteArray())
                out.fd.sync()
            }
        } catch (e: IOException) {
            file.delete()
            synchronized(working) { working -= file.path }
            return null
        }
        return Entry(old, new, replaces, file)
    }

    fun remove(entry: Entry) {
        entry.file.delete()
        release(entry)
    }

    /** Leaves [entry] kept, its work over. */
    fun release(entry: Entry) {
        synchronized(working) { working -= entry.file.path }
    }

    /** Whether any is kept: cheap, for every listing. */
    fun any(): Boolean = dir.list()?.any { it.endsWith(SUFFIX) } == true

    /** The moves kept whose work is over, oldest first; one written in part, the app stopping before its move began, is dropped. */
    fun entries(): List<Entry> =
        dir.listFiles { f -> f.name.endsWith(SUFFIX) && synchronized(working) { f.path !in working } }.orEmpty().sortedBy { it.name.removeSuffix(SUFFIX).toLongOrNull() ?: 0L }.mapNotNull { file ->
            val entry = runCatching { JSONObject(file.readText()).let { Entry(it.getString(OLD), it.getString(NEW), it.getBoolean(REPLACES), file) } }.getOrNull()
            if (entry == null) file.delete()
            entry
        }

    companion object {
        private const val SUFFIX = ".json"
        private const val OLD = "old"
        private const val NEW = "new"
        private const val REPLACES = "replaces"

        /** Paths of the entries whose work goes on in this process. */
        private val working = HashSet<String>()

        /** Forgets what is at work, as the app stopping does; for tests. */
        internal fun stopped() = synchronized(working) { working.clear() }
    }
}
