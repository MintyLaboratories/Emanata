package minty.emanata.reader

import minty.emanata.data.BookIds
import minty.emanata.data.EntryType
import minty.emanata.net.RemoteCache
import minty.emanata.net.RemoteChannel
import minty.emanata.net.RemoteFile
import minty.emanata.net.RemotePages
import minty.emanata.net.Remotes
import minty.emanata.util.Formats
import minty.emanata.util.Traces
import java.io.File
import java.io.IOException

/**
 * Chooses the right [PageSource] for a file: images by extension, archives and PDFs
 * by their leading bytes ([ArchiveKind.detect]). Archives inside archives are copied
 * under [cacheDir] ([NestedArchives]). Sources come wrapped in a [GuardedSource], so
 * closing one never cuts off a read in flight, and leave page previews under
 * [cacheDir] as they decode ([PreviewingSource]).
 *
 * A book on a share ([RemoteFile]) is read from its local copy when one is cached
 * ([RemoteCache]). Otherwise archives are read in place, fetching only the parts
 * needed: zip, tar, and rar and 7z that are not solid straight from their entries; a
 * solid one is streamed once, front to back, its pages kept as they are unpacked
 * ([ExtractingReader], [RemoteCache.pagesOf]). Loose images are fetched first, and PDFs
 * too except for covers, which a PDF not fetched yet lacks. On a server that sends
 * files only whole ([Remotes.seekable]), no book is read in place: each is fetched,
 * except for a cover, which it then lacks.
 *
 * A book of an online catalog ([Remotes.isCatalog]) not cached is read from the first of these
 * that works: its file in place, when that is a zip; its pages as the catalog serves them apart
 * from it ([Remotes.pages]), in a zip or one by one; else as any book on a share.
 */
object PageSources {
    /** Fetching a book from a share before reading it: stops once [canceled] turns true; [progress] hears bytes done of the total. */
    class Fetch(val canceled: () -> Boolean = { false }, val progress: (Long, Long) -> Unit = { _, _ -> })

    /**
     * Opens [file]. Nested-archive copying stops once [canceled] turns true; without
     * [copyNested] only cached copies are used, and a book needing a new one fails.
     * [fetch] hears a book on a share fetched whole first, where one must be; with
     * [inPlaceOnly] a book on a share is only read in place or from its local copy, and one
     * that would be fetched or streamed whole (a PDF, a solid archive, a share sending files
     * only whole) fails; one [sampled] (a few pages read apart) fetches nothing ahead past a
     * page. Its names are read as the book's own choice says, else as [setting]
     * ([NameCharset.forBook]).
     */
    fun open(
        file: File,
        setting: String,
        cacheDir: File,
        canceled: () -> Boolean = { false },
        copyNested: Boolean = true,
        fetch: Fetch? = null,
        inPlaceOnly: Boolean = false,
        sampled: Boolean = false
    ): PageSource {
        val charsetName = NameCharset.forBook(file, setting)
        val nested = NestedArchives(NestedArchives.dirIn(cacheDir), charsetName, canceled = canceled, copy = copyNested)
        val raw = Traces.section("book open") {
            openRaw(file, charsetName, cacheDir, nested, pageLimit = Int.MAX_VALUE, fetch = fetch ?: Fetch(canceled), fetchWhole = !inPlaceOnly, streamSolid = !inPlaceOnly, sampled = sampled)
        }
        return previewing(file, cacheDir, GuardedSource(raw))
    }

    /**
     * Like [open], but an archive holds only its pages up to [page], the cover's (its first
     * page unless that is hidden): enough for a cover, and cheaper.
     */
    fun openCover(file: File, setting: String, cacheDir: File, page: Int = 0): PageSource {
        val charsetName = NameCharset.forBook(file, setting)
        return previewing(
            file, cacheDir,
            GuardedSource(
                openRaw(
                    file, charsetName, cacheDir, NestedArchives(NestedArchives.dirIn(cacheDir), charsetName),
                    pageLimit = page.coerceAtLeast(0) + 1, fetch = Fetch(), fetchWhole = false
                )
            )
        )
    }

