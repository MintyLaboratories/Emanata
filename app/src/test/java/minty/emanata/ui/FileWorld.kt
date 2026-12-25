package minty.emanata.ui

import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.files.DeviceSpace
import minty.emanata.files.FileSpace
import minty.emanata.files.FileWork
import minty.emanata.files.Node
import minty.emanata.files.Transfer
import minty.emanata.net.ChangeRefused
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFs
import minty.emanata.net.RemoteInput
import minty.emanata.net.RemoteStat
import minty.emanata.reader.ComicInfo
import minty.emanata.testing.FakeJxl
import minty.emanata.util.NaturalOrder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.TreeMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** A file or folder as found: a file by its bytes ([raw]), its Book ID and what it holds in reading order ([holds]); null for one that is neither whole nor known. */
internal class Thing(val dir: Boolean, val raw: String, val holds: List<String>?, val id: BookId?) {
    override fun toString() = if (dir) "folder" else holds?.joinToString("+", "[", "]") ?: "broken $raw"
}

/** Made-up pages, texts and books, each page and text telling which it is, also once a book is converted. */
internal object MadeUp {
    private const val HEAD = 7
    private val jxl = FakeJxl()

    /** Page [n]: a JPEG as far as its first bytes tell, that the fake transcode shrinks, of a size few others have. */
    fun page(n: Int): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), (n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()) + ByteArray(900 + n * 13 % 511) { (it % 40 + n).toByte() }

    fun text(n: Int): ByteArray = "text $n ".repeat(3 + n % 50).toByteArray()

    /** Litter some system leaves: nothing the user has. */
    fun litter(n: Int) = ByteArray(3 + n % 50) { (it % 3 + 1).toByte() }

    /** What page or text [bytes] is; null for neither, or a cut one. */
    private fun told(bytes: ByteArray): String? {
        val shown = jxl.runCatching { reconstruct(bytes) }.getOrNull() ?: bytes
        if (shown.size > HEAD && shown[0] == 0xFF.toByte() && shown[1] == 0xD8.toByte()) {
            val n = (3 until HEAD).fold(0) { v, i -> v shl 8 or (shown[i].toInt() and 0xFF) }
            return "p$n".takeIf { n >= 0 && shown.contentEquals(page(n)) }
        }
        val n = String(shown.copyOf(minOf(shown.size, 20)), Charsets.ISO_8859_1).split(' ').takeIf { it[0] == "text" }?.getOrNull(1)?.toIntOrNull() ?: return null
        return "t$n".takeIf { shown.contentEquals(text(n)) }
    }

    /** What [bytes] hold, a book's files in reading order; [file] has them too. */
    fun holds(file: File, bytes: ByteArray): List<String>? = when {
        bytes.all { it in 1..3 } || ComicInfo.isComicInfo(file.name) -> emptyList()
        bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() -> runCatching {
            ZipFile(file).use { zip -> all(zip.entries().asSequence().map { it.name to zip.getInputStream(it).readBytes() }.toList()) }
        }.getOrNull()
        bytes.size > TAR_BLOCK && String(bytes, 257, 5) == "ustar" -> runCatching { all(untar(bytes)) }.getOrNull()
        else -> told(bytes)?.let(::listOf)
    }

    private fun all(files: List<Pair<String, ByteArray>>): List<String>? =
        files.filter { !ComicInfo.isComicInfo(it.first) && it.second.isNotEmpty() }.sortedWith(compareBy(NaturalOrder) { it.first }).map { told(it.second) ?: return null }

    fun zip(files: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((path, data) in files) {
                zip.putNextEntry(
                    ZipEntry(path).apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                        time = 1_600_000_000_000L
                    }
                )
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private const val TAR_BLOCK = 512

    fun tar(files: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((path, data) in files) {
            val head = ByteArray(TAR_BLOCK)
            fun put(at: Int, text: String) = text.toByteArray().copyInto(head, at)
            put(0, path)
            put(100, "0000644\u0000" + "0000000\u0000" + "0000000\u0000" + "%011o".format(data.size) + "\u0000" + "%011o".format(1_600_000_000) + "\u0000" + " ".repeat(8) + "0")
            put(257, "ustar\u000000")
            put(148, "%06o".format(head.sumOf { it.toInt() and 0xFF }) + "\u0000 ")
            out.write(head)
            out.write(data.copyOf((data.size + TAR_BLOCK - 1) / TAR_BLOCK * TAR_BLOCK))
        }
        out.write(ByteArray(2 * TAR_BLOCK))
        return out.toByteArray()
    }

    private fun untar(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        var at = 0
        while (bytes[at] != 0.toByte()) {
            val size = String(bytes, at + 124, 11).toInt(8)
            out += String(bytes, at, 100).trimEnd('\u0000') to bytes.copyOfRange(at + TAR_BLOCK, at + TAR_BLOCK + size)
            at += TAR_BLOCK + (size + TAR_BLOCK - 1) / TAR_BLOCK * TAR_BLOCK
        }
        // One cut off lacks its end.
        check(bytes.size == at + 2 * TAR_BLOCK)
        return out
    }
}

