package minty.emanata.ui

import android.app.Application
import minty.emanata.compact.Compactor
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PageWork
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.FolderLayout
import minty.emanata.data.FreeSpace
import minty.emanata.data.HistoryItem
import minty.emanata.data.OpenBooks
import minty.emanata.data.OutputLocation
import minty.emanata.data.ReaderLayout
import minty.emanata.files.ConvertRates
import minty.emanata.files.DeviceSpace
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileProblem
import minty.emanata.files.FileSpaces
import minty.emanata.files.FileWork
import minty.emanata.net.ChangeRefused
import minty.emanata.net.DavFs
import minty.emanata.net.FakeDavServer
import minty.emanata.net.FakeRemoteFs.Change
import minty.emanata.net.FakeSmbFiles
import minty.emanata.net.FakeSmbServer
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.net.SharePath
import minty.emanata.net.SmbFs
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.whileNotStored
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

/** Pack for folders of loose images on a share: every image is whole there or in the CBZ, whatever happens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class FileJobsSharePackTest : ShareJobsCase() {

    /** A folder of [pages] images on the share, each of a time of its own. */
    private fun folder(name: String = "Loose", pages: Int = 3): String {
        on(name).mkdirs()
        for (i in 1..pages) put("$name/$i.jpg", jpeg(i))
        return "$SHELF/$name"
    }

    private fun put(name: String, bytes: ByteArray) {
        on(name).writeBytes(bytes)
        on(name).setLastModified(TIME)
    }

    private fun plan(folder: String, name: String = "${folder.substringAfterLast('/')}.cbz") = FileJobs.PackPlan(folder, name)

    private fun pack(vararg plans: FileJobs.PackPlan, compacted: Boolean = false, back: Boolean = true, p: FileWork.Progress = Heard()) =
        jobs.pack(plans.toList(), compacted, jobs.look(plans.map { it.folder }), p, writeBack = if (back) setOf("s1") else emptySet())

    private fun pack(folder: String, compacted: Boolean = false, back: Boolean = true, p: FileWork.Progress = Heard()) = pack(plan(folder), compacted = compacted, back = back, p = p)

    private fun assertHolds(file: File, pages: Int = 3) = ZipFile(file).use { z ->
        for (i in 1..pages) assertArrayEquals("$i.jpg", jpeg(i), z.getInputStream(z.getEntry("$i.jpg")).readBytes())
    }

    /** Keeps a favorite for the folder, and a place and a bookmark for its second image. */
    private fun keepFolder(folder: String): BookId {
        library.toggleFavoriteFolder(folder)
        val image = refOf("$folder/2.jpg")
        library.addHistory(HistoryItem(image.path, "2.jpg", 0, 1, 100, image.id))
        library.addBookmark(Bookmark(image.path, "2.jpg", 0, "note", 50, image.id))
        return image.id
    }

    private fun assertHasFoldersData(book: BookId, path: String) {
        assertTrue(library.isFavorite(book))
        assertEquals(1, library.historyFor(book)!!.page)
        assertEquals(path, library.historyFor(book)!!.path)
        assertEquals(listOf(1 to "note"), library.bookmarksFor(book).map { it.page to it.note })
    }

    /** True for the call that uploaded "Loose.cbz", once made. */
    private fun uploaded(what: String, done: Boolean) = done && what == "create Shelf/~Loose.cbz" && on("~Loose.cbz").length() > 0

    /** Deletions from the share, but those of the file that tries it. */
    private fun removals(into: MutableList<String>): (String, Boolean) -> Unit = { what, done -> if (done && (what.startsWith("remove") || what.startsWith("delete")) && "~" !in what) into += what }

    @Test
    fun writtenBackTheCbzTakesTheFoldersDataAndTheFolderGoes() {
        val folder = folder()
        put("Loose/Thumbs.db", byteArrayOf(1))
        val image = keepFolder(folder)
        val removed = ArrayList<String>()
        fake.step = removals(removed)
        val outcome = pack(folder) as FileWork.Outcome.Done
        val cbz = "$SHELF/Loose.cbz"
        assertEquals(cbz, outcome.path)
        assertEquals(1, outcome.count)
        assertEquals(listOf(folder), outcome.gone)
        assertNull(outcome.summary!!.onDevice)
        assertEquals(listOf("Loose.cbz"), names())
        assertEquals(listOf("1.jpg", "2.jpg", "3.jpg"), pagesOf(on("Loose.cbz")))
        assertHolds(on("Loose.cbz"))
        assertTrue(ZipFile(on("Loose.cbz")).use { it.comment }.startsWith("[i: Emanata:pack:v1 | "))
        assertEquals("file by file, the folder last", listOf("1.jpg", "2.jpg", "3.jpg", "Thumbs.db").map { "remove Shelf/Loose/$it" } + "remove Shelf/Loose", removed)
        val book = BookIds.peek(on("Loose.cbz"))
        assertEquals("known without reading it from the share", book, BookIds.known(Remotes.file(cbz)))
        assertHasFoldersData(book, cbz)
        assertFalse(library.isFavoriteFolder(folder))
        assertFalse(library.hasData(image))
        assertEquals(emptyList<String>(), converted())
        assertTidy()
    }

    /** Neither book listed since. */
    @Test
    fun aFolderPackedToTheDeviceTwiceKeepsItsDataOnceOneBookIsDeleted() {
        val folder = folder()
        keepFolder(folder)
        val (first, second) = (1..2).map { (pack(folder, back = false) as FileWork.Outcome.Done).path!! }
        val book = BookIds.peek(File(first))
        assertEquals(book, BookIds.peek(File(second)))
        val item = FileClipboard.Item(second, false)
        assertTrue(jobs.delete(listOf(item), jobs.look(listOf(second)), Heard()) is FileWork.Outcome.Done)
        assertHasFoldersData(book, first)
    }

    /** The CBZ would lack it without a word. */
    @Test
    fun aFolderItsShareDoesNotTellOfWholeIsNotPacked() {
        val folder = folder()
        fake.untold += "2.jpg"
        for (back in listOf(true, false)) {
            val outcome = pack(folder, back = back) as FileWork.Outcome.Failed
            assertEquals(FileProblem.Kind.NOT_READ to "2.jpg", (outcome.error as FileProblem).let { it.kind to it.name })
            assertEquals(listOf("Loose"), names())
            assertEquals(listOf("1.jpg", "2.jpg", "3.jpg"), on("Loose").list()!!.sorted())
            assertEquals(emptyList<String>(), converted())
        }
        assertTidy()
        fake.untold.clear()
        pack(folder)
        assertHolds(on("Loose.cbz"))
    }

    /** As some WebDAV servers list files. */
    @Test
    fun imagesOfUnknownSizeHandTheirDataOver() {
        for (back in listOf(true, false)) {
            fresh()
            fake.tellsSizes = false
            val folder = folder()
            val image = keepFolder(folder)
            library.setHiddenPages(refOf("$folder/3.jpg"), setOf(0), 1)
            val outcome = pack(folder, back = back) as FileWork.Outcome.Done
            val made = if (back) on("Loose.cbz") else File(outcome.path!!)
            assertEquals(listOf(if (back) "Loose.cbz" else "Loose"), names())
            assertHolds(made)
            val book = BookIds.peek(made)
            assertHasFoldersData(book, outcome.path!!)
            assertEquals(setOf(2), library.hiddenPages(book))
            assertEquals(!back, library.hasData(image))
            assertTidy()
        }
    }

    @Test
    fun notWrittenBackTheShareIsNotTouchedAndTheFolderKeepsItsData() {
        val folder = folder()
        put("Loose/.cover.jpg", jpeg(9))
        val image = keepFolder(folder)
        val writes = ArrayList<String>()
        fake.step = { what, _ -> if (WRITES.any(what::startsWith)) writes += what }
        // Never asked about its unusual file: it stays with the folder.
        val outcome = pack(folder, back = false) as FileWork.Outcome.Done
        assertEquals(emptyList<String>(), writes)
        val made = File(output, "${OutputLocation.FOLDER}/Loose.cbz")
        assertEquals(made.path, outcome.path)
        assertTrue(outcome.gone.isEmpty())
        assertEquals(FileWork.OnDevice(made.parent!!, listOf(made.path)), outcome.summary!!.onDevice)
        assertEquals(emptyList<String>(), outcome.summary!!.originalsKept)
        assertHolds(made)
        assertEquals(listOf(".cover.jpg", "1.jpg", "2.jpg", "3.jpg"), on("Loose").list()!!.sorted())
        assertHasFoldersData(BookIds.of(made), made.path)
        assertTrue(library.isFavoriteFolder(folder))
        assertEquals(listOf("note"), library.bookmarksFor(image).map { it.note })
        assertTidy()
    }

    /** Asked for room, Android deletes cached files, the asking app's too. */
    @Test
    fun theCacheEmptiedForRoomTakesNoneOfTheImagesFetched() {
        var emptied = 0
        val volumes = object : FreeSpace.Volumes {
            override fun of(dir: File) = UUID(0, 0)
            override fun allocatable(volume: UUID) = Long.MAX_VALUE
            override fun allocate(volume: UUID, bytes: Long) {
                emptied++
                context.cacheDir.deleteRecursively()
            }
        }
        // Enough for each image, not for all at once.
        jobs = FileJobs(context, library, prefs, space = { FreeSpace(volumes) { Compactor.SPARE_BYTES + 5000 } }) { PageWork(FakeJxl(), FakeImages()) }
        val done = pack(folder())
        assertTrue("$done", done is FileWork.Outcome.Done)
        assertTrue(emptied > 0)
        assertHolds(on("Loose.cbz"))
        assertTidy()
    }

    @Test
    fun packCompactedMakesItsPagesSmaller() {
        val folder = folder()
        val outcome = pack(folder, compacted = true) as FileWork.Outcome.Done
        assertEquals(listOf("1.jxl", "2.jxl", "3.jxl"), pagesOf(on("Loose.cbz")))
        assertTrue(outcome.summary!!.saved > 0)
        assertEquals("Emanata", OutputMarks.verified(on("Loose.cbz"), BookIds.xxh3).compactedBy)
        assertEquals(listOf("Loose.cbz"), names())
    }

    @Test
    fun aComicInfoGoesIntoTheCbz() {
        val folder = folder()
        put("Loose/ComicInfo.xml", "<ComicInfo><Title>Sample</Title></ComicInfo>".toByteArray())
        pack(folder) as FileWork.Outcome.Done
        val xml = ZipFile(on("Loose.cbz")).use { z -> z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes().decodeToString() }
        assertTrue(xml, "<Title>Sample</Title><PageCount>3</PageCount>" in xml)
        assertEquals(listOf("Loose.cbz"), names())
    }

    /** What came into the folder, or changed, before its images were all fetched: another try packs it. */
    @Test
    fun aFolderChangedWhileItIsFetchedIsLeftAlone() {
        for (change in listOf<() -> Unit>({ put("Loose/4.jpg", jpeg(4)) }, { on("Loose/1.jpg").setLastModified(TIME + 60_000) }, { on("Loose/1.jpg").delete() })) {
            fresh()
            val folder = folder()
            var once = false
            fake.step = { what, _ ->
                if (what == "open Shelf/Loose/3.jpg" && !once) {
                    once = true
                    change()
                }
            }
            val outcome = pack(folder) as FileWork.Outcome.Failed
            assertEquals(FileProblem.Kind.CHANGED, (outcome.error as FileProblem).kind)
            assertEquals(listOf("Loose"), names())
            assertTrue(on("Loose/2.jpg").isFile)
            assertEquals(emptyList<String>(), converted())
            assertTidy()
        }
    }

    /** Storage here that gives back other bytes than were written: no image goes. */
    @Test
    fun aCopyGoneBadHereIsNeverPacked() {
        for (compacted in listOf(false, true)) {
            fresh()
            val folder = folder()
            fake.step = { what, _ ->
                if (what == "open Shelf/Loose/3.jpg") File(Compactor.scratchIn(context), "fetched/0.jpg").let { f -> f.writeBytes(f.readBytes().also { it[2000]++ }) }
            }
            val outcome = pack(folder, compacted = compacted)
            assertTrue("$outcome", outcome is FileWork.Outcome.Failed)
            assertEquals(listOf("Loose"), names())
            assertEquals(3, on("Loose").list()!!.size)
            assertEquals(emptyList<String>(), converted())
        }
    }

    /** What came, or changed, while the CBZ was uploaded: the folder stays whole. */
    @Test
    fun aFolderChangedDuringTheUploadStaysWhole() {
        for (change in listOf<() -> Unit>({ put("Loose/4.jpg", jpeg(4)) }, { put("Loose/notes.txt", byteArrayOf(1)) }, { put("Loose/2.jpg", jpeg(7) + jpeg(8)) }, { on("Loose/Sub").mkdirs() })) {
            fresh()
            val folder = folder()
            val removed = ArrayList<String>()
            fake.step = { what, done ->
                if (uploaded(what, done)) change()
                removals(removed)(what, done)
            }
            val outcome = pack(folder) as FileWork.Outcome.Done
            assertEquals(listOf("Loose"), outcome.summary!!.originalsKept)
            assertTrue(outcome.gone.isEmpty())
            assertEquals(emptyList<String>(), removed)
            assertHolds(on("Loose.cbz"))
            assertTrue(on("Loose").list()!!.size >= 3)
            assertTidy()
        }
    }

    /** Another device writes an image anew while those before it are deleted. */
    @Test
    fun anImageChangedWhileOthersAreDeletedStays() {
        val folder = folder()
        val other = jpeg(8) + jpeg(9)
        fake.step = { what, done -> if (done && what == "remove Shelf/Loose/1.jpg") on("Loose/2.jpg").writeBytes(other) }
        val outcome = pack(folder) as FileWork.Outcome.Done
        assertEquals(listOf("Loose"), outcome.summary!!.originalsKept)
        assertArrayEquals(other, on("Loose/2.jpg").readBytes())
        assertHolds(on("Loose.cbz"))
    }

    /** An image come as the last one goes keeps the folder. */
    @Test
    fun aFileComeAtTheEndKeepsTheFolder() {
        val folder = folder()
        fake.step = { what, done -> if (done && what == "remove Shelf/Loose/3.jpg") put("Loose/4.jpg", jpeg(4)) }
        val outcome = pack(folder) as FileWork.Outcome.Done
        assertEquals(listOf("Loose"), outcome.summary!!.originalsKept)
        assertEquals(listOf("4.jpg"), on("Loose").list()!!.toList())
        assertHolds(on("Loose.cbz"))
    }

    @Test
    fun aDeletionRefusedPartWayLeavesTheRestAndSaysSo() {
        val folder = folder()
        keepFolder(folder)
        fake.step = { what, done -> if (what == "remove Shelf/Loose/2.jpg" && !done) throw ChangeRefused(ChangeRefused.Why.IN_USE) }
        val outcome = pack(folder) as FileWork.Outcome.Done
        assertEquals(1, outcome.count)
        assertEquals(listOf("Loose") to emptyList<String>(), outcome.summary!!.let { it.originalsKept to it.unstored })
        assertTrue(outcome.gone.isEmpty())
        assertEquals(listOf("2.jpg", "3.jpg"), on("Loose").list()!!.sorted())
        assertHolds(on("Loose.cbz"))
        assertHasFoldersData(BookIds.peek(on("Loose.cbz")), "$SHELF/Loose.cbz")
        assertTidy()
    }

    /** Deleted before the rest was refused, or the answer lost: what waits to be pasted is what is still there. */
    @Test
    fun picksOfImagesDeletedBeforeTheFolderStayedAreLetGo() {
        val faults = mapOf<String, (String, Boolean) -> Unit>(
            "refused" to { what, done -> if (what == "remove Shelf/Loose/2.jpg" && !done) throw ChangeRefused(ChangeRefused.Why.IN_USE) },
            "answer lost" to { what, done -> if (what == "remove Shelf/Loose/1.jpg" && done) throw RemoteException(RemoteException.Reason.UNREACHABLE) }
        )
        for ((fault, step) in faults) {
            on("Loose.cbz").delete()
            val folder = folder()
            FileClipboard.add(FileClipboard.Clip((1..3).map { FileClipboard.Item("$folder/$it.jpg", false) }, move = false))
            try {
                fake.step = step
                assertEquals(fault, listOf("Loose"), (pack(folder) as FileWork.Outcome.Done).summary!!.originalsKept)
                assertEquals(fault, listOf("2.jpg", "3.jpg"), FileClipboard.clips.value.single().items.map { it.name })
            } finally {
                fake.step = { _, _ -> }
                FileClipboard.clear()
                Remotes.retry("s1")
            }
        }
    }

    /** Another device deletes the rest of the folder as this one's deletion of it is refused. */
    @Test
    fun picksOfAFolderGoneMeanwhileAreLetGo() {
        val folder = folder()
        FileClipboard.add(FileClipboard.Clip((1..3).map { FileClipboard.Item("$folder/$it.jpg", false) }, move = false))
        try {
            fake.step = { what, done ->
                if (what == "remove Shelf/Loose/2.jpg" && !done) {
                    on("Loose").deleteRecursively()
                    throw ChangeRefused(ChangeRefused.Why.IN_USE)
                }
            }
            pack(folder)
            assertEquals(emptyList<FileClipboard.Item>(), FileClipboard.clips.value.flatMap { it.items })
        } finally {
            fake.step = { _, _ -> }
            FileClipboard.clear()
        }
    }

    @Test
    fun aShareLostWhileDeletingEndsItsTurn() {
        val first = folder("A")
        val second = folder("B")
        fake.step = { what, done ->
            if (what == "remove Shelf/A/2.jpg" && !done) {
                fake.offline = true
                throw RemoteException(RemoteException.Reason.UNREACHABLE)
            }
        }
        val outcome = pack(plan(first), plan(second)) as FileWork.Outcome.Failed
        assertEquals(RemoteException.Reason.UNREACHABLE, (outcome.error as RemoteException).reason)
        assertEquals(1, outcome.done)
        assertEquals(listOf("A"), outcome.summary!!.originalsKept)
        assertHolds(on("A.cbz"))
        assertEquals(3, on("B").list()!!.size)
        assertFalse(on("B.cbz").exists())
    }

    // ------------------------------------------------------------------ unusual files, litter and links

    private val unusual = listOf(".cover.jpg", ".thumbnails", "0.jpg")

    /** A folder of three images with a dot-folder, a dot-file, an empty image and a litter folder. */
    private fun oddFolder(): String {
        val folder = folder()
        on("Loose/.thumbnails/sub").mkdirs()
        put("Loose/.thumbnails/sub/1.jpg", byteArrayOf(1))
        put("Loose/.cover.jpg", jpeg(9))
        put("Loose/0.jpg", ByteArray(0))
        on("Loose/__MACOSX").mkdirs()
        put("Loose/__MACOSX/._1.jpg", byteArrayOf(2))
        return folder
    }

    @Test
    fun unusualFilesArePackedOrLeftOutAndGoWithTheFolder() {
        for (too in listOf(true, false)) {
            fresh()
            val folder = oddFolder()
            pack(plan(folder).copy(unusual = unusual, unusualToo = too)) as FileWork.Outcome.Done
            assertEquals(if (too) listOf(".cover.jpg", ".thumbnails/sub/1.jpg", "0.jpg", "1.jpg", "2.jpg", "3.jpg") else listOf("1.jpg", "2.jpg", "3.jpg"), pagesOf(on("Loose.cbz")))
            assertEquals(listOf("Loose.cbz"), names())
        }
    }

    @Test
    fun synologyThumbnailsAreNeverPackedAndGoWithTheFolder() {
        for (back in listOf(true, false)) {
            fresh()
            val folder = folder(pages = 2)
            for (i in 1..2) {
                on("Loose/@eaDir/$i.jpg").mkdirs()
                put("Loose/@eaDir/$i.jpg/SYNOFILE_THUMB_M.jpg", jpeg(9))
            }
            val outcome = pack(folder, back = back) as FileWork.Outcome.Done
            assertEquals(1, outcome.count)
            assertEquals(if (back) listOf("Loose.cbz") else listOf("Loose"), names())
            assertEquals(listOf("1.jpg", "2.jpg"), pagesOf(if (back) on("Loose.cbz") else File(outcome.path!!)))
            // Not written back, the folder stays whole.
            assertEquals(!back, on("Loose/@eaDir/2.jpg/SYNOFILE_THUMB_M.jpg").isFile)
        }
    }

    @Test
    fun unusualFilesNotAskedAboutLeaveTheFolderAlone() {
        val folder = oddFolder()
        val outcome = pack(plan(folder).copy(unusual = listOf(".cover.jpg"))) as FileWork.Outcome.Failed
        assertEquals(FileProblem.Kind.ALTERED, (outcome.error as FileProblem).kind)
        assertEquals(listOf("Loose"), names())
        assertEquals(7, on("Loose").list()!!.size)
    }

    @Test
    fun aFileAddedToADotFolderMeanwhileKeepsTheFolder() {
        for (too in listOf(true, false)) {
            fresh()
            val folder = oddFolder()
            fake.step = { what, done -> if (uploaded(what, done)) put("Loose/.thumbnails/sub/2.jpg", byteArrayOf(2)) }
            val outcome = pack(plan(folder).copy(unusual = unusual, unusualToo = too)) as FileWork.Outcome.Done
            assertEquals(listOf("Loose"), outcome.summary!!.originalsKept)
            assertEquals(7, on("Loose").list()!!.size)
            assertEquals(2, on("Loose/.thumbnails/sub").list()!!.size)
        }
    }

    /** What a link points to may be anywhere on the server: never packed, never deleted. */
    @Test
    fun whatLinkedFoldersPointToStays() {
        val folder = oddFolder()
        for (link in listOf("Shelf/Loose", "Shelf/Loose/.thumbnails", "Shelf/Loose/__MACOSX")) {
            fake.links.clear()
            fake.links += link
            val outcome = pack(plan(folder).copy(unusual = unusual)) as FileWork.Outcome.Failed
            assertEquals(link, if (link == "Shelf/Loose") FileProblem.Kind.LINK else FileProblem.Kind.ALTERED, (outcome.error as FileProblem).kind)
            assertEquals(listOf("Loose"), names())
        }
        fake.links.clear()
        fake.links += "Shelf/Loose/.thumbnails/sub"
        val outcome = pack(plan(folder).copy(unusual = unusual, unusualToo = true)) as FileWork.Outcome.Done
        assertEquals(listOf("Loose"), outcome.summary!!.originalsKept)
        assertEquals(listOf(".cover.jpg", "0.jpg", "1.jpg", "2.jpg", "3.jpg"), pagesOf(on("Loose.cbz")))
        assertTrue(on("Loose/.thumbnails/sub/1.jpg").isFile)
        // A folder that stays may be a link: nothing of it goes.
        fake.links.clear()
        fake.links += "Shelf/Loose"
        assertEquals(1, (pack(folder, back = false) as FileWork.Outcome.Done).count)
    }

    // ------------------------------------------------------------------ names

    @Test
    fun aNameTakenSinceKeepsBothWhateverItsCase() {
        val folder = folder()
        put("LOOSE.cbz", byteArrayOf(5))
        val outcome = pack(folder) as FileWork.Outcome.Done
        assertEquals("$SHELF/Loose (2).cbz", outcome.path)
        assertEquals(listOf("Loose (2).cbz"), outcome.summary!!.keptBoth)
        assertArrayEquals(byteArrayOf(5), on("LOOSE.cbz").readBytes())
        assertHolds(on("Loose (2).cbz"))
        assertFalse(on("Loose").exists())
    }

    @Test
    fun replaceTakesThePlaceOfTheFileChosenAndOnlyThat() {
        for (changed in listOf("no", "before", "during")) {
            fresh()
            val folder = folder()
            put("Loose.cbz", zipBytes(listOf("9.jpg" to jpeg(9))))
            val old = refOf("$SHELF/Loose.cbz")
            library.setFavorite(old, true)
            val over = FileSpaces.of(SHELF).stat("$SHELF/Loose.cbz")
            val other = jpeg(8)
            if (changed == "before") put("Loose.cbz", other)
            fake.step = { what, done -> if (changed == "during" && uploaded(what, done)) put("Loose.cbz", other) }
            val outcome = pack(plan(folder).copy(replace = true, over = over))
            if (changed == "during") {
                assertEquals(FileProblem.Kind.ALTERED, ((outcome as FileWork.Outcome.Failed).error as FileProblem).kind)
                assertArrayEquals(other, on("Loose.cbz").readBytes())
                assertEquals(listOf("Loose", "Loose.cbz"), names())
                assertEquals(listOf("Loose.cbz"), converted())
            } else {
                val new = if (changed == "no") "Loose.cbz" else "Loose (2).cbz"
                assertEquals(changed, "$SHELF/$new", (outcome as FileWork.Outcome.Done).path)
                assertHolds(on(new))
                if (changed == "no") assertFalse("what was kept for it goes with it", library.isFavorite(old.id)) else assertArrayEquals(other, on("Loose.cbz").readBytes())
                assertFalse(on("Loose").exists())
            }
            assertTidy()
        }
    }

    /** Neither its mark is left to the new book, nor is it taken from the reader. */
    @Test
    fun aFileReplacedIsForgottenThoughSpelledInOtherCase() {
        for (back in listOf(true, false)) {
            fresh()
            val folder = folder()
            val there = if (back) on("loose.cbz") else File(File(output, OutputLocation.FOLDER).apply { mkdirs() }, "loose.cbz")
            there.writeBytes(zipBytes(listOf("9.jpg" to jpeg(9))))
            // Told apart here, both would stay.
            assumeTrue(File(there.parentFile, "LOOSE.cbz").exists())
            val path = if (back) "$SHELF/loose.cbz" else there.path
            val old = refOf(path)
            library.setFavorite(old, true)
            val plan = plan(folder).let { it.copy(replace = true, over = FileSpaces.of(path).stat(path.replace("loose.cbz", it.name))) }
            OpenBooks.opened(path)
            try {
                pack(plan, back = back)
            } finally {
                OpenBooks.closed(path)
            }
            assertEquals("open, it stays", listOf("9.jpg"), pagesOf(there))
            assertTrue(library.isFavorite(old.id))
            assertTrue(on("Loose").exists())
            if (back) File(output, OutputLocation.FOLDER).listFiles().orEmpty().forEach { assertTrue(it.delete()) }
            assertEquals(plan.name, File((pack(plan, back = back) as FileWork.Outcome.Done).path!!).name)
            assertHolds(there)
            assertFalse(library.isFavorite(old.id))
        }
    }

    /** The app may stop right after: the folder then still has all that is kept for it. */
    @Test
    fun aFolderStaysWhileItsDataCannotBeStored() {
        val folder = folder()
        keepFolder(folder)
        val outcome = whileNotStored(context, "library") { pack(folder) } as FileWork.Outcome.Done
        assertEquals(listOf("Loose") to emptyList<String>(), outcome.summary!!.let { it.unstored to it.originalsKept })
        assertEquals(emptyList<String>(), outcome.gone)
        assertEquals(listOf("Loose", "Loose.cbz"), names())
        assertEquals(listOf("1.jpg", "2.jpg", "3.jpg"), on("Loose").list()!!.sorted())
        assertHolds(on("Loose.cbz"))
        assertHasFoldersData(BookIds.peek(on("Loose.cbz")), "$SHELF/Loose.cbz")
    }

    /** The CBZ is told by its bytes where a rename changes its time. */
    @Test
    fun replaceWorksWhereTheServerGivesRenamedFilesANewTime() {
        val folder = folder()
        put("Loose.cbz", zipBytes(listOf("9.jpg" to jpeg(9))))
        val over = FileSpaces.of(SHELF).stat("$SHELF/Loose.cbz")
        fake.step = { what, done -> if (what.startsWith("rename") && done) File(share, what.substringAfterLast(" ").let { if ("Shelf/" in it) it else "Shelf/$it" }).setLastModified(TIME + 60_000) }
        val outcome = pack(plan(folder).copy(replace = true, over = over)) as FileWork.Outcome.Done
        assertEquals("$SHELF/Loose.cbz", outcome.path)
        assertHolds(on("Loose.cbz"))
        assertEquals(listOf("Loose.cbz"), names())
        assertEquals(emptyList<String>(), converted())
        assertTidy()
    }

    /** Packs [folder] onto the device and reads the CBZ: a favorite, read, at page 1, that bookmarked. */
    private fun packedAndRead(folder: String): BookRef {
        val path = (pack(folder, back = false) as FileWork.Outcome.Done).path!!
        val book = BookRef(BookIds.of(File(path)), path)
        library.setFavorite(book, true)
        library.setRead(book, true)
        library.addHistory(HistoryItem(path, "Loose.cbz", 1, 3, 100, book.id))
        library.addBookmark(Bookmark(path, "Loose.cbz", 1, "note", 50, book.id))
        return book
    }

    /** The same images make the same book: what was kept for it since stays. */
    @Test
    fun aFolderThatStayedPackedAgainLeavesItsCbzItsData() {
        for (replace in listOf(false, true)) {
            fresh()
            val folder = folder()
            val book = packedAndRead(folder)
            val again = pack(plan(folder).copy(replace = replace, over = DeviceSpace.stat(book.path).takeIf { replace }), back = false) as FileWork.Outcome.Done
            assertEquals(if (replace) listOf("Loose.cbz") else listOf("Loose (2).cbz", "Loose.cbz"), converted())
            assertEquals(book.id, BookIds.peek(File(again.path!!)))
            assertHasFoldersData(book.id, again.path!!)
            assertTrue(library.isRead(book.id))
        }
    }

    /** What a CBZ leaves with its ID, deleted in the app or never opened, does not keep the folder's data from the next. */
    @Test
    fun aFolderThatStayedGivesItsDataToTheNextCbz() {
        val leftovers = listOf<Pair<String, (String, BookRef?) -> Unit>>(
            "nothing" to { _, _ -> },
            "the folder's layout" to { folder, cbz -> if (cbz == null) library.setFolderLayout(folder, FolderLayout.Direction(ReaderLayout.DIR_RTL)) },
            "a read mark" to { _, cbz -> cbz?.let { library.setRead(it, true) } },
            "a hidden page" to { _, cbz -> cbz?.let { library.setHiddenPages(it, setOf(2), 3) } }
        )
        for ((what, leave) in leftovers) for (deleted in listOf(true, false)) {
            fresh()
            val folder = folder()
            leave(folder, null)
            val path = (pack(folder, back = false) as FileWork.Outcome.Done).path!!
            val book = BookRef(BookIds.of(File(path)), path)
            leave(folder, book)
            if (deleted) assertTrue(jobs.delete(listOf(FileClipboard.Item(path, false)), jobs.look(listOf(path)), Heard()) is FileWork.Outcome.Done)
            val image = keepFolder(folder)
            val again = (pack(folder, back = false) as FileWork.Outcome.Done).path!!
            assertEquals("$what, deleted $deleted", if (deleted) listOf("Loose.cbz") else listOf("Loose (2).cbz", "Loose.cbz"), converted())
            assertEquals(book.id, BookIds.peek(File(again)))
            assertTrue("$what, deleted $deleted", library.isFavorite(book.id))
            assertHasFoldersData(book.id, again)
            assertEquals(what == "a read mark", library.isRead(book.id))
            assertEquals(if (what == "a hidden page") setOf(2) else emptySet<Int>(), library.hiddenPages(book.id))
            assertTrue(library.isFavoriteFolder(folder))
            assertEquals(listOf("note"), library.bookmarksFor(image).map { it.note })
        }
    }

    @Test
    fun aFolderPackedAgainAndWrittenBackAddsItsDataToItsCbzs() {
        val folder = folder()
        val book = packedAndRead(folder)
        val image = refOf("$folder/3.jpg")
        library.addBookmark(Bookmark(image.path, "3.jpg", 0, "third", 60, image.id))
        val cbz = (pack(folder) as FileWork.Outcome.Done).path!!
        assertEquals(book.id, BookIds.peek(on("Loose.cbz")))
        assertFalse(on("Loose").exists())
        assertTrue(library.isFavorite(book.id))
        assertTrue(library.isRead(book.id))
        assertEquals(1, library.historyFor(book.id)!!.page)
        assertEquals(cbz, library.historyFor(book.id)!!.path)
        assertEquals(setOf(1 to "note", 2 to "third"), library.bookmarksFor(book.id).map { it.page to it.note }.toSet())
    }

    @Test
    fun onTheDeviceANameTakenIsReplacedOrKeepsBoth() {
        val folder = folder()
        val there = File(output, OutputLocation.FOLDER).apply { mkdirs() }.let { File(it, "Loose.cbz") }.apply { writeBytes(byteArrayOf(5)) }
        assertEquals(File(there.parentFile, "Loose (2).cbz").path, (pack(folder, back = false) as FileWork.Outcome.Done).path)
        assertArrayEquals(byteArrayOf(5), there.readBytes())
        val over = DeviceSpace.stat(there.path)
        assertEquals(there.path, (pack(plan(folder).copy(replace = true, over = over), back = false) as FileWork.Outcome.Done).path)
        assertHolds(there)
        // No longer what was chosen to go.
        there.writeBytes(byteArrayOf(6))
        assertEquals(File(there.parentFile, "Loose (3).cbz").path, (pack(plan(folder).copy(replace = true, over = over), back = false) as FileWork.Outcome.Done).path)
        assertArrayEquals(byteArrayOf(6), there.readBytes())
    }

    @Test
    fun namesTooLongForTheDeviceArePackedOnTheirShare() {
        val folder = folder()
        // 255 bytes at most here, where a share counts letters.
        val long = "あ".repeat(70) + ".jpg"
        put("Loose/$long", jpeg(4))
        pack(folder) as FileWork.Outcome.Done
        assertEquals(listOf("1.jpg", "2.jpg", "3.jpg", long), pagesOf(on("Loose.cbz")))
    }

    // ------------------------------------------------------------------ refusals and failures

    /** Known by an empty file made there, before an image is fetched. */
    @Test
    fun aShareThatWouldNotTakeItIsKnownBeforeTheFetch() {
        val folder = folder()
        val opened = ArrayList<String>()
        fun refused(set: () -> Unit): Throwable {
            set()
            opened.clear()
            fake.step = { what, _ -> if (what.startsWith("open")) opened += what }
            return (pack(folder) as FileWork.Outcome.Failed).error.also { assertEquals(emptyList<String>(), opened) }
        }
        assertEquals(RemoteException.Reason.DENIED, (refused { fake.readOnly = true } as RemoteException).reason)
        assertEquals(ChangeRefused.Why.NO_DELETE, (refused { fake.readOnly = false; fake.refuses[Change.DELETE] = ChangeRefused.Why.READ_ONLY } as ChangeRefused).why)
        assertEquals(ChangeRefused.Why.FULL, (refused { fake.refuses.clear(); fake.space = 10L to 100L } as ChangeRefused).why)
        assertEquals(3, on("Loose").list()!!.size)
        // Where nothing goes there, none of it matters.
        fake.readOnly = true
        assertEquals(1, (pack(folder, back = false) as FileWork.Outcome.Done).count)
    }

    @Test
    fun aShareThatDoesNotListTheFolderSaysWhy() {
        val folder = folder()
        val chosen = jobs.look(listOf(folder)).also { it.get() }
        fake.step = { what, _ -> if (what == "list Shelf/Loose") throw RemoteException(RemoteException.Reason.DENIED) }
        val outcome = jobs.pack(listOf(plan(folder)), false, chosen, Heard(), writeBack = setOf("s1")) as FileWork.Outcome.Failed
        assertEquals(RemoteException.Reason.DENIED, (outcome.error as RemoteException).reason)
    }

    @Test
    fun anUploadCutOffKeepsTheCbzOnTheDeviceAndTheFolderWhole() {
        val folder = folder()
        val other = folder("Other")
        val image = keepFolder(folder)
        fake.step = { what, done ->
            if (what.startsWith("write Shelf/~Loose.cbz") && !done) {
                fake.offline = true
                throw RemoteException(RemoteException.Reason.UNREACHABLE)
            }
        }
        val outcome = pack(plan(folder), plan(other)) as FileWork.Outcome.Failed
        assertEquals(RemoteException.Reason.UNREACHABLE, (outcome.error as RemoteException).reason)
        assertEquals(0, outcome.done)
        assertEquals(1, outcome.summary!!.onDevice!!.instead)
        assertHolds(File(output, "${OutputLocation.FOLDER}/Loose.cbz"))
        assertEquals(listOf("Loose.cbz"), converted())
        assertEquals(3, on("Loose").list()!!.size)
        assertTrue(library.isFavoriteFolder(folder))
        assertTrue(library.hasData(image))
        fake.offline = false
        fake.step = { _, _ -> }
        clock += Remotes.QUIET_MS
        listed()
        assertEquals(listOf("Loose", "Other"), names())
        assertTidy()
    }

    @Test
    fun anImageOpenInTheReaderLeavesTheFolderUnfetched() {
        val folder = folder()
        val opened = ArrayList<String>()
        fake.step = { what, _ -> if (what.startsWith("open") || WRITES.any(what::startsWith)) opened += what }
        OpenBooks.opened("$folder/1.jpg")
        try {
            assertEquals(ChangeRefused.Why.IN_READER, ((pack(folder) as FileWork.Outcome.Failed).error as ChangeRefused).why)
        } finally {
            OpenBooks.closed("$folder/1.jpg")
        }
        assertEquals(emptyList<String>(), opened)
        assertEquals(listOf("Loose"), names())
    }

    @Test
    fun canceledInEachPhaseTheFolderIsAsItWas() {
        for (phase in listOf("open Shelf/Loose/2.jpg", "write Shelf/~Loose.cbz", "open Shelf/~Loose.cbz")) {
            fresh()
            val folder = folder()
            val heard = Heard()
            fake.step = { what, _ -> if (what == phase) heard.on = false }
            assertTrue(phase, pack(folder, p = heard) is FileWork.Outcome.Canceled)
            assertEquals(phase, listOf("Loose"), names())
            assertEquals(3, on("Loose").list()!!.size)
            assertEquals(emptyList<String>(), converted())
            assertTidy()
        }
        // Once the CBZ is in place, the folder's deletion runs to its end.
        fresh()
        val folder = folder()
        val heard = Heard()
        fake.step = { what, _ -> if (what == "remove Shelf/Loose/1.jpg") heard.on = false }
        assertEquals(1, (pack(folder, p = heard) as FileWork.Outcome.Done).count)
        assertEquals(listOf("Loose.cbz"), names())
    }

    @Test
    fun progressGrowsFromFetchToUpload() {
        val folder = folder()
        val heard = Heard()
        pack(folder, p = heard)
        val done = heard.reports.map { it.first }
        assertEquals(done.sorted(), done)
        assertEquals(3L * jpeg(1).size, done.last())
        assertTrue("$done", done.distinct().size > 4)
    }

    @Test
    fun aSharesSpeedsAreLearnedApartFromTheDevicesAndABooks() {
        pack(folder())
        val rates = ConvertRates.get(context).encode().lines().map { it.substringBefore('=') }
        assertEquals(listOf("read/share:s1/folder", "write/share:s1/upload"), rates.filter { "share:" in it }.sorted())
    }

    /** The app's own clients, each against a server of its kind in this process. */
    @Test
    fun overWebDavAndSmbAlike() {
        val dav = { FakeDavServer(share).let { it to it.share("s1") } }
        val smb = {
            FakeSmbServer(listOf(FakeSmbServer.SMB_2_1), sessions = { FakeSmbServer.Answer() }, files = FakeSmbFiles(share))
                .let { it to Share("s1", "Share A", SharePath("127.0.0.1", it.port, "books", ""), "user", "secret") }
        }
        for (serve in listOf<() -> Pair<AutoCloseable, Share>>(dav, smb)) for (back in listOf(true, false)) {
            fresh()
            val folder = oddFolder()
            val (server, at) = serve()
            server.use {
                Remotes.serve(listOf(at)) { if (it.path is SharePath) SmbFs(it) else DavFs(it) }
                keepFolder(folder)
                val outcome = pack(plan(folder).copy(unusual = unusual), back = back)
                assertTrue("${at.kind}: $outcome", outcome is FileWork.Outcome.Done)
                val made = if (back) on("Loose.cbz") else File(output, "${OutputLocation.FOLDER}/Loose.cbz")
                assertEquals("${at.kind}", listOf(if (back) "Loose.cbz" else "Loose"), names())
                assertHolds(made)
                assertHasFoldersData(BookIds.peek(made), if (back) "$SHELF/Loose.cbz" else made.path)
                // As its newest image, where the server lets a time be set.
                if (!back || at.path is SharePath) assertEquals(TIME, made.lastModified())
                assertTidy()
            }
        }
    }

    /** As of a file the server may not read: the CBZ would lack it without a word. */
    @Test
    fun aFolderItsWebDavServerListsInPartIsNotPacked() {
        for (back in listOf(true, false)) for (inside in listOf(false, true)) {
            fresh()
            val folder = folder()
            put("Loose/.extra/4.jpg".also { on("Loose/.extra").mkdirs() }, jpeg(4))
            FakeDavServer(share).use { server ->
                Remotes.serve(listOf(server.share("s1"))) { DavFs(it) }
                server.unread[if (inside) "4.jpg" else "2.jpg"] = 403
                val failed = pack(plan(folder).copy(unusual = listOf(".extra"), unusualToo = true), back = back) as FileWork.Outcome.Failed
                assertEquals(FileProblem.Kind.NOT_READ to if (inside) "4.jpg" else "2.jpg", (failed.error as FileProblem).let { it.kind to it.name })
                assertEquals(listOf("Loose"), names())
                assertEquals(emptyList<String>(), converted())
                server.unread.clear()
                assertTrue(pack(plan(folder).copy(unusual = listOf(".extra"), unusualToo = true), back = back) is FileWork.Outcome.Done)
            }
        }
    }

    // ------------------------------------------------------------------ the app stopping, the share lost

    /** Fails unless every image is whole in the folder, or in a whole CBZ on the share; and unless nothing hidden is left once [settled]. */
    private fun assertNothingLost(where: String, settled: Boolean) {
        val cbz = on("Loose.cbz").takeIf { it.isFile }
        val left = on("Loose").list().orEmpty().sorted()
        if (cbz != null) assertHolds(cbz) else assertEquals("$where: ${names()}", listOf("1.jpg", "2.jpg", "3.jpg"), left)
        for (n in left) assertArrayEquals("$where: $n", jpeg(n.substringBefore('.').toInt()), on("Loose/$n").readBytes())
        if (settled) assertEquals(where, listOfNotNull("Loose".takeIf { on("Loose").exists() }, cbz?.name), names())
    }

    @Test
    fun theAppStoppingAtAnyStepLosesNoImage() {
        var stops = 0
        for (done in listOf(false, true)) {
            var at = 0
            while (true) {
                fresh()
                val folder = folder()
                keepFolder(folder)
                val where = "step $at, done $done"
                if (!stoppedAt(at, done) { pack(folder) }) break
                stops++
                assertNothingLost(where, settled = false)
                jobs.recover()
                listed()
                assertNothingLost(where, settled = true)
                // What was kept is with the folder, or with the CBZ.
                assertTrue(where, library.isFavoriteFolder(folder) || on("Loose.cbz").isFile && library.isFavorite(BookIds.peek(on("Loose.cbz"))))
                at++
            }
        }
        assertTrue("$stops stops", stops > 25)
    }

    @Test
    fun theShareLostAtAnyStepLosesNoImage() {
        var losses = 0
        for (forGood in listOf(false, true)) for (after in listOf(false, true)) {
            var at = 0
            while (true) {
                fresh()
                val folder = folder()
                if (!losing(at, after, forGood) { pack(folder) }) break
                losses++
                fake.offline = false
                clock += Remotes.QUIET_MS
                listed()
                assertNothingLost("step $at, after $after, for good $forGood", settled = true)
                at++
            }
        }
        assertTrue("$losses losses", losses > 50)
    }

    private companion object {
        const val TIME = 1_600_000_000_000L
    }
}
