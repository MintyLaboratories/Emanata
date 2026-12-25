package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A folder keeps a direction alone or a frozen layout. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FolderLayoutTest {

    private val defaults = ReaderLayout(fit = "width", autoCrop = true, spacing = 8)

    private val column = ReaderLayout("continuous", "ttb", "width")

    private val frozen = ReaderLayout("paged", "rtl", "height", TwoPage.LANDSCAPE, autoCrop = false, spacing = 12)

    @Test
    fun aDirectionOverridesOnlyTheDirection() {
        assertEquals(defaults.copy(dir = "rtl"), FolderLayout.Direction("rtl").over(defaults))
    }

    @Test
    fun aFrozenLayoutIgnoresTheDefaults() {
        assertEquals(frozen, FolderLayout.Frozen(frozen).over(defaults))
        assertEquals("rtl", FolderLayout.Frozen(frozen).dir)
    }

    @Test
    fun aFrozenLayoutWithoutAChosenDirectionTakesTheDefaultOne() {
        val unchosen = FolderLayout.Frozen(frozen, dirChosen = false)
        assertEquals(frozen.copy(dir = defaults.dir), unchosen.over(defaults))
        assertFalse(unchosen.dirChosen)
    }

    @Test
    fun aFolderKeptContinuousReadsTopToBottomWhateverTheDefault() {
        val strip = FolderLayout.Frozen(frozen, dirChosen = false).withMode("continuous")
        assertEquals("ttb", strip.over(defaults).dir)
        assertTrue(strip.dirSettled)
        assertFalse(strip.dirChosen)
        // Paged again, detection and the default decide.
        assertFalse(strip.withMode("paged").dirSettled)
        assertEquals("ltr", strip.withMode("paged").over(defaults).dir)
    }

    @Test
    fun aFolderKeptPagedTakesTheDefaultDirectionFromBeforeContinuous() {
        val unchosen = FolderLayout.Frozen(frozen, dirChosen = false)
        assertEquals("rtl", unchosen.over(defaults.withDir("rtl").withMode("continuous")).dir)
        assertEquals("ttb", unchosen.over(defaults.withDir("ttb").withMode("continuous")).dir)
    }

    @Test
    fun aDirectionTurnedByContinuousIsBackWhileTheDefaultPages() {
        val turned = FolderLayout.Direction("rtl").withMode("continuous")
        assertEquals(FolderLayout.Direction("ttb", pagedDir = "rtl"), turned)
        assertEquals("ttb", turned.over(defaults.withMode("continuous")).dir)
        assertEquals("rtl", turned.over(defaults).dir)
        assertEquals(FolderLayout.Direction("rtl"), turned.withMode("paged"))
        assertEquals(FolderLayout.Direction("ttb"), FolderLayout.Direction("ttb").withMode("continuous").withMode("paged"))
        assertEquals(turned, FolderLayout.Frozen(frozen.withMode("continuous")).thawed())
    }

    @Test
    fun leftOrRightStoredWithContinuousReadsAsTheDirectionFromBefore() {
        val stored = FolderLayout.decode(JSONObject("""{"all":true,"mode":"continuous","dir":"rtl"}"""))
        assertEquals(FolderLayout.Frozen(ReaderLayout(dir = "rtl").withMode("continuous")), stored)
    }

    @Test
    fun thawingKeepsOnlyAChosenDirection() {
        assertEquals(FolderLayout.Direction("rtl"), FolderLayout.Frozen(frozen).thawed())
        assertNull(FolderLayout.Frozen(frozen, dirChosen = false).thawed())
    }

    @Test
    fun bothFormsReadBackAsWritten() {
        val forms = listOf(
            FolderLayout.Direction("rtl"), FolderLayout.Direction("ltr"), FolderLayout.Direction("ttb"),
            FolderLayout.Frozen(frozen), FolderLayout.Frozen(frozen, false), FolderLayout.Frozen(column),
            FolderLayout.Direction("ttb", pagedDir = "rtl"), FolderLayout.Frozen(frozen.withMode("continuous"))
        )
        for (layout in forms) {
            val stored = JSONObject(layout.encode().toString())
            assertEquals(layout, FolderLayout.decode(stored))
        }
    }

    @Test
    fun oddValuesFallBack() {
        assertEquals(FolderLayout.Direction("ltr"), FolderLayout.decode(JSONObject("""{"dir":"sideways"}""")))
        val odd = FolderLayout.decode(JSONObject("""{"all":true,"mode":"sideways","dir":"rtl","two":"maybe","gap":400}"""))
        assertEquals(FolderLayout.Frozen(ReaderLayout("paged", "rtl", "screen", TwoPage.OFF, false, Prefs.PAGE_SPACING_MAX)), odd)
    }

    @Test
    fun theLibraryKeepsFolderLayoutsAndTheirDirections() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        val library = Library(context)
        library.setFolderLayout("/a", FolderLayout.Direction("rtl"))
        library.setFolderLayout("/c", FolderLayout.Frozen(frozen))
        library.setFolderLayout("/e", FolderLayout.Frozen(ReaderLayout("continuous", "ttb", "width")))
        assertEquals(FolderLayout.Direction("rtl"), library.folderLayout("/a"))
        assertEquals(FolderLayout.Frozen(frozen), library.folderLayout("/c"))
        library.setFolderLayout("/f", FolderLayout.Direction("ttb", pagedDir = "rtl"))
        library.setFolderLayout("/g", FolderLayout.Frozen(column, dirChosen = false))
        val paged = library.folderDirections("paged")
        assertEquals(ReadingDirection.TTB, paged["/e"])
        assertEquals(ReadingDirection.RTL, paged["/a"])
        assertEquals(ReadingDirection.RTL, paged["/f"])
        assertEquals(ReadingDirection.TTB, library.folderDirections("continuous")["/f"])
        assertEquals("continuous reads top to bottom", ReadingDirection.TTB, paged["/g"])
        library.setFolderLayout("/d", FolderLayout.Frozen(frozen, dirChosen = false))
        assertFalse("/d" in library.folderDirections("paged"))
        library.setFolderLayout("/a", null)
        assertNull(library.folderLayout("/a"))
    }
}