/**
 * Places files are kept at: the device, a card in it, and shares, each a local folder. Every call
 * to a share, and every change and look on the device, is [heard] before and after it is made, and
 * may fail there: with a share [lost], or no room left ([full]).
 */
internal class FileWorld(val base: File) {
    /** A place whose top the app knows as [path], kept in [dir]; [id] for a share's, [fixed] for one that takes no changes. */
    class Place(val path: String, val dir: File, val id: String? = null, val fixed: Boolean = false)

    val places = ArrayList<Place>()

    /** Whether storage here takes names that differ in case only for one. */
    val caseless: Boolean = File(base, "case").let { f -> f.mkdirs().let { File(base, "CASE").exists() }.also { f.delete() } }

    /** Hears each step, as "rename a b" ([done] once made) on the share [share] if any; what it throws the step fails with. */
    @Volatile
    var heard: (what: String, done: Boolean, share: String?) -> Unit = { _, _, _ -> }

    val lost: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    @Volatile
    var full = false

    /** An item its share lists without telling what it is, by path. */
    @Volatile
    var untold: String? = null

    /** Told the path of each file of a share once its first part was read; it is then read in two. */
    @Volatile
    var halfRead: ((path: String) -> Unit)? = null

    fun placeOf(path: String): Place? = places.firstOrNull { Transfer.isWithin(path, it.path) }

    fun fileAt(path: String): File = placeOf(path)!!.let { File(it.dir, path.substring(it.path.length).trim('/', File.separatorChar)) }

    private fun pathOf(place: Place, file: File): String {
        val rel = file.relativeTo(place.dir).invariantSeparatorsPath
        return if (rel.isEmpty()) place.path else if (place.id != null) "${place.path}/$rel" else place.path + File.separator + rel.replace('/', File.separatorChar)
    }

    private val known = HashMap<String, Thing>()

    fun <T> byPath(): TreeMap<String, T> = if (caseless) TreeMap(String.CASE_INSENSITIVE_ORDER) else TreeMap()

    private fun thingAt(file: File): Thing {
        val bytes = file.readBytes()
        val raw = rawOf(bytes)
        return known.getOrPut(raw) { Thing(false, raw, MadeUp.holds(file, bytes), BookIds.peek(file)) }
    }

    /** All there is, by path; the places' tops too. */
    fun scan(): TreeMap<String, Thing> {
        val out = byPath<Thing>()
        for (place in places) place.dir.walkTopDown().forEach { out[pathOf(place, it)] = if (it.isDirectory) FOLDER else thingAt(it) }
        return out
    }

    /** The device's storage: moves between its places copy, as between drives. */
    val device: FileSpace = object : FileSpace by DeviceSpace {
        private fun <T> step(what: String, block: () -> T): T {
            heard(what, false, null)
            return block().also { heard(what, true, null) }
        }

        override fun sameAs(other: FileSpace) = other === this

        override fun stat(path: String): Node? = step("stat $path") { DeviceSpace.stat(path) }

        override fun list(path: String): List<Node> = step("list $path") { DeviceSpace.list(path) }

        override fun listWhole(path: String, missing: ((name: String) -> Unit)?): List<Node> = list(path)

        override fun mkdir(path: String) = step("mkdir $path") { if (full) throw IOException(NO_ROOM) else DeviceSpace.mkdir(path) }

        override fun create(path: String, input: InputStream, length: Long, modified: Long) =
            step("create $path") { DeviceSpace.create(path, Through(input, "write $path", null) { IOException(NO_ROOM) }, length, modified) }

        override fun rename(from: String, to: String): Boolean = step("rename $from $to") {
            if (placeOf(from) === placeOf(to)) DeviceSpace.rename(from, to) else if (File(to).exists()) throw FileWork.NameTaken(File(to).name) else false
        }

        override fun renameByListing(from: String, to: String): Boolean = step("rename $from $to") { DeviceSpace.renameByListing(from, to) }

        override fun delete(path: String) = step("delete $path") { DeviceSpace.delete(path) }

        override fun discard(path: String) = delete(path)

        override fun remove(path: String) = step("remove $path") { DeviceSpace.remove(path) }

        override fun removeFile(path: String) = remove(path)

        override fun insisting(): FileSpace = this
    }

