package minty.emanata.util

import android.app.Application
import android.icu.text.PluralRules
import android.icu.util.ULocale
import androidx.test.core.app.ApplicationProvider
import minty.emanata.BuildConfig
import minty.emanata.R
import minty.emanata.testing.Text
import minty.emanata.testing.Texts
import minty.emanata.testing.TranslationCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xmlpull.v1.XmlPullParser
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Every language shipped is whole ([TranslationCheck]) and offered everywhere; the English is ready to be translated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TranslationsTest {
    private val res = File("src/main/res")
    private val english = Texts.of(File(res, "values"))

    /** The plural categories the whole numbers of [tag] fall into, each to whether it stands for one number only. */
    private fun forms(tag: String): Map<String, Boolean> {
        val rules = PluralRules.forLocale(ULocale.forLanguageTag(tag))
        return ((0..1000) + listOf(1_000_000, 2_000_000)).groupBy { rules.select(it.toDouble()) }.mapValues { it.value.size == 1 }
    }

    private fun tagOf(folder: String) = folder.removePrefix("values-").let { if (it.startsWith("b+")) it.drop(2).replace('+', '-') else it.replace("-r", "-") }

    private val folders = res.listFiles { f -> f.name.startsWith("values-") && File(f, "strings.xml").exists() }.orEmpty().sorted()

    @Test
    fun everyLanguageShippedIsWhole() {
        val problems = folders.flatMap { folder ->
            val tag = tagOf(folder.name)
            TranslationCheck.problems(english, Texts.of(folder), forms(tag), partial = tag.startsWith("en-")).map { "$tag: $it" }
        }
        assertEquals("docs/translating.md", emptyList<String>(), problems)
    }

    @Test
    fun theSettingAndTheSystemOfferEveryLanguageShipped() {
        val tags = listOf("en-US") + folders.map { tagOf(it.name) }
        assertEquals("each needs a line in util/Languages.kt", emptyList<String>(), tags - Languages.known.map { it.tag }.toSet())
        assertEquals(tags.toSet(), BuildConfig.LANGUAGES.split(',').toSet())
        assertEquals(tags.toSet(), Languages.shipped.map { it.tag }.toSet())
        // The system has no name for the Pirate's code; the app's setting alone offers it.
        assertEquals("res/xml/locales_config.xml", tags.toSet() - "en-Qaaa", offered().toSet())
    }

    /** The languages `locales_config.xml` tells the system. */
    private fun offered(): List<String> {
        val parser = ApplicationProvider.getApplicationContext<Application>().resources.getXml(R.xml.locales_config)
        val out = ArrayList<String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "locale") out += parser.getAttributeValue("http://schemas.android.com/apk/res/android", "name")
        }
        return out
    }

    // ------------------------------------------------------------------ the check, on languages made up

    private val source = Texts.of(
        """<string name="app" translatable="false">App</string><string name="open">Open %1${'$'}s in ^1</string>
        <plurals name="files"><item quantity="one">%1${'$'}d file of %2${'$'}s</item><item quantity="other">%1${'$'}d files of %2${'$'}s</item></plurals>
        <plurals name="back"><item quantity="one">the file is back</item><item quantity="other">the %1${'$'}d files are back</item></plurals>"""
    )
    private val open = """<string name="open">^1 opens %1${'$'}s</string>"""

    /** Plural [name] with [forms], each written "category: text". */
    private fun plural(name: String, vararg forms: String) = "<plurals name=\"$name\">" +
        forms.joinToString("") { "<item quantity=\"${it.substringBefore(": ")}\">${it.substringAfter(": ")}</item>" } + "</plurals>"

    private val files = plural("files", "one: %2\$s: %1\$d x", "few: %2\$s: %1\$d y", "other: %2\$s: %1\$d z")
    private val back = plural("back", "one: x", "few: %1\$d y", "other: %1\$d z")

    /** One number is "one", some are "few". */
    private val made = mapOf("one" to true, "few" to false, "other" to false)

    private fun check(xml: String, forms: Map<String, Boolean> = made, partial: Boolean = false) = TranslationCheck.problems(source, Texts.of(xml), forms, partial)

    @Test
    fun aWholeLanguagePasses() {
        assertEquals(emptyList<String>(), check(open + files + back))
    }

    @Test
    fun aMissingLeftOverOrForbiddenTextFails() {
        assertEquals(listOf("open: missing"), check(files + back))
        assertEquals(emptyList<String>(), check(files + back, partial = true))
        assertEquals(listOf("closed: no such text in English"), check(open + files + back + "<string name=\"closed\">x</string>"))
        assertEquals(listOf("app: not to be translated"), check(open + files + back + "<string name=\"app\">x</string>"))
        assertEquals(listOf("list: an array, whose texts are strings of their own"), check("$open$files$back<string-array name=\"list\"><item>x</item></string-array>"))
        assertEquals(listOf("open: one text in English"), check(plural("open", "other: x") + files + back))
        assertEquals(listOf("back: a plural in English"), check("$open$files<string name=\"back\">x</string>"))
    }

    @Test
    fun aWrongPlaceholderFails() {
        fun open(text: String) = check("<string name=\"open\">$text</string>$files$back")
        assertEquals(listOf("open: placeholders [^1], not [%1\$s, ^1]"), open("^1"))
        assertEquals(listOf("open: placeholders [%1\$d, ^1], not [%1\$s, ^1]"), open("%1\$d ^1"))
        assertEquals(listOf("open: placeholders [%2\$s, ^1], not [%1\$s, ^1]"), open("%2\$s ^1"))
        assertEquals(listOf("open: placeholders [%1\$s, %1\$s, ^1], not [%1\$s, ^1]"), open("%1\$s %1\$s ^1"))
        assertEquals(listOf("open: markup [</b>, <b>], not []"), open("<b>%1\$s</b> ^1"))
        assertEquals(listOf("open: empty"), open(" "))
        assertEquals(listOf("open: an apostrophe without \\"), open("l'%1\$s ^1"))
        assertEquals(emptyList<String>(), open("l\\'%1\$s ^1"))
    }

    @Test
    fun aTextNotFormattedMayHoldAnyPercent() {
        val plain = Texts.of("<string name=\"size\" formatted=\"false\">100% is full</string>")
        assertEquals(emptyList<String>(), TranslationCheck.problems(plain, Texts.of("<string name=\"size\">x 100 % d</string>"), made))
    }

    @Test
    fun aPluralLackingAFormFails() {
        assertEquals(
            listOf("files: lacks the form \"few\"", "files: lacks the form \"other\""),
            check(open + plural("files", "one: %1\$d %2\$s") + back)
        )
        // A language without forms needs the one.
        assertEquals(emptyList<String>(), check(open + plural("files", "other: %1\$d %2\$s") + plural("back", "other: %1\$d"), mapOf("other" to false)))
    }

    @Test
    fun onlyAFormForOneNumberMayLeaveItOut() {
        assertEquals(listOf("back, few: placeholders [], not [%1\$d]"), check(open + files + plural("back", "one: x", "few: y", "other: %1\$d z")))
        // "one" stands for 21, 31 and so on too.
        assertEquals(listOf("back, one: placeholders [], not [%1\$d]"), check(open + files + back, made + ("one" to false)))
        // The English "one" leaves out the count alone.
        assertEquals(listOf("files, one: placeholders [%1\$d], not [%1\$d, %2\$s]"), check(open + plural("files", "one: %1\$d", "few: %1\$d %2\$s", "other: %1\$d %2\$s") + back))
    }

    @Test
    fun theFormsAreThoseOfWholeNumbers() {
        assertEquals(mapOf("one" to true, "other" to false), forms("en-US"))
        // Millions have a form of their own, which lint asks for too.
        assertEquals(mapOf("one" to true, "other" to false, "many" to false), forms("es"))
        assertEquals("0 and 1 are one", mapOf("one" to false, "other" to false, "many" to false), forms("fr"))
        assertEquals(mapOf("one" to true, "few" to false, "many" to false), forms("pl"))
        assertEquals(mapOf("one" to false, "few" to false, "many" to false), forms("uk"))
        assertEquals(mapOf("other" to false), forms("ja"))
    }

    // ------------------------------------------------------------------ the English

    /** Placeholders that say which is which, so a language may put them in another order. */
    @Test
    fun everyPlaceholderOfTheEnglishIsNumbered() {
        val bare = Regex("""%[-#+ 0,(]*\d*(\.\d+)?[a-zA-Z]""")
        assertEquals(emptyList<String>(), english.all.values.filter { t -> t.formatted && t.forms.values.any { bare.containsMatchIn(it.replace("%%", "")) } }.map { it.name })
    }

    /** The comment above a text says what each placeholder holds; it may stand above several texts. A plural's lone count needs none. */
    @Test
    fun everyPlaceholderOfTheEnglishIsExplained() {
        val placeholder = Regex("""%\d\$[ds]|\^\d""")
        val missing = listOf("strings.xml", "strings_color_picker.xml").flatMap { file ->
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(res, "values/$file")).documentElement.childNodes
            var comment = ""
            (0 until nodes.length).mapNotNull { i ->
                val node = nodes.item(i)
                if (node.nodeType == Node.COMMENT_NODE) comment = node.nodeValue
                (node as? Element)?.takeIf { text ->
                    val held = placeholder.findAll(text.textContent).map { it.value }.toSet()
                    val counts = text.tagName == "plurals" && held == setOf("%1${'$'}d")
                    text.getAttribute("translatable") != "false" && !counts && held.any { it !in comment }
                }?.getAttribute("name")
            }
        }
        assertEquals(emptyList<String>(), missing)
    }

    /** A number right before a noun needs a plural; units, "of" and shortened words do not. */
    @Test
    fun aCountedNounIsAPlural() {
        val counted = Regex("""%\d\${'$'}d ([a-zA-Z]+)""")
        val same = setOf("of", "s", "min", "h", "ms", "px", "pt", "dp", "MP", "p")
        val glued = english.all.values.filter { !it.plural && it.forms.values.any { s -> counted.findAll(s).any { m -> m.groupValues[1] !in same } } }
        assertEquals(emptyList<String>(), glued.map { it.name })
    }

    @Test
    fun everyEnglishPluralHasItsTwoForms() {
        val wrong = english.all.values.filter { it.plural && it.forms.keys != setOf("one", Text.OTHER) }
        assertEquals(emptyList<String>(), wrong.map { it.name })
        assertTrue(english.all.values.count { it.plural } > 100)
    }

    /** A list setting's choices are strings of their own: aapt2 gives an array no pseudo-locale, and a translator no comment. */
    @Test
    fun noArrayHoldsText() {
        assertEquals(emptyList<String>(), english.arrays)
    }
}