    /**
     * The [ArchiveSource.pageKeys] of archive [file] with its names read in [charsetName]
     * (page order follows names); null for a book of another kind, or one on a share that
     * is neither cached nor read in place from its own file. Lists entries only. Blocking.
     */
    fun pageKeys(file: File, charsetName: String, cacheDir: File): List<String>? {
        val local = if (file is RemoteFile) RemoteCache.cached(file, cacheDir) ?: file.takeIf { readInPlace(it) } else file
        local ?: return null
        val kind = ArchiveKind.detect(local)
        if (kind == null || kind == ArchiveKind.PDF) return null
        var opened: Opened? = null
        val reader = ArchiveReader.open(local, charsetName, kind) { opened = Opened(file as RemoteFile, it) } ?: return null
        val nested = NestedArchives(NestedArchives.dirIn(cacheDir), charsetName)
        return ArchiveSource(reader, opened?.key() ?: NestedArchives.keyOf(file), nested).use { it.pageKeys }
    }

    /** Share file [file] just opened, by its server [modified] then: what is kept of it goes by how it is listed now, as finding its ID may tell of another put in its place since. */
    private class Opened(val file: RemoteFile, modified: Long) {
        val stat = file.stat()

        /** When a catalog's book was modified, as its list may not tell that its file was replaced; null on other shares. */
        val version = modified.takeIf { it > 0 && Remotes.isCatalog(file.path) }

        /** What its inner archives are keyed by. Blocking: an unseen file is read. */
        fun key(): String = (if (stat == null) NestedArchives.keyOf(file) else BookIds.keyOf(file, stat)) + version?.let { "\n$it" }.orEmpty()
    }

    /** [source] leaving page previews under [cacheDir] ([PreviewingSource]). */
    private fun previewing(file: File, cacheDir: File, source: PageSource): PageSource =
        PreviewingSource(source, PreviewStore(PreviewStore.dirIn(cacheDir)), source.bookKey ?: PreviewStore.bookId(file))

    private fun openRaw(
        file: File,
        charsetName: String,
        cacheDir: File,
        nested: NestedArchives,
        pageLimit: Int,
        fetch: Fetch,
        fetchWhole: Boolean,
        streamSolid: Boolean = true,
        sampled: Boolean = false
    ): PageSource {
        val type = Formats.typeOf(file.name)
        if (file is RemoteFile && (type == EntryType.IMAGE || type == EntryType.PDF || type == EntryType.ARCHIVE)) {
            RemoteCache.cached(file, cacheDir)?.let { copy -> ofCopy(copy, file, charsetName, nested, pageLimit)?.let { return it } }
            if (Remotes.isCatalog(file.path)) catalogBook(file, charsetName, cacheDir, nested, pageLimit, sampled)?.let { return FarSource(it) }
            if (type == EntryType.PDF && !fetchWhole) throw IOException("Not fetched: ${file.name}")
            // From a server sending files only whole, even sniffing a book's first bytes starts a whole download.
            if (type != EntryType.IMAGE && !Remotes.seekable(file.path)) {
                if (!fetchWhole) throw IOException("Not fetched: ${file.name}")
                return local(RemoteCache.fetch(file, cacheDir, fetch.canceled, fetch.progress), file, charsetName, nested, pageLimit)
            }
            val kind = if (type == EntryType.IMAGE) null else ArchiveKind.detect(file)
            if (kind == ArchiveKind.PDF && !fetchWhole) throw IOException("Not fetched: ${file.name}")
            if (type == EntryType.IMAGE || kind == ArchiveKind.PDF) {
                val copy = RemoteCache.fetch(file, cacheDir, fetch.canceled, fetch.progress)
                return ofCopy(copy, file, charsetName, nested, pageLimit) ?: throw IOException("Not kept: ${file.name}")
            }
            return inPlace(file, charsetName, cacheDir, nested, pageLimit, kind ?: throw IOException("Unsupported archive: ${file.name}"), streamSolid, sampled)
                .let { if (Remotes.isCatalog(file.path)) FarSource(it) else it }
        }
        return local(file, file, charsetName, nested, pageLimit)
    }

    /** True when share book [file] is read in place from its own file: a catalog book with pages apart from it only when that is a zip. */
    internal fun readInPlace(file: RemoteFile): Boolean =
        if (Remotes.hasPages(file.path)) isZipInPlace(file) else Remotes.seekable(file.path)

    /** True when catalog book [file] is a zip that can be read in place; false also when its catalog does not let it be read. */
    private fun isZipInPlace(file: RemoteFile): Boolean =
        Formats.typeOf(file.name) == EntryType.ARCHIVE && runCatching { Remotes.seekable(file.path) && ArchiveKind.sniff(file) == ArchiveKind.ZIP }.getOrDefault(false)

