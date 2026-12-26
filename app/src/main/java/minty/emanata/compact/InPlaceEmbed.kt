package minty.emanata.compact

import minty.emanata.data.BookId
import minty.emanata.data.BookIdBytes
import minty.emanata.data.BookIds
import minty.emanata.data.Xxh3
import minty.emanata.files.FileProblem
import minty.emanata.meta.ComicBookInfo
import minty.emanata.meta.ComicInfoSplice
import minty.emanata.meta.ComicInfoWriter
import minty.emanata.meta.EmbedBuilder
import minty.emanata.meta.EmbeddedSeed
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.Collections
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * "Embed metadata" in place for a ZIP book on the device. Its pages stay where they are, byte
 * for byte: only the tail is written anew, from the old central directory (or from the old
 * root ComicInfo.xml when it is the last entry before it): the new ComicInfo.xml, the old
 * directory's records as they were with the new one last, the end records (ZIP64 when needed
 * or there before) and the comment, its mark updated ([OutputMarks.Operation.EMBED]). Data
 * before the archive (a self-extractor) keeps every offset as it was. A root ComicInfo.xml
 * earlier in the file keeps its bytes but leaves the directory, its local header renamed
 * (`ComicInfo.old`), so streaming readers find one ComicInfo.xml. Refused for encrypted
 * entries and archives over several disks. Without a root one the new ComicInfo.xml starts from
 * the one nearest the top in a folder, as the reader reads ([ComicInfo.entriesOf]), which stays
 * as it is.
 *
 * Before the book is written, the bytes about to be overwritten and its length are kept in
 * [journals] and synced; the book is opened `"rw"`, which never truncates. A write that fails
 * is undone at once; one the app stopped midway is undone when it next starts ([recover]). Another
 * file put there meanwhile is left alone.
 */