    /** [input] as written: each piece is heard as [what], and with no room left only half a page gets through before [failure]. */
    private inner class Through(input: InputStream, private val what: String, private val share: String?, private val failure: () -> IOException) : FilterInputStream(input) {
        private var passed = 0

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            heard(what, false, share)
            if (full && passed >= HALF) throw failure()
            return super.read(b, off, if (full) minOf(len, HALF) else len).also { if (it > 0) passed += it }
        }

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
    }

    /** Share [id] served by [inner], heard and failing as this world has it. */
    inner class Wire(private val id: String, private val inner: RemoteFs) : RemoteFs by inner {
        private fun reach() {
            if (id in lost) throw RemoteException(RemoteException.Reason.UNREACHABLE, "lost")
        }

        private fun <T> step(what: String, block: () -> T): T {
            reach()
            heard(what, false, id)
            reach()
            return block().also {
                heard(what, true, id)
                reach()
            }
        }

        private fun appPath(path: String) = "/net/$id/$path"

        private fun List<RemoteStat>.told(path: String, unread: (name: String) -> Unit = {}): List<RemoteStat> =
            if (untold == null) this else filter { s -> (appPath(if (path.isEmpty()) s.name else "$path/${s.name}") != untold).also { if (!it) unread(s.name) } }

        override fun list(path: String): List<RemoteStat> = step("list $path") { inner.list(path).told(path) }

        override fun list(path: String, unread: (name: String) -> Unit): List<RemoteStat> = step("list $path") { inner.list(path, unread).told(path, unread) }

        override fun stat(path: String): RemoteStat? = step("stat $path") {
            if (appPath(path) == untold) throw RemoteException(RemoteException.Reason.UNREACHABLE, "untold", oneFile = true)
            inner.stat(path)
        }

        override fun isLink(path: String): Boolean = step("stat $path") { inner.isLink(path) }

        override fun space(): Pair<Long, Long>? = step("stat") { inner.space() }

        override fun open(path: String): RemoteInput {
            var opened: RemoteInput? = null
            return try {
                step("open $path") { inner.open(path).also { opened = it }.let { heardAs(it, appPath(path)) } }
            } catch (e: Throwable) {
                opened?.close()
                throw e
            }
        }

        /** [input], open at [path], failing once the share is lost. */
        private fun heardAs(input: RemoteInput, path: String): RemoteInput = object : RemoteInput by input {
            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                reach()
                val told = halfRead?.takeIf { position == 0L && count > HALF } ?: return input.read(position, buffer, offset, count)
                return input.read(position, buffer, offset, HALF).also { told(path) }
            }

            override fun readFully(position: Long, buffer: ByteArray, offset: Int, count: Int, heard: () -> Unit): Int {
                reach()
                if (halfRead == null || position != 0L || count <= HALF) return input.readFully(position, buffer, offset, count, heard)
                val first = read(position, buffer, offset, count)
                return if (first < 0) first else first + maxOf(0, input.readFully(first.toLong(), buffer, offset + first, count - first, heard))
            }
        }

        override fun mkdir(path: String) = step("mkdir $path") { if (full) throw noRoom() else inner.mkdir(path) }

        override fun create(path: String, input: InputStream, length: Long) = step("create $path") { inner.create(path, Through(input, "write $path", id, ::noRoom), length) }

        private fun noRoom() = ChangeRefused(ChangeRefused.Why.FULL)

        override fun setModified(path: String, time: Long) = step("time $path") { inner.setModified(path, time) }

        override fun rename(from: String, to: String) = step("rename $from $to") { inner.rename(from, to) }

        override fun delete(path: String) = step("delete $path") { inner.delete(path) }

        override fun remove(path: String) = step("remove $path") { inner.remove(path) }

        override fun removeFile(path: String) = step("remove $path") { inner.removeFile(path) }

        override fun copy(from: String, to: String, progress: (Long) -> Unit): Boolean = step("copy $from $to") { if (full) throw noRoom() else inner.copy(from, to, progress) }
    }

    /** What is in [dirs] now, to have it back as it was then. */
    class Kept(private val dirs: List<File>) {
        private class Was(val bytes: ByteArray?, val time: Long)

        private val all = dirs.associateWith { dir -> dir.walkTopDown().filter { it.exists() }.associate { it to Was(if (it.isDirectory) null else it.readBytes(), it.lastModified()) } }

        fun restore() {
            for (dir in dirs) {
                val was = all.getValue(dir)
                dir.walkBottomUp().forEach { f -> if (f !in was || was.getValue(f).bytes != null) check(f.delete() || !f.exists()) { "Still in use: $f" } }
                for ((f, w) in was) if (w.bytes == null) f.mkdirs() else f.writeBytes(w.bytes)
                for ((f, w) in was.entries.sortedByDescending { it.key.path.length }) f.setLastModified(w.time)
            }
        }
    }

    companion object {
        val FOLDER = Thing(true, "folder", emptyList(), null)
        private const val NO_ROOM = "No space left on device"
        private const val HALF = 400

        /** False when step [what] only looks. */
        fun changes(what: String) = what.substringBefore(' ') !in setOf("stat", "list", "open", "write")

        /** True for the name of a file the app only makes for a while. */
        fun isSide(name: String, remote: Boolean) = Transfer.isSideName(name) || name.startsWith('.') && name.endsWith(".part") || remote && name.startsWith("~")

        /** What tells files of other bytes apart. */
        fun rawOf(bytes: ByteArray): String = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
