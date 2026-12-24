package minty.emanata.compact

import minty.emanata.net.RemoteFile
import minty.emanata.net.RemoteStat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Pack takes a folder holding images only, OS litter aside; anything else says why not. */
class PackFoldersTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun files(vararg names: String) = names.map { PackFolders.Child(it) }

    private fun folder(name: String) = PackFolders.Child(name, dir = true)

    @Test
    fun imagesAloneArePackable() {
        assertNull(PackFolders.why(files("01.jpg", "02.png", "03.webp", "04.jxl")))
    }

    @Test
    fun osLitterIsIgnored() {
        assertNull(PackFolders.why(files("01.jpg", "Thumbs.db", "desktop.ini", ".DS_Store", "._01.jpg", ".nomedia")))
        assertTrue(PackFolders.isJunk("ehthumbs.db"))
    }

    @Test
    fun aFolderInsideBlocksIt() {
        assertEquals(PackFolders.Why.SUBFOLDERS, PackFolders.why(files("01.jpg") + folder("Extras")))
        assertEquals(PackFolders.Why.SUBFOLDERS, PackFolders.why(files("01.jpg") + folder("...Extras")))
    }

    @Test
    fun litterFoldersAreIgnored() {
        assertNull(PackFolders.why(files("01.jpg") + folder("__MACOSX") + folder(".thumbnails")))
        assertEquals(PackFolders.Why.NO_IMAGES, PackFolders.why(listOf(folder("__MACOSX"))))
        val dir = tmp.newFolder("Mac")
        File(dir, "1.jpg").writeBytes(byteArrayOf(1))
        File(dir, "__MACOSX").mkdirs()
        assertEquals(listOf("1.jpg"), PackFolders.of(dir).images.map { it.name })
    }

    @Test
    fun synologysThumbnailFolderIsLitterOneNamedMuchLikeItIsNot() {
        for (name in listOf("@eaDir", "@eadir", "@EADIR")) {
            assertNull(name, PackFolders.why(files("01.jpg") + folder(name)))
            assertFalse(name, PackFolders.isUnusual(folder(name)))
            assertEquals(name, PackFolders.Why.NO_IMAGES, PackFolders.why(listOf(folder(name))))
        }
        for (name in listOf("eaDir", "My @eaDir", "@eaDir 2")) assertEquals(name, PackFolders.Why.SUBFOLDERS, PackFolders.why(files("01.jpg") + folder(name)))
    }

    @Test
    fun anotherFileBlocksIt() {
        assertEquals(PackFolders.Why.OTHER_FILES, PackFolders.why(files("01.jpg", "notes.txt")))
        assertEquals(PackFolders.Why.OTHER_FILES, PackFolders.why(files("01.jpg", "Book.cbz")))
    }

    @Test
    fun comicInfoGoesAlongAsAnExtra() {
        assertNull(PackFolders.why(files("01.jpg", "ComicInfo.xml")))
        assertNull(PackFolders.why(files("01.jpg", "comicinfo.XML")))
        assertEquals(PackFolders.Why.NO_IMAGES, PackFolders.why(files("ComicInfo.xml")))
        val dir = tmp.newFolder("Info")
        for (n in listOf("2.jpg", "1.jpg", "ComicInfo.xml")) File(dir, n).writeBytes(byteArrayOf(1))
        val contents = PackFolders.of(dir)
        assertEquals(listOf("1.jpg", "2.jpg"), contents.images.map { it.name })
        assertEquals(listOf("ComicInfo.xml"), contents.extras.map { it.name })
        assertEquals(listOf("1.jpg", "2.jpg", "ComicInfo.xml"), contents.packed(dir, unusualToo = false).map { it.name })
    }

    @Test
    fun comicRacksComicBookXmlGoesAlongAsAnExtra() {
        assertNull(PackFolders.why(files("01.jpg", "ComicBook.xml")))
        assertNull(PackFolders.why(files("01.jpg", "comicbook.XML", "ComicInfo.xml")))
        assertEquals(PackFolders.Why.NO_IMAGES, PackFolders.why(files("ComicBook.xml")))
        assertEquals(PackFolders.Why.OTHER_FILES, PackFolders.why(files("01.jpg", "ComicBook.xml.bak")))
        val dir = tmp.newFolder("Rack")
        for (n in listOf("1.jpg", "ComicBook.xml", "ComicInfo.xml")) File(dir, n).writeBytes(byteArrayOf(1))
        assertEquals(listOf("ComicBook.xml", "ComicInfo.xml"), PackFolders.of(dir).extras.map { it.name })
    }

    @Test
    fun dotFilesDotFoldersAndEmptyFilesAreUnusualNeverPages() {
        assertTrue(PackFolders.isUnusual(PackFolders.Child(".cover.jpg")))
        assertTrue(PackFolders.isUnusual(PackFolders.Child(".notes.txt")))
        assertTrue(PackFolders.isUnusual(PackFolders.Child("05.jpg", size = 0)))
        assertTrue(PackFolders.isUnusual(PackFolders.Child("empty.txt", size = 0)))
        assertTrue(PackFolders.isUnusual(folder(".thumbnails")))
        // OS litter stays litter; an ellipsis is not a dot.
        assertFalse(PackFolders.isUnusual(PackFolders.Child(".DS_Store")))
        assertFalse(PackFolders.isUnusual(PackFolders.Child("...more.jpg")))
        assertFalse(PackFolders.isUnusual(folder("__MACOSX")))
        // They never block, nor count as images.
        assertNull(PackFolders.why(files("01.jpg", ".notes.txt") + PackFolders.Child("empty.txt", size = 0)))
        assertEquals(PackFolders.Why.NO_IMAGES, PackFolders.why(files(".cover.jpg") + PackFolders.Child("01.jpg", size = 0)))
        val dir = tmp.newFolder("Odd")
        File(dir, "1.jpg").writeBytes(byteArrayOf(1))
        File(dir, "2.jpg").writeBytes(ByteArray(0))
        File(dir, ".cover.jpg").writeBytes(byteArrayOf(1))
        File(dir, ".cache/a").mkdirs()
        File(dir, ".cache/a/x.bin").writeBytes(byteArrayOf(1))
        val contents = PackFolders.of(dir)
        assertEquals(listOf("1.jpg"), contents.images.map { it.name })
        assertEquals(listOf(".cache", ".cover.jpg", "2.jpg"), contents.unusual.map { it.name })
        assertEquals(listOf("1.jpg"), contents.packed(dir, unusualToo = false).map { PackFolders.pathIn(dir, it) })
        assertEquals(listOf(".cache/a/x.bin", ".cover.jpg", "1.jpg", "2.jpg"), contents.packed(dir, unusualToo = true).map { PackFolders.pathIn(dir, it) })
        val reader = FolderReader(contents.packed(dir, unusualToo = true), dir)
        assertEquals(".cache/a/x.bin", reader.entries[0].path)
    }

    /** Some servers tell no sizes: an image there is not taken for an empty file. */
    @Test
    fun anImageOfUnknownSizeIsAnImage() {
        fun file(name: String, size: Long) = RemoteFile("/net/s1/Loose/$name", RemoteStat(name, isDirectory = false, size = size, modified = 0, created = 0))
        val contents = PackFolders.of(listOf(file("2.jpg", -1), file("1.jpg", 0)))
        assertEquals(listOf("2.jpg"), contents.images.map { it.name })
        assertEquals(listOf("1.jpg"), contents.unusual.map { it.name })
        assertEquals("a/2.jpg", PackFolders.pathIn(File("/net/s1/Loose"), file("a/2.jpg", 1)))
    }

    @Test
    fun aLinkedFolderIsInTheWayWhateverItsName() {
        for (name in listOf(".thumbnails", "__MACOSX", "@eaDir")) {
            assertEquals(PackFolders.Why.SUBFOLDERS, PackFolders.why(files("01.jpg") + PackFolders.Child(name, dir = true, link = true)))
        }
    }

    @Test
    fun litterAloneIsNoImages() {
        assertEquals(PackFolders.Why.NO_IMAGES, PackFolders.why(files("Thumbs.db")))
        assertEquals(PackFolders.Why.NO_IMAGES, PackFolders.why(emptyList()))
    }

    @Test
    fun aFolderListsItsImagesInNaturalOrderWithoutLitter() {
        val dir = tmp.newFolder("Loose")
        for (n in listOf("10.jpg", "2.jpg", "1.png", "Thumbs.db")) File(dir, n).writeBytes(byteArrayOf(1, 2, 3))
        val contents = PackFolders.of(dir)
        assertNull(contents.why)
        assertEquals(listOf("1.png", "2.jpg", "10.jpg"), contents.images.map { it.name })
        val reader = FolderReader(contents.images)
        assertEquals(listOf("1.png", "2.jpg", "10.jpg"), reader.entries.map { it.path })
        assertEquals(File(dir, "2.jpg"), reader.looseFile(reader.entries[1]))
        assertEquals(3, reader.read(reader.entries[2]) { it.readBytes() }.size)
    }

    @Test
    fun theFirstFolderThatCannotBeTakenIsNamed() {
        val good = tmp.newFolder("Good").also { File(it, "1.jpg").writeBytes(byteArrayOf(1)) }
        val bad = tmp.newFolder("Bad").also { File(it, "1.jpg").writeBytes(byteArrayOf(1)); File(it, "notes.txt").writeText("x") }
        assertNull(PackFolders.firstBlocked(listOf(good)))
        assertEquals(bad to PackFolders.Why.OTHER_FILES, PackFolders.firstBlocked(listOf(good, bad)))
        assertEquals(PackFolders.Why.UNREADABLE, PackFolders.of(File(tmp.root, "none")).why)
    }
}
