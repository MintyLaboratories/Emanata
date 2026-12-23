package minty.emanata.catalog

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.Prefs
import minty.emanata.data.StorageRoot
import minty.emanata.data.StorageRoots
import minty.emanata.util.FileUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Where downloaded books go, and under what names. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CatalogDownloadsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun namesAreOnesAnyStorageTakes() {
        for ((name, made) in listOf(
            "Book: One? *.cbz" to "Book_ One_ _.cbz", "A/B\\C.pdf" to "A_B_C.pdf", "Vol. 1..." to "Vol. 1", "Vol. 1. .cbz" to "Vol. 1.cbz", " .hidden.cbz" to "hidden.cbz",
            "~x.cbr" to "x.cbr", "a\nb<c>|\"d\".cbz" to "a_b_c___d_.cbz", "???" to "___", ".." to "Book", "" to "Book", " .cbz" to "cbz", "ワンピース.cbz" to "ワンピース.cbz"
        )) assertEquals(name, made, FileUtils.portableName(name))
    }

    @Test
    fun aLongNameIsCutBeforeItsEnding() {
        val made = FileUtils.portableName("本".repeat(300) + ".cbz")
        assertTrue(made.endsWith("本.cbz"))
        assertEquals(199, made.toByteArray().size)
        val emoji = FileUtils.portableName("\uD83D\uDCDA".repeat(100))
        assertEquals(200, emoji.toByteArray().size)
        assertFalse(emoji.last().isHighSurrogate())
    }

    @Test
    fun booksThatBelongTogetherGetTheirOwnFolder() {
        val top = File("top")
        val books = listOf("a.cbz", "b.cbz").map { CatalogBook(it, it, it) }
        fun of(count: Int, follows: Follows, whole: Boolean = true) = CatalogDownloads.folderOf(top, CatalogFolder("f", "Series: A", books.take(count), follows, whole))
        assertEquals(File(top, "Series_ A"), of(2, Follows.BY_NAME))
        assertEquals(File(top, "Series_ A"), of(2, Follows.AS_LISTED))
        assertEquals("one book", top, of(1, Follows.BY_NAME))
        assertEquals("one of more", File(top, "Series_ A"), of(1, Follows.AS_LISTED, whole = false))
        assertEquals("unrelated books", top, of(2, Follows.NOTHING))
        assertEquals(top, CatalogDownloads.folderOf(top, null))
    }

    @Test
    fun theyGoToTheDevicesLocationUnderANameOfTheirOwn() {
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        val device = tmp.newFolder("device")
        assertEquals(File(device, "!Downloaded"), CatalogDownloads.top(prefs, device))
        val comics = File(device, "Comics").apply { mkdirs() }
        prefs.setLocationStart(device.path, comics.path)
        assertEquals(File(comics, "!Downloaded"), CatalogDownloads.top(prefs, device))
        val roots = StorageRoots.withOutput(
            StorageRoots.withOutput(listOf(StorageRoot(device.path, "Device", StorageRoot.Kind.DEVICE)), File(comics, "!Converted").path, "Converted"),
            File(comics, "!Downloaded").path, "Downloaded"
        )
        assertEquals(listOf("Converted", "Downloaded"), listOf("!Converted", "!Downloaded").map { StorageRoot.folderName(File(comics, it).path, roots) })
    }

    @Test
    fun aBookIsDownloadedOnceAtATime() {
        assertTrue(CatalogDownloads.begin("/net/x/f/a"))
        assertFalse(CatalogDownloads.begin("/net/x/f/a"))
        CatalogDownloads.end("/net/x/f/a")
        assertTrue(CatalogDownloads.begin("/net/x/f/a"))
        CatalogDownloads.end("/net/x/f/a")
    }
}