    /** Catalog book [file] read from its own zip in place, else from its pages served apart; null when it has none and is no zip. */
    private fun catalogBook(
        file: RemoteFile, charsetName: String, cacheDir: File, nested: NestedArchives, pageLimit: Int, sampled: Boolean
    ): PageSource? {
        if (isZipInPlace(file)) {
            try {
                return inPlace(file, charsetName, cacheDir, nested, pageLimit, ArchiveKind.ZIP, streamSolid = false, sampled)
            } catch (e: IOException) {
                if (!Remotes.hasPages(file.path)) throw e
            }
        }
        val reader = when (val pages = Remotes.pages(file.path) ?: return null) {
            is RemotePages.Zip -> ChannelZipReader(RemoteChannel(pages.input, entriesAhead = !sampled), charsetName)
            is RemotePages.Each -> RemoteCache.pagesOf(file, cacheDir).let { dir -> PagesReader(pages, dir, versionOf(file)) { RemoteCache.release(dir, cacheDir) } }
        }
        return ArchiveSource(reader, NestedArchives.keyOf(file), nested = null, pageLimit = pageLimit)
    }

    /**
     * What tells catalog book [file] from what it was before being replaced, where its Book ID does
     * not, as it did not come from the file ([minty.emanata.data.BookIds.of]): when it was last
     * changed, as listed. Empty where the ID tells.
     */
    private fun versionOf(file: RemoteFile): String =
        if (runCatching { Remotes.seekable(file.path) }.getOrDefault(false)) "" else file.lastModified().takeIf { it > 0 }?.toString(Character.MAX_RADIX).orEmpty()

    /** Archive [file] on a share read in place; a solid one through its kept pages ([ExtractingReader]) when [streamSolid], else not at all. */
    private fun inPlace(
        file: RemoteFile,
        charsetName: String,
        cacheDir: File,
        nested: NestedArchives,
        pageLimit: Int,
        kind: ArchiveKind,
        streamSolid: Boolean,
        sampled: Boolean
    ): PageSource {
        lateinit var opened: Opened
        val archive = ArchiveReader.open(file, charsetName, kind, sampled) { opened = Opened(file, it) } ?: throw IOException("Unsupported archive: ${file.name}")
        val reader = if (archive.randomAccess) {
            archive
        } else {
            if (!streamSolid) {
                runCatching { archive.close() }
                throw IOException("Not streamed: ${file.name}")
            }
            val pages = RemoteCache.pagesOf(file, cacheDir, opened.version, opened.stat)
            ExtractingReader(archive, pages) { RemoteCache.release(pages, cacheDir) }
        }
        // Failing, the source closes the reader.
        return ArchiveSource(reader, opened.key(), nested, pageLimit)
    }

    /** Opens [copy], the local copy of [book]; an image's is held until closed ([RemoteCache.held]), null when it is gone already. */
    private fun ofCopy(copy: File, book: File, charsetName: String, nested: NestedArchives, pageLimit: Int): PageSource? =
        if (Formats.typeOf(copy.name) != EntryType.IMAGE) local(copy, book, charsetName, nested, pageLimit)
        else RemoteCache.held(copy)?.let { held -> ImageSource(copy, held::close) }

    /** Opens [file], which is [book] or its local copy; nested copies are keyed by [book]. */
    private fun local(file: File, book: File, charsetName: String, nested: NestedArchives, pageLimit: Int): PageSource =
        when (Formats.typeOf(file.name)) {
            EntryType.IMAGE -> ImageSource(file)
            EntryType.PDF, EntryType.ARCHIVE -> {
                val kind = ArchiveKind.detect(file)
                if (kind == ArchiveKind.PDF) PdfSource(file) else archive(file, book, charsetName, nested, pageLimit, kind)
            }
            else -> throw IOException("Unsupported file type: ${file.name}")
        }

    private fun archive(file: File, book: File, charsetName: String, nested: NestedArchives, pageLimit: Int, kind: ArchiveKind?): PageSource {
        val reader = ArchiveReader.open(file, charsetName, kind) ?: throw IOException("Unsupported archive: ${file.name}")
        return ArchiveSource(reader, NestedArchives.keyOf(book), nested, pageLimit)
    }
}
