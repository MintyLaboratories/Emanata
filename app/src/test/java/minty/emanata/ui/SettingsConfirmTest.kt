package minty.emanata.ui

import minty.emanata.data.AskedWrites
import minty.emanata.data.BookRef
import minty.emanata.data.BookId
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.content.res.Configuration
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Bookmark
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.reader.Adjustments
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import minty.emanata.testing.whileOnItsWay
import minty.emanata.testing.withIoBusy
import minty.emanata.util.Locales
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.util.Locale
import java.io.File

/** Every Clear / Reset in Settings asks first and acts only when confirmed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsConfirmTest {

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        library = Library(context)
        prefs = Prefs(context)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The settings screen opened last. */
    private lateinit var controller: ActivityController<SettingsActivity>

    /** Taps [key] on a fresh settings screen and returns the dialog it opened. */
    private fun tap(key: String): AlertDialog {
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        idle()
        val fragment = activity.supportFragmentManager
            .findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        val pref = fragment.findPreference<Preference>(key)!!
        pref.onPreferenceClickListener!!.onPreferenceClick(pref)
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        return dialog
    }

    private fun AlertDialog.message() = (findViewById<TextView>(R.id.dialog_message) ?: findViewById(android.R.id.message)!!).text.toString()

    private fun AlertDialog.press(which: Int) {
        getButton(which).performClick()
        idle()
    }

    /** A book as the library keeps it. */
    private val one = BookRef(BookId(1), "/books/attic/one.cbz")

    private fun addHistory() =
        library.addHistory(HistoryItem(one.path, "one.cbz", 7, 20, 1L, one.id))

    @Test
    fun clearHistoryWaitsForConfirmation() {
        addHistory()
        tap("pref_clear_history").press(DialogInterface.BUTTON_NEGATIVE)
        assertEquals(1, library.history().size)
        tap("pref_clear_history").press(DialogInterface.BUTTON_POSITIVE)
        assertTrue(library.history().isEmpty())
    }

    @Test
    fun clearFavoritesWaitsForConfirmation() {
        library.setFavorite(one, true)
        library.toggleFavoriteFolder("/books/attic")
        tap("pref_clear_favorites").press(DialogInterface.BUTTON_NEGATIVE)
        assertEquals(2, library.favoriteItems().size)
        tap("pref_clear_favorites").press(DialogInterface.BUTTON_POSITIVE)
        idleUntil("the favorites cleared and said so") { ShadowToast.getTextOfLatestToast() == context.getString(R.string.pref_cleared) }
        assertTrue(library.favoriteItems().isEmpty())
    }

    @Test
    fun clearBookmarksWaitsForConfirmation() {
        library.addBookmark(Bookmark(one.path, "one.cbz", 3, "", 1L, one.id))
        tap("pref_clear_bookmarks").press(DialogInterface.BUTTON_NEGATIVE)
        assertEquals(1, library.bookmarks().size)
        tap("pref_clear_bookmarks").press(DialogInterface.BUTTON_POSITIVE)
        assertTrue(library.bookmarks().isEmpty())
    }

    /** Taps [key] and waits for the dialog it opens after work off the main thread. */
    private fun tapLater(key: String): AlertDialog {
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        idle()
        val fragment = activity.supportFragmentManager
            .findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        val pref = fragment.findPreference<Preference>(key)!!
        val before = ShadowDialog.getLatestDialog()
        pref.onPreferenceClickListener!!.onPreferenceClick(pref)
        idleUntil("$key's dialog") { ShadowDialog.getLatestDialog() !== before }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    @Test
    fun clearCacheSaysWhatItFreesAndWaitsForConfirmation() {
        val thumb = File(context.cacheDir, "covers/a.png").apply { parentFile!!.mkdirs(); writeText("x") }
        val sizes = File(context.cacheDir, "page-sizes-by-id/0000000000000001-a.bin").apply { parentFile!!.mkdirs(); writeText("x") }
        library.setRead(one, true)
        val asked = tapLater("pref_clear_cache")
        assertTrue(asked.message().contains("kB"))
        asked.press(DialogInterface.BUTTON_NEGATIVE)
        assertTrue(thumb.exists())
        tapLater("pref_clear_cache").press(DialogInterface.BUTTON_POSITIVE)
        idleUntil("the cache cleared and said so") { !thumb.exists() && ShadowToast.getTextOfLatestToast() != null }
        assertFalse(thumb.exists())
        assertFalse(sizes.exists())
        assertEquals(context.getString(R.string.pref_cleared_cache), ShadowToast.getTextOfLatestToast())
        // Library data is not cache.
        assertTrue(library.isRead(one.id))
    }

    @Test
    fun clearLibraryDataNeedsItsBoxTickedAndKeepsStatisticsAndSettings() {
        prefs.filter = "sepia"
        library.setRead(one, true)
        library.addBookmark(Bookmark(one.path, "one.cbz", 3, "", 1L, one.id))
        library.setFolderLayout("/books/attic", minty.emanata.data.FolderLayout.Direction("rtl"))
        library.setFolderTallStrip("/books/strip", true)
        library.addReading(60, 4)
        val asked = tap("pref_clear_library")
        assertTrue(asked.message().contains("everything kept about your books and folders"))
        val clear = asked.getButton(DialogInterface.BUTTON_POSITIVE)
        assertFalse(clear.isEnabled)
        asked.findViewById<android.widget.CheckBox>(R.id.dialog_check)!!.performClick()
        assertTrue(clear.isEnabled)
        asked.press(DialogInterface.BUTTON_POSITIVE)
        idleUntil("the library data cleared and said so") { ShadowToast.getTextOfLatestToast() != null }
        assertFalse(library.isRead(one.id))
        assertTrue(library.bookmarks().isEmpty())
        assertNull(library.folderLayout("/books/attic"))
        assertNull(library.folderTallStrip("/books/strip"))
        assertEquals(60, library.stats().seconds)
        assertEquals(1, library.stats().books)
        assertEquals("sepia", prefs.filter)
    }

    /** Does [tap] while [one] is still on its way to be marked read, up to where the screen says [told]. */
    private fun whileMarkedRead(told: Int, tap: () -> Unit) {
        whileOnItsWay(AskedWrites.Kind.READ, "/net/s1/one.cbz", { Library(context).setRead(one, true) }, tap)
        assertTrue("what it waits for told", ShadowToast.showedToast(context.getString(R.string.op_waiting)))
        idleUntil("all told") { ShadowToast.getTextOfLatestToast() == context.getString(told) }
    }

    @Test
    fun aMarkStillOnItsWayIsClearedWithTheLibraryData() {
        whileMarkedRead(R.string.pref_cleared_library) {
            val asked = tap("pref_clear_library")
            asked.findViewById<android.widget.CheckBox>(R.id.dialog_check)!!.performClick()
            asked.press(DialogInterface.BUTTON_POSITIVE)
        }
        assertFalse(library.isRead(one.id))
    }

    @Test
    fun aStarStillOnItsWayIsClearedWithTheFavorites() {
        library.toggleFavoriteFolder("/books/attic")
        whileOnItsWay(AskedWrites.Kind.FAVORITES, "/net/s1/one.cbz", { library.setFavorite(one, true) }) {
            tap("pref_clear_favorites").press(DialogInterface.BUTTON_POSITIVE)
        }
        assertTrue(library.favoriteItems().isEmpty())
    }

    @Test
    fun theCacheIsClearedThoughSettingsClosesAtOnce() {
        val thumb = File(context.cacheDir, "covers/b.png").apply { parentFile!!.mkdirs(); writeText("x") }
        val asked = tapLater("pref_clear_cache")
        controller.closeRightAfter { asked.getButton(DialogInterface.BUTTON_POSITIVE).performClick() }
        idleUntil("the cache cleared") { !thumb.exists() }
    }

    @Test
    fun theLibraryDataIsClearedThoughSettingsClosesAtOnce() {
        library.setRead(one, true)
        val asked = tap("pref_clear_library")
        asked.findViewById<android.widget.CheckBox>(R.id.dialog_check)!!.performClick()
        controller.closeRightAfter { asked.getButton(DialogInterface.BUTTON_POSITIVE).performClick() }
        idleUntil("the library data cleared") { !library.isRead(one.id) }
    }

    @Test
    fun tappedTwiceEachAsksOnce() {
        for (key in listOf("pref_clear_cache", "pref_backup")) {
            controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
            idle()
            val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
            val pref = fragment.findPreference<Preference>(key)!!
            val before = ShadowDialog.getShownDialogs().size
            withIoBusy { repeat(2) { pref.onPreferenceClickListener!!.onPreferenceClick(pref) } }
            idleUntil("$key's dialog") { ShadowDialog.getShownDialogs().size > before }
            // What the taps handed over has ended by the time every thread is free for this.
            withIoBusy { }
            idle()
            assertEquals(key, 1, ShadowDialog.getShownDialogs().size - before)
            // Answered, it asks again.
            (ShadowDialog.getLatestDialog() as AlertDialog).press(DialogInterface.BUTTON_NEGATIVE)
            pref.onPreferenceClickListener!!.onPreferenceClick(pref)
            idleUntil("$key's dialog again") { ShadowDialog.getShownDialogs().size - before == 2 }
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun clearReadingStatisticsWaitsForConfirmationAndKeepsReadMarks() {
        library.setRead(one, true)
        library.addReading(60, 4)
        /** The question Clear in the statistics opens. */
        fun clear(): AlertDialog {
            tap("pref_stats").press(DialogInterface.BUTTON_NEUTRAL)
            return ShadowDialog.getLatestDialog() as AlertDialog
        }
        val canceled = clear()
        assertEquals(context.getString(R.string.confirm_clear_stats_title), canceled.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        canceled.press(DialogInterface.BUTTON_NEGATIVE)
        assertEquals(60, library.stats().seconds)
        clear().press(DialogInterface.BUTTON_POSITIVE)
        assertEquals(context.getString(R.string.pref_cleared), ShadowToast.getTextOfLatestToast())
        assertEquals(0, library.stats().seconds)
        assertEquals(0, library.stats().pages)
        assertEquals(0, library.stats().books)
        assertTrue(library.isRead(one.id))
    }

    @Test
    fun clearLibraryDataCanExportFirst() {
        library.setRead(one, true)
        val asked = tap("pref_clear_library")
        assertEquals(context.getString(R.string.confirm_clear_library_export), asked.getButton(DialogInterface.BUTTON_NEUTRAL).text.toString())
        asked.press(DialogInterface.BUTTON_NEGATIVE)
        assertTrue(library.isRead(one.id))
    }

    @Test
    fun resetAllSettingsKeepsAdjustmentsAndProgress() {
        prefs.filter = "sepia"
        library.setAdjustments(one, Adjustments(10, -5, 20))
        addHistory()

        val canceled = tap("pref_reset")
        assertTrue(canceled.message().contains("Per-book adjustments and reading progress are kept"))
        canceled.press(DialogInterface.BUTTON_NEGATIVE)
        assertEquals("sepia", prefs.filter)

        tap("pref_reset").press(DialogInterface.BUTTON_POSITIVE)
        assertEquals("none", prefs.filter)
        assertEquals(Adjustments(10, -5, 20), library.adjustmentsFor(one.id))
        assertEquals(7, library.pageFor(one.id))
    }

    /** The system makes the screen again where the language changes, which Robolectric's does not; elsewhere the app does. */
    @Test
    fun resetAllSettingsMakesTheScreenAgainUnlessTheLanguageDoes() {
        for ((tag, again) in listOf("system" to true, "pl" to false)) {
            Locales.apply(context, tag)
            val dialog = tap("pref_reset")
            val shown = controller.get()
            dialog.press(DialogInterface.BUTTON_POSITIVE)
            idle()
            assertEquals("system", Locales.chosen(context))
            assertEquals(tag, again, controller.get() !== shown)
        }
    }

    /** The device is in English, the app in Polish: its screens still are when the message shows. */
    @Test
    fun resetAllSettingsIsToldInTheLanguageItResetsTo() {
        Locales.apply(context, "pl")
        val dialog = tap("pref_reset")
        val shown = controller.get().resources
        @Suppress("DEPRECATION") // As the system does for the app's language.
        shown.updateConfiguration(Configuration(shown.configuration).apply { setLocale(Locale.forLanguageTag("pl")) }, shown.displayMetrics)
        assertEquals("Zresetowano ustawienia", controller.get().getString(R.string.pref_reset_done))
        ShadowToast.reset()
        dialog.press(DialogInterface.BUTTON_POSITIVE)
        assertEquals("Settings reset", ShadowToast.getTextOfLatestToast())
    }
}