class InPlaceEmbed(
    private val journals: File,
    private val hash: () -> Xxh3 = { BookIds.xxh3 },
    /** Hears each step of writing a book; tests throw from it as if the app stopped there. */
    private val step: (Step) -> Unit = {}
) {
    /** The steps of [write], each heard once done; [DONE] once nothing is kept to undo it. */
    enum class Step { SAVED, RENAMED, PART_WRITTEN, WRITTEN, CUT, SYNCED, CHECKED, DONE }

    /** Why a book is not embedded in place. */
    enum class Why {
        /** No ZIP end record, or a central directory that cannot be read: another format (Repack as CBZ takes it) or a damaged file. */
        NOT_ZIP,

        /** An entry is encrypted. */
        ENCRYPTED,

        /** The archive spans several disks. */
        SPANNED,

        /** Its ComicInfo.xml cannot be read (or is longer than the reader reads): kept as it is. */
        INFO_KEPT
    }

    /** What [plan] throws for the book named [book], left as it is. */
    class Refused(val why: Why, val book: String) : IOException("$book: $why")

    /** A local header's name, from its first byte [at]: [old] as found, [new] what replaces it. */
    internal class Rename(val at: Long, val old: ByteArray, val new: ByteArray)

    /**
     * The rewrite of [book] worked out, nothing written yet: [tail] from [from], [renames]
     * before it; [pages] its page names in book order. The book was [length] bytes, modified at [modified].
     */
    class Plan internal constructor(
        val book: File,
        internal val length: Long,
        internal val modified: Long,
        internal val from: Long,
        internal val tail: ByteArray,
        internal val renames: List<Rename>,
        val pages: List<String>
    ) {
        /** The book's length once written. */
        val newLength: Long get() = from + tail.size
    }

    /** Throws [Refused] for a [book] whose archive cannot be written in place, told before a reader opens it, which may fail on such a one in its own way. Blocking. */
    fun check(book: File) {
        RandomAccessFile(book, "r").use { layout(it, book.name) }
    }

    /**
     * Works out [book]'s rewrite, read through [reader] (its pages' names, sizes, CRCs and
     * headers): its root ComicInfo.xml (first in directory order), else the nearest in a folder, else a new one,
     * spliced in line with the pages ([ComicInfoSplice]) with ComicBookInfo from the comment
     * and what [embedding] gives. Throws [Refused] for a book left as it is. Blocking.
     */
    fun plan(book: File, reader: ArchiveReader, embedding: Compactor.Embedding): Plan {
        val length = book.length()
        val modified = book.lastModified()
        RandomAccessFile(book, "r").use { raf ->
            val layout = layout(raf, book.name)
            val infos = layout.records.filter { it.rootInfo }
            val source = infos.firstOrNull()?.let { info(raf, layout, it, book.name) } ?: inner(reader, book.name)
            val entries = reader.entries
            val others = entries.filter { !isRootInfo(it.path) }
            val pages = Compactor.pagesOf(entries.map { it.path to it.size }).map { entries[it] }
            val outPages = pages.mapIndexed { k, e ->
                val size = runCatching { PageProbe.shownSize(reader.read(e) { head(it) }) }.getOrNull()
                ComicInfoWriter.OutputPage(
                    e.path, e.size, size?.get(0) ?: -1, size?.get(1) ?: -1, wide = size?.let { it[0] > it[1] },
                    source = e.path, sourceIndex = k, same = true
                )
            }
            val found = ComicBookInfo.find(layout.comment)
            val names = pages.map { it.path }
            val said = source?.let { EmbeddedSeed.of(ComicInfo.parse(it), names, entries, hash()) }
            val seams = embedding.seams(names) + said?.seamsOf(names).orEmpty()
            val embed = EmbedBuilder.of(embedding.metadata(Compactor.Embedding.Source(names, said)), outPages, others, hash(), embedding.tool, embedding.written, seams)
            val xml = ComicInfoSplice.splice(source ?: ComicInfoSplice.EMPTY, outPages, found?.fields.orEmpty(), embed)
                ?: throw Refused(Why.INFO_KEPT, book.name)
            // From the old ComicInfo.xml when nothing follows it but the directory; else from the directory.
            val last = infos.lastOrNull()?.takeIf { info -> layout.records.all { it === info || layout.at(it) < layout.at(info) } }
            val from = last?.let { layout.at(it) } ?: layout.directoryAt
            val renames = infos.filter { it !== last }.mapNotNull { rename(raf, layout.at(it)) }
            val kept = layout.records.filter { !it.rootInfo }
            val time = dosTime(modified)
            val crc = CRC32().apply { update(xml) }.value
            val local = localHeader(crc, xml.size.toLong(), time) + xml
            val infoOffset = from - layout.bias
            val directory = ByteArrayOutputStream().apply {
                for (r in kept) write(r.bytes)
                write(centralRecord(crc, xml.size.toLong(), time, infoOffset))
            }.toByteArray()
            val directoryAt = from + local.size
            val ends = ends(layout, kept.size + 1L, directory, directoryAt, found?.without ?: layout.comment)
            return Plan(book, length, modified, from, local + directory + ends, renames, pages.map { it.path })
        }
    }

    /** The Book ID [plan]'s book will have once written, worked out from what is there now and what will be. Blocking. */
    fun newId(plan: Plan): BookId = RandomAccessFile(plan.book, "r").use { raf ->
        val layout = BookIdBytes.of(plan.newLength) { position, into, offset, length ->
            for (k in 0 until length) {
                val at = position + k
                into[offset + k] = if (at >= plan.from) plan.tail[(at - plan.from).toInt()] else 0
            }
            val before = (minOf(position + length, plan.from) - position).toInt()
            if (before > 0) {
                raf.seek(position)
                raf.readFully(into, offset, before)
            }
            for (r in plan.renames) for (k in r.new.indices) {
                val at = r.at + k - position
                if (at in 0 until before) into[offset + at.toInt()] = r.new[k]
            }
        }
        BookIdBytes.idOf(layout, hash())
    }

    /**
     * Writes [plan] into its book, unless the book changed since: what it overwrites kept
     * first, then the renames, the tail, the length, a sync and a check read back; any
     * failure puts the book back as it was, unless another file is there now, before it is thrown (else [recover] does, at the
     * next start). Moves the book's time on by [TIME_STEP_MS]: written again, a book may come out
     * at a size it had before, and size and time are what tells it changed. Blocking.
     */
    fun write(plan: Plan) {
        val book = plan.book
        checkSame(plan)
        // A write stopped earlier is undone first ([recover]): another on top would be undone with it.
        if (waiting(journals, book)) throw FileProblem(FileProblem.Kind.UNRESTORED, book.name)
        val saved = RandomAccessFile(book, "r").use { raf ->
            Saved(book.absolutePath, plan.modified, plan.length, plan.from, guard(raf, plan.from, emptyList()), regions(raf, plan), plan.renames.map { it.new } + plan.tail)
        }
        journals.mkdirs()
        val journal = File(journals, "${System.nanoTime()}$SUFFIX")
        ACTIVE += journal.absolutePath
        try {
            try {
                keep(journal, saved)
            } catch (e: Exception) {
                journal.delete()
                throw e
            }
            // Set once the book is open for writing: until then there is nothing to put back.
            var touched = false
            try {
                step(Step.SAVED)
                // Keeping it took a sync: the book may have been written over meanwhile.
                checkSame(plan)
                RandomAccessFile(book, "rw").use { raf ->
                    touched = true
                    for (r in plan.renames) {
                        raf.seek(r.at)
                        raf.write(r.new)
                        step(Step.RENAMED)
                    }
                    val half = plan.tail.size / 2
                    raf.seek(plan.from)
                    raf.write(plan.tail, 0, half)
                    step(Step.PART_WRITTEN)
                    raf.write(plan.tail, half, plan.tail.size - half)
                    step(Step.WRITTEN)
                    if (raf.length() > plan.newLength) raf.setLength(plan.newLength)
                    step(Step.CUT)
                    raf.fd.sync()
                    step(Step.SYNCED)
                }
                check(plan)
                step(Step.CHECKED)
                if (plan.modified > 0) book.setLastModified(plan.modified + TIME_STEP_MS)
            } catch (e: Exception) {
                if (touched) {
                    try {
                        if (isStill(book, saved)) restore(book, saved)
                    } catch (r: Exception) {
                        // The journal stays: the next start tries again.
                        e.addSuppressed(r)
                        throw e
                    }
                }
                journal.delete()
                throw e
            }
            // Done: nothing to undo any more.
            journal.delete()
            step(Step.DONE)
        } finally {
            ACTIVE -= journal.absolutePath
        }
    }

    /** Throws unless [plan]'s book is still as it was planned for. */
    private fun checkSame(plan: Plan) {
        if (plan.book.length() != plan.length || plan.book.lastModified() != plan.modified) throw FileProblem(FileProblem.Kind.ALTERED, plan.book.name)
    }

    /** Throws unless [plan]'s book now holds its tail and renames, ending where it says, and reads as a ZIP. */
    private fun check(plan: Plan) {
        RandomAccessFile(plan.book, "r").use { raf ->
            if (raf.length() != plan.newLength) throw IOException("${plan.book.name} is not as written")
            val back = ByteArray(plan.tail.size)
            raf.seek(plan.from)
            raf.readFully(back)
            if (!back.contentEquals(plan.tail)) throw IOException("${plan.book.name} is not as written")
            for (r in plan.renames) {
                val name = ByteArray(r.new.size)
                raf.seek(r.at)
                raf.readFully(name)
                if (!name.contentEquals(r.new)) throw IOException("${plan.book.name} is not as written")
            }
            layout(raf, plan.book.name)
        }
    }

    /** The bytes [plan] overwrites, as they are: its renamed names, then from its tail's start to the end. */
    private fun regions(raf: RandomAccessFile, plan: Plan): List<Pair<Long, ByteArray>> =
        plan.renames.map { it.at to it.old } + (plan.from to read(raf, plan.from, (plan.length - plan.from).toInt()))

    // ------------------------------------------------------------------ the archive as found

    /** A central directory record as stored ([bytes]); [offset] of its local header as recorded; [rootInfo] for a root ComicInfo.xml. */
    private class Record(val bytes: ByteArray, val method: Int, val compressedSize: Long, val size: Long, val offset: Long, val rootInfo: Boolean)

    /**
     * A ZIP as found: its [records], its directory at [directoryAt] (where it is, not where its
     * end record says), [bias] bytes of data before the archive, whether it ends in ZIP64
     * records, and its [comment].
     */
    private class Layout(val records: List<Record>, val directoryAt: Long, val bias: Long, val zip64: Boolean, val comment: ByteArray) {
        /** Where [r]'s local header is in the file. */
        fun at(r: Record): Long = r.offset + bias
    }

    private fun layout(raf: RandomAccessFile, name: String): Layout {
        val size = raf.length()
        if (size < EOCD_BYTES) throw Refused(Why.NOT_ZIP, name)
        val take = minOf(size, (EOCD_BYTES + OutputMarks.MAX_COMMENT).toLong()).toInt()
        val buf = ByteBuffer.wrap(read(raf, size - take, take)).order(ByteOrder.LITTLE_ENDIAN)
        // The record whose comment runs to the file's end, searched from the end back.
        var at = take - EOCD_BYTES
        while (at >= 0 && !(buf.getInt(at) == EOCD_SIG && at + EOCD_BYTES + u16(buf, at + 20) == take)) at--
        if (at < 0) throw Refused(Why.NOT_ZIP, name)
        val end = size - take + at
        val comment = ByteArray(take - at - EOCD_BYTES).also { buf.position(at + EOCD_BYTES); buf.get(it) }
        var disk = u16(buf, at + 4).toLong()
        var dirDisk = u16(buf, at + 6).toLong()
        var count = u16(buf, at + 10).toLong()
        var dirSize = u32(buf, at + 12)
        var dirOffset = u32(buf, at + 16)
        var directoryEnd = end
        val record = zip64Record(raf, end)
        if (record != null) {
            val r = ByteBuffer.wrap(read(raf, record, ZIP64_EOCD_BYTES)).order(ByteOrder.LITTLE_ENDIAN)
            disk = r.getInt(16).toLong() and 0xFFFFFFFFL
            dirDisk = r.getInt(20).toLong() and 0xFFFFFFFFL
            count = r.getLong(32)
            dirSize = r.getLong(40)
            dirOffset = r.getLong(48)
            directoryEnd = record
        } else if (count == 0xFFFFL || dirSize == MAX32 || dirOffset == MAX32) {
            throw Refused(Why.NOT_ZIP, name)
        }
        if (disk != 0L || dirDisk != 0L) throw Refused(Why.SPANNED, name)
        val directoryAt = directoryEnd - dirSize
        val bias = directoryAt - dirOffset
        if (dirSize < 0 || dirSize > MAX_DIRECTORY_BYTES || directoryAt < 0 || bias < 0) throw Refused(Why.NOT_ZIP, name)
        val dir = ByteBuffer.wrap(read(raf, directoryAt, dirSize.toInt())).order(ByteOrder.LITTLE_ENDIAN)
        val records = ArrayList<Record>()
        var p = 0
        while (p < dir.limit()) {
            if (p + CENTRAL_BYTES > dir.limit() || dir.getInt(p) != CENTRAL_SIG) throw Refused(Why.NOT_ZIP, name)
            val flags = u16(dir, p + 8)
            val method = u16(dir, p + 10)
            var compressed = u32(dir, p + 20)
            var plain = u32(dir, p + 24)
            val nameLength = u16(dir, p + 28)
            val extraLength = u16(dir, p + 30)
            val total = CENTRAL_BYTES + nameLength + extraLength + u16(dir, p + 32)
            if (p + total > dir.limit()) throw Refused(Why.NOT_ZIP, name)
            val startDisk = u16(dir, p + 34)
            var offset = u32(dir, p + 42)
            if (plain == MAX32 || compressed == MAX32 || offset == MAX32) {
                val values = zip64Extra(dir, p + CENTRAL_BYTES + nameLength, p + CENTRAL_BYTES + nameLength + extraLength) ?: throw Refused(Why.NOT_ZIP, name)
                var k = 0
                if (plain == MAX32) plain = values.getOrNull(k++) ?: throw Refused(Why.NOT_ZIP, name)
                if (compressed == MAX32) compressed = values.getOrNull(k++) ?: throw Refused(Why.NOT_ZIP, name)
                if (offset == MAX32) offset = values.getOrNull(k) ?: throw Refused(Why.NOT_ZIP, name)
            }
            if (startDisk != 0 && startDisk != 0xFFFF) throw Refused(Why.SPANNED, name)
            if (flags and (ENCRYPTED_FLAG or STRONG_FLAG) != 0 || method == AES_METHOD) throw Refused(Why.ENCRYPTED, name)
            val entryName = String(ByteArray(nameLength).also { dir.position(p + CENTRAL_BYTES); dir.get(it) }, Charsets.ISO_8859_1)
            val bytes = ByteArray(total).also { dir.position(p); dir.get(it) }
            records += Record(bytes, method, compressed, plain, offset, isRootInfo(entryName))
            p += total
        }
        if (records.size.toLong() != count) throw Refused(Why.NOT_ZIP, name)
        return Layout(records, directoryAt, bias, record != null, comment)
    }

    /** Where the ZIP64 end record before the end record at [end] starts; null when there is none. */
    private fun zip64Record(raf: RandomAccessFile, end: Long): Long? {
        val locatorAt = end - ZIP64_LOCATOR_BYTES
        if (locatorAt < 0) return null
        val locator = ByteBuffer.wrap(read(raf, locatorAt, ZIP64_LOCATOR_BYTES)).order(ByteOrder.LITTLE_ENDIAN)
        if (locator.getInt(0) != ZIP64_LOCATOR_SIG) return null
        // As recorded, or right before the locator when data precedes the archive.
        for (at in listOf(locator.getLong(8), locatorAt - ZIP64_EOCD_BYTES).distinct()) {
            if (at < 0 || at > locatorAt - ZIP64_EOCD_BYTES) continue
            if (ByteBuffer.wrap(read(raf, at, 4)).order(ByteOrder.LITTLE_ENDIAN).getInt(0) == ZIP64_EOCD_SIG) return at
        }
        return null
    }

    /** The 64-bit values of the ZIP64 extra field among [dir]'s bytes [from] to [until]; null when there is none. */
    private fun zip64Extra(dir: ByteBuffer, from: Int, until: Int): List<Long>? {
        var at = from
        while (at + 4 <= until) {
            val id = u16(dir, at)
            val size = u16(dir, at + 2)
            if (at + 4 + size > until) return null
            if (id == ZIP64_EXTRA_ID) return List(size / 8) { dir.getLong(at + 4 + it * 8) }
            at += 4 + size
        }
        return null
    }

    /** The bytes of root ComicInfo.xml [r], stored or deflated; throws [Refused] when they cannot be read or are too long. */
    private fun info(raf: RandomAccessFile, layout: Layout, r: Record, name: String): ByteArray {
        if (r.size > ComicInfo.MAX_BYTES || r.compressedSize > ComicInfo.MAX_BYTES * 4L) throw Refused(Why.INFO_KEPT, name)
        val header = ByteBuffer.wrap(read(raf, layout.at(r), LOCAL_BYTES)).order(ByteOrder.LITTLE_ENDIAN)
        if (header.getInt(0) != LOCAL_SIG) throw Refused(Why.INFO_KEPT, name)
        val data = read(raf, layout.at(r) + LOCAL_BYTES + u16(header, 26) + u16(header, 28), r.compressedSize.toInt())
        val bytes = when (r.method) {
            0 -> data
            8 -> try {
                val inflater = Inflater(true)
                try {
                    inflater.setInput(data)
                    val out = ByteArray(r.size.toInt())
                    var n = 0
                    while (n < out.size && !inflater.finished()) {
                        val k = inflater.inflate(out, n, out.size - n)
                        if (k == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                        n += k
                    }
                    if (n != out.size) throw Refused(Why.INFO_KEPT, name)
                    out
                } finally {
                    inflater.end()
                }
            } catch (e: java.util.zip.DataFormatException) {
                throw Refused(Why.INFO_KEPT, name)
            }
            else -> throw Refused(Why.INFO_KEPT, name)
        }
        val crc = ByteBuffer.wrap(r.bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(16).toLong() and 0xFFFFFFFFL
        if (CRC32().apply { update(bytes) }.value != crc) throw Refused(Why.INFO_KEPT, name)
        return bytes
    }

    /** The ComicInfo.xml [reader] finds nearest the top, for a book without a root one; null when it has none, [Refused] when it cannot be read or is too long. */
    private fun inner(reader: ArchiveReader, name: String): ByteArray? {
        val entry = ComicInfo.entriesOf(reader, ownOnly = true).firstOrNull() ?: return null
        if (entry.size > ComicInfo.MAX_BYTES) throw Refused(Why.INFO_KEPT, name)
        val bytes = try {
            reader.read(entry) { it.readBytes() }
        } catch (e: IOException) {
            throw Refused(Why.INFO_KEPT, name)
        }
        val whole = (entry.size < 0 || bytes.size.toLong() == entry.size) && (entry.crc < 0 || CRC32().apply { update(bytes) }.value == entry.crc)
        if (!whole) throw Refused(Why.INFO_KEPT, name)
        return bytes
    }

    /** The rename of the root ComicInfo.xml whose local header is [at]; null when its local name is no such file. */
    private fun rename(raf: RandomAccessFile, at: Long): Rename? {
        val header = ByteBuffer.wrap(read(raf, at, LOCAL_BYTES)).order(ByteOrder.LITTLE_ENDIAN)
        if (header.getInt(0) != LOCAL_SIG) return null
        val old = read(raf, at + LOCAL_BYTES, u16(header, 26))
        val name = String(old, Charsets.ISO_8859_1)
        if (!isRootInfo(name)) return null
        val new = (name.dropLast(OLD_EXTENSION.length) + OLD_EXTENSION).toByteArray(Charsets.ISO_8859_1)
        return Rename(at + LOCAL_BYTES, old, new)
    }

    // ------------------------------------------------------------------ the new tail

    /** The local header of the new ComicInfo.xml: stored, [size] bytes of [crc], dated [time]. */
    private fun localHeader(crc: Long, size: Long, time: Int): ByteArray {
        val name = ComicInfo.FILE_NAME.toByteArray(Charsets.US_ASCII)
        return ByteBuffer.allocate(LOCAL_BYTES + name.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(LOCAL_SIG).putShort(VERSION_STORED.toShort()).putShort(0).putShort(0).putInt(time)
            .putInt(crc.toInt()).putInt(size.toInt()).putInt(size.toInt())
            .putShort(name.size.toShort()).putShort(0).put(name).array()
    }

    /** The central directory record of the new ComicInfo.xml, its local header at [offset] as recorded (ZIP64 past 4 GB). */
    private fun centralRecord(crc: Long, size: Long, time: Int, offset: Long): ByteArray {
        val name = ComicInfo.FILE_NAME.toByteArray(Charsets.US_ASCII)
        val wide = offset >= MAX32
        val extra = if (wide) 12 else 0
        val b = ByteBuffer.allocate(CENTRAL_BYTES + name.size + extra).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(CENTRAL_SIG).putShort(VERSION_ZIP64.toShort()).putShort((if (wide) VERSION_ZIP64 else VERSION_STORED).toShort())
            .putShort(0).putShort(0).putInt(time).putInt(crc.toInt()).putInt(size.toInt()).putInt(size.toInt())
            .putShort(name.size.toShort()).putShort(extra.toShort()).putShort(0).putShort(0).putShort(0).putInt(0)
            .putInt(if (wide) MAX32.toInt() else offset.toInt()).put(name)
        if (wide) b.putShort(ZIP64_EXTRA_ID.toShort()).putShort(8).putLong(offset)
        return b.array()
    }

    /**
     * The end records for [count] entries whose [directory] starts at [directoryAt] in the
     * file: ZIP64 ones when needed or the book had them, then the end record with the
     * comment of [kept] (the book's, ComicBookInfo moved out), marked [OutputMarks.Operation.EMBED].
     */
    private fun ends(layout: Layout, count: Long, directory: ByteArray, directoryAt: Long, kept: ByteArray): ByteArray {
        val h = hash()
        val old = ByteArrayOutputStream().apply { for (r in layout.records) write(r.bytes) }.toByteArray()
        val source = h.hash(old, old.size)
        val comment = OutputMarks.comment(kept, listOf(OutputMarks.Operation.EMBED.entry), h.hash(directory, directory.size), source)
        val offset = directoryAt - layout.bias
        val size = directory.size.toLong()
        val wide = layout.zip64 || count >= 0xFFFF || size >= MAX32 || offset >= MAX32
        val out = ByteBuffer.allocate((if (wide) ZIP64_EOCD_BYTES + ZIP64_LOCATOR_BYTES else 0) + EOCD_BYTES + comment.size).order(ByteOrder.LITTLE_ENDIAN)
        if (wide) {
            out.putInt(ZIP64_EOCD_SIG).putLong((ZIP64_EOCD_BYTES - 12).toLong()).putShort(VERSION_ZIP64.toShort()).putShort(VERSION_ZIP64.toShort())
                .putInt(0).putInt(0).putLong(count).putLong(count).putLong(size).putLong(offset)
            out.putInt(ZIP64_LOCATOR_SIG).putInt(0).putLong(offset + size).putInt(1)
        }
        out.putInt(EOCD_SIG).putShort(0).putShort(0)
            .putShort(minOf(count, 0xFFFF).toShort()).putShort(minOf(count, 0xFFFF).toShort())
            .putInt(minOf(size, MAX32).toInt()).putInt(minOf(offset, MAX32).toInt())
            .putShort(comment.size.toShort()).put(comment)
        return out.array()
    }

    // ------------------------------------------------------------------ what is kept to undo a write

    /**
     * What undoes a write to the book at [path]: its [regions] (position, bytes) as they were,
     * its [length] and time ([modified]); [guard] the CRC-32 of the [GUARD_BYTES] before [from]
     * as they were, telling the same book from one put there since. [written] is what goes there instead of each region.
     */
    private class Saved(
        val path: String, val modified: Long, val length: Long, val from: Long, val guard: Long, val regions: List<Pair<Long, ByteArray>>, val written: List<ByteArray>
    )

    /** Writes [saved] to [file] with its CRC-32 at the end, synced. */
    private fun keep(file: File, saved: Saved) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(JOURNAL_MAGIC)
            out.writeUTF(saved.path)
            out.writeLong(saved.modified)
            out.writeLong(saved.length)
            out.writeLong(saved.from)
            out.writeLong(saved.guard)
            out.writeInt(saved.regions.size)
            for ((region, new) in saved.regions zip saved.written) {
                out.writeLong(region.first)
                for (b in listOf(region.second, new)) {
                    out.writeInt(b.size)
                    out.write(b)
                }
            }
        }
        val body = bytes.toByteArray()
        val crc = CRC32().apply { update(body) }.value
        FileOutputStream(file).use { out ->
            out.write(body)
            out.write(ByteBuffer.allocate(8).putLong(crc).array())
            out.fd.sync()
        }
    }

    companion object {
        /** Journals of writes under way in this process: never undone by [recover]. */
        private val ACTIVE: MutableSet<String> = Collections.synchronizedSet(HashSet())

        private const val SUFFIX = ".embed"

        /** How far a write moves a book's time on: what FAT storage tells apart. */
        private const val TIME_STEP_MS = 2_000L

        /**
         * Undoes the writes the app stopped midway, kept in [journals]: each book put back as it
         * was, unless another file is there now (then left alone). A journal not fully written
         * goes: its book was never written. One whose book is not there now (its storage not
         * mounted, say) or cannot be put back yet stays for the next call; one renamed in its folder since is found there ([renamed]). Returns the paths of
         * the books still waiting. Blocking.
         */
        fun recover(journals: File): Set<String> {
            val waiting = HashSet<String>()
            val files = journals.listFiles { f -> f.name.endsWith(SUFFIX) }.orEmpty()
            for (file in files) {
                if (file.absolutePath in ACTIVE) continue
                val saved = try {
                    read(file)
                } catch (e: IOException) {
                    continue
                }
                val done = saved == null || runCatching {
                    val book = File(saved.path)
                    when {
                        !book.exists() -> renamed(book, saved)?.let { restore(it, saved) } != null
                        !book.isFile || !isStill(book, saved) -> true
                        else -> {
                            restore(book, saved)
                            true
                        }
                    }
                }.getOrDefault(false)
                if (done) file.delete() else saved?.let { waiting += it.path }
            }
            return waiting
        }

        /** True when a journal in [journals] not under way in this process waits to put [book] back. */
        private fun waiting(journals: File, book: File): Boolean =
            journals.listFiles { f -> f.name.endsWith(SUFFIX) && f.absolutePath !in ACTIVE }.orEmpty()
                .any { runCatching { read(it)?.path == book.absolutePath }.getOrDefault(false) }

        /** The journal in [file]; null when it is not fully written. */
        private fun read(file: File): Saved? {
            val all = file.readBytes()
            if (all.size < 8) return null
            val body = all.copyOf(all.size - 8)
            val crc = ByteBuffer.wrap(all, all.size - 8, 8).getLong()
            if (CRC32().apply { update(body) }.value != crc) return null
            DataInputStream(body.inputStream()).use { input ->
                if (input.readInt() != JOURNAL_MAGIC) return null
                val path = input.readUTF()
                val modified = input.readLong()
                val length = input.readLong()
                val from = input.readLong()
                val guard = input.readLong()
                fun bytes() = ByteArray(input.readInt()).also { input.readFully(it) }
                val written = ArrayList<ByteArray>()
                val regions = List(input.readInt()) { (input.readLong() to bytes()).also { written += bytes() } }
                return Saved(path, modified, length, from, guard, regions, written)
            }
        }

        /** The file beside where [book] was that is it, its write broken off: as the write left it part way, which no other copy of it is. */
        private fun renamed(book: File, saved: Saved): File? = book.parentFile?.listFiles()?.firstOrNull { f ->
            f.isFile && f.length() in saved.from..maxOf(saved.length, saved.from + saved.written.last().size) && runCatching { same(f, saved) && isPartWritten(f, saved) }.getOrDefault(false)
        }

        /** True when [file] holds part of what was to be written to the book of [saved], and what was there before for the rest: not the book as it was, nor as it was to be. */
        private fun isPartWritten(file: File, saved: Saved): Boolean = RandomAccessFile(file, "r").use { raf ->
            val old = saved.regions.last().second
            val new = saved.written.last()
            val tail = read(raf, saved.from, (raf.length() - saved.from).toInt())
            // The names before the tail are written first, the tail from its start on.
            if (tail.contentEquals(old)) return@use saved.regions.dropLast(1).withIndex().any { (i, r) -> read(raf, r.first, r.second.size).contentEquals(saved.written[i]) }
            var n = 0
            while (n < tail.size && n < new.size && tail[n] == new[n]) n++
            tail.copyOfRange(n, tail.size).contentEquals(old.copyOfRange(minOf(n, old.size), old.size)) && !tail.contentEquals(new)
        }

        /** True when the file at [book] is the one [saved] was taken from, long enough to put its tail back ([same]); throws when none can be read there. */
        private fun isStill(book: File, saved: Saved): Boolean =
            RandomAccessFile(book, "r").use { it.length() >= saved.from } && same(book, saved)

        /** True when [book] is the one [saved] was taken from: the bytes before its tail as they were, once its saved names are put back. */
        private fun same(book: File, saved: Saved): Boolean =
            RandomAccessFile(book, "r").use { raf -> guard(raf, saved.from, saved.regions.dropLast(1)) == saved.guard }

        /** The CRC-32 of the [GUARD_BYTES] of [raf] before [from], [regions] laid over them. */
        private fun guard(raf: RandomAccessFile, from: Long, regions: List<Pair<Long, ByteArray>>): Long {
            val start = maxOf(0L, from - GUARD_BYTES)
            val bytes = read(raf, start, (from - start).toInt())
            for ((at, b) in regions) for (k in b.indices) {
                val i = at + k - start
                if (i in bytes.indices) bytes[i.toInt()] = b[k]
            }
            return CRC32().apply { update(bytes) }.value
        }

        /** Puts [book] back as [saved] says: its bytes, its length and its time; synced. */
        private fun restore(book: File, saved: Saved) {
            RandomAccessFile(book, "rw").use { raf ->
                for ((at, b) in saved.regions) {
                    raf.seek(at)
                    raf.write(b)
                }
                raf.setLength(saved.length)
                raf.fd.sync()
            }
            if (saved.modified > 0) book.setLastModified(saved.modified)
        }

        /** True for a ComicInfo.xml at the archive's root. */
        private fun isRootInfo(path: String): Boolean = '/' !in path && '\\' !in path && ComicInfo.isComicInfo(path)

        /** [length] bytes of [raf] from [at]; throws when they are not all there. */
        private fun read(raf: RandomAccessFile, at: Long, length: Int): ByteArray {
            if (at < 0 || length < 0 || at + length > raf.length()) throw IOException("Past the end")
            val out = ByteArray(length)
            raf.seek(at)
            raf.readFully(out)
            return out
        }

        /** The first [HEAD_BYTES] of [input], fewer when it is shorter. */
        private fun head(input: java.io.InputStream): ByteArray {
            val out = ByteArray(HEAD_BYTES)
            var n = 0
            while (n < out.size) {
                val r = input.read(out, n, out.size - n)
                if (r < 0) break
                n += r
            }
            return out.copyOf(n)
        }

        /** [millis] as an MS-DOS date and time (local), as ZIP entries keep it. */
        private fun dosTime(millis: Long): Int {
            val c = Calendar.getInstance().apply { timeInMillis = if (millis > 0) millis else System.currentTimeMillis() }
            val year = c.get(Calendar.YEAR)
            if (year < 1980) return (1 shl 21) or (1 shl 16)
            return ((year - 1980) shl 25) or ((c.get(Calendar.MONTH) + 1) shl 21) or (c.get(Calendar.DAY_OF_MONTH) shl 16) or
                (c.get(Calendar.HOUR_OF_DAY) shl 11) or (c.get(Calendar.MINUTE) shl 5) or (c.get(Calendar.SECOND) shr 1)
        }

        private fun u16(b: ByteBuffer, at: Int): Int = b.getShort(at).toInt() and 0xFFFF

        private fun u32(b: ByteBuffer, at: Int): Long = b.getInt(at).toLong() and 0xFFFFFFFFL

        /** Bytes of a page read for its pixel size. */
        private const val HEAD_BYTES = 64 * 1024

        /** Bytes before a tail whose CRC tells its book from another. */
        private const val GUARD_BYTES = 4096L

        /** The extension a root ComicInfo.xml left earlier in the file takes: its name keeps its length. */
        private const val OLD_EXTENSION = "old"

        private const val JOURNAL_MAGIC = 0x454d4a32
        private const val EOCD_SIG = 0x06054b50
        private const val EOCD_BYTES = 22
        private const val ZIP64_LOCATOR_SIG = 0x07064b50
        private const val ZIP64_LOCATOR_BYTES = 20
        private const val ZIP64_EOCD_SIG = 0x06064b50
        private const val ZIP64_EOCD_BYTES = 56
        private const val CENTRAL_SIG = 0x02014b50
        private const val CENTRAL_BYTES = 46
        private const val LOCAL_SIG = 0x04034b50
        private const val LOCAL_BYTES = 30
        private const val ZIP64_EXTRA_ID = 0x0001
        private const val MAX32 = 0xFFFFFFFFL
        private const val ENCRYPTED_FLAG = 0x0001
        private const val STRONG_FLAG = 0x0040
        private const val AES_METHOD = 99
        private const val VERSION_STORED = 10
        private const val VERSION_ZIP64 = 45
        private const val MAX_DIRECTORY_BYTES = 32L * 1024 * 1024
    }
}
