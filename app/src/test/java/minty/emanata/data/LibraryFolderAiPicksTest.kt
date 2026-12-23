package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.ModelCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A folder's own AI models, step by step, and its turned-down suggestions: kept by path, moved and forgotten with it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryFolderAiPicksTest {

    private lateinit var library: Library

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
    }

    private val series = "/books/series"
    private val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first().id
    private val picks = AiPicks(mapOf(AiStep.ARTIFACTS to cleanup, AiStep.UPSCALE to null))

    @Test
    fun onlyTheStepsPickedAreKeptNoneAmongThem() {
        assertNull(library.folderAiPicks(series))
        library.setFolderAiPicks(series, picks)
        val got = library.folderAiPicks(series)!!
        assertEquals("descreen is not picked, upscale is none", picks, got)
        assertFalse(AiStep.DESCREEN in got.ids)
        assertTrue(AiStep.UPSCALE in got.ids)
        assertNull("folders above keep nothing", library.folderAiPicks("/books"))
        assertNull("nor folders inside", library.folderAiPicks("$series/extras"))
        library.setFolderAiPicks(series, AiPicks())
        assertEquals("its own, nothing picked yet", AiPicks(), library.folderAiPicks(series))
        library.setFolderAiPicks(series, null)
        assertNull(library.folderAiPicks(series))
    }

    @Test
    fun aFoldersPicksAndTurnedDownSuggestionsFollowItsMoveAndGoWithIt() {
        library.setFolderAiPicks(series, picks)
        library.setAiSuggestDeclined(series, true)
        library.replacePath(series, "/books/renamed")
        assertNull(library.folderAiPicks(series))
        assertFalse(library.aiSuggestDeclined(series))
        assertEquals(picks, library.folderAiPicks("/books/renamed"))
        assertTrue(library.aiSuggestDeclined("/books/renamed"))
        library.removePathsUnder("/books/renamed")
        assertNull(library.folderAiPicks("/books/renamed"))
        assertFalse(library.aiSuggestDeclined("/books/renamed"))
    }

    @Test
    fun suggestionsAreTurnedDownFolderByFolder() {
        assertFalse(library.aiSuggestDeclined(series))
        library.setAiSuggestDeclined(series, true)
        assertTrue(library.aiSuggestDeclined(series))
        assertFalse(library.aiSuggestDeclined("/books"))
        library.setAiSuggestDeclined(series, false)
        assertFalse(library.aiSuggestDeclined(series))
    }

    @Test
    fun bothSurviveABackupAndGoWithLibraryData() {
        library.setFolderAiPicks(series, picks)
        library.setAiSuggestDeclined(series, true)
        val backup = library.exportAll()
        library.clearLibraryData()
        assertNull(library.folderAiPicks(series))
        assertFalse(library.aiSuggestDeclined(series))
        library.importAll(backup)
        assertEquals(picks, library.folderAiPicks(series))
        assertTrue(library.aiSuggestDeclined(series))
    }

    @Test
    fun whatPausesWithAiProcessingIsEveryFoldersAndTheBooksThatTookOneOver() {
        val a = BookRef(BookId(0xa), "$series/a.cbz")
        val b = BookRef(BookId(0xb), "$series/b.cbz")
        library.setAiPicks(a, AiPicks.NONE)
        assertEquals(emptyList<AiPicks>(), library.pausingAiPicks())
        library.setAiPicks(b, picks.copy(pauses = true))
        library.setFolderAiPicks(series, AiPicks())
        assertEquals(listOf(AiPicks(), picks.copy(pauses = true)), library.pausingAiPicks())
    }
}
