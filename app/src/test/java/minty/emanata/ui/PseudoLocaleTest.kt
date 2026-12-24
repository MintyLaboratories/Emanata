package minty.emanata.ui

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.preference.Preference
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screens in the debug build's pseudo-locales, on a phone and a tablet: en-XA, whose texts are accented,
 * in brackets and longer, as a translation's may be, and ar-XB, whose texts and layouts run right to left.
 * No text of the app may be cut or leave its place, and none may be plain English: that one is not in the resources.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PseudoLocaleTest : WholeTextsCase() {
    override fun looks(place: Place): List<Look> = LOCALES.flatMap { (language, locale) ->
        listOf(Look("$language, phone", "$locale-$PHONE"), Look("$language, tablet", "$locale-$TABLET"))
    }

    /** True for a text from the pseudo-locale's resources: in brackets, or with its words turned round. */
    override fun fromApp(text: CharSequence) = '[' in text || '\u202E' in text

    /** The mirrored one's letters are plain; the Language setting is named in each language. */
    override fun wrong(pref: Preference): List<String> =
        if ("[" !in pref.context.getString(R.string.settings)) emptyList()
        else listOfNotNull(pref.title.takeIf { pref.key != LanguageDialog.KEY }, pref.summary).mapNotNull(::plain).map { "\"$it\" is not from the resources" }

    /** The plain English in [text], a pseudo-locale's; null for none. Names, and the words en-XA adds for length, may be plain. */
    private fun plain(text: CharSequence?): String? =
        text?.let { WORD.findAll(it).map { w -> w.value }.filterNot { w -> w in ADDED || w in NAMES }.joinToString(" ").ifEmpty { null } }

    // ------------------------------------------------------------------ right to left

    @Test
    fun aRightToLeftLanguageMirrorsTheScreen() {
        RuntimeEnvironment.setQualifiers("ar-rXB-ldrtl-$PHONE")
        val activity = open(AboutActivity::class.java)
        assertEquals(View.LAYOUT_DIRECTION_RTL, activity.window.decorView.layoutDirection)
        val row = activity.findViewById<ViewGroup>(R.id.about_links).getChildAt(0)
        val title = row.findViewById<TextView>(R.id.title)
        assertEquals(android.view.Gravity.RIGHT, android.view.Gravity.getAbsoluteGravity(title.gravity, title.layoutDirection) and android.view.Gravity.HORIZONTAL_GRAVITY_MASK)
        assertTrue(activity.getDrawable(R.drawable.ic_back)!!.isAutoMirrored)
    }

    private companion object {
        val LOCALES = mapOf("long" to "en-rXA", "mirrored" to "ar-rXB-ldrtl")

        /** A word of plain letters, four or more: shorter ones are units and names' ends. */
        val WORD = Regex("[A-Za-z]{4,}")

        /** What en-XA adds to make a text longer. */
        val ADDED = "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fiveteen sixteen seventeen nineteen twenty".split(' ').toSet()

        /** Names, the same in every language: search sites, models, the version's build type. */
        val NAMES = setOf("League", "Comic", "Geeks", "ComicVine", "Grand", "Comics", "Database", "MangaUpdates", "AniList", "Goodreads", "waifu", "debug")
    }
}
