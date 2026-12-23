package minty.emanata.util

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The English texts keep to docs/translating.md: contractions, no space before a percent sign, On and Off, a closing period only after several sentences. */
class EnglishTextTest {
    /** Each text with its name; a plural's forms one by one. */
    private val texts: List<Pair<String, String>> = listOf("strings.xml", "strings_color_picker.xml").flatMap { file ->
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/values/$file")).documentElement
        fun all(tag: String) = root.getElementsByTagName(tag).let { found -> List(found.length) { found.item(it) as Element } }
        all("string").map { it.getAttribute("name") to it.textContent } +
            all("item").filter { it.hasAttribute("quantity") }.map { (it.parentNode as Element).getAttribute("name") to it.textContent }
    }

    private fun found(wrong: Regex) = texts.filter { wrong.containsMatchIn(it.second) }

    private val none = emptyList<Pair<String, String>>()

    @Test
    fun negativesAreContracted() = assertEquals(none, found(Regex("""\b(can ?|(is|are|was|were|do|does|did|has|have|could|would|will|should) )not\b""", RegexOption.IGNORE_CASE)))

    @Test
    fun percentSignsFollowTheirNumber() = assertEquals(none, found(Regex(""" %%""")))

    @Test
    fun switchesAreOnAndOff() = assertEquals(none, found(Regex("""\b(en|dis)abled\b""", RegexOption.IGNORE_CASE)))

    @Test
    fun severalSentencesEndWithAPeriod() = assertEquals(none, texts.filter { (_, text) -> SEVERAL.containsMatchIn(text) && !ENDED.containsMatchIn(text) })

    @Test
    fun oneSentenceEndsWithoutAPeriod() =
        assertEquals(none, texts.filter { (name, text) -> text.endsWith('.') && !SEVERAL.containsMatchIn(text) && name !in BESIDE_OTHERS && name !in NO_SENTENCE })

    private companion object {
        /** A sentence's end with another after it; "Loading… 40%" is one. */
        val SEVERAL = Regex("""([.!?][”)]?(\s|\\n)+[%^]|[.!?…][”)]?(\s|\\n)+\p{Lu})""")

        /** Ended; or with a placeholder last, whose text ends it. */
        val ENDED = Regex("""([.!?:][”)]?|%\d\$[sd]|\^\d)$""")

        /** One sentence, always shown beside others. */
        val BESIDE_OTHERS = setOf(
            "confirm_clear_missing_history_msg", "confirm_clear_missing_bookmarks_msg", "confirm_clear_missing_favorites_msg", "carry_over_still_there",
            "calibration_failed_hot", "calibration_failed_busy", "calibration_kept_previous", "calibration_kept_defaults",
            "ai_sizes_upscale", "ai_sizes_cleanup", "ai_sizes_cleanup_always", "ai_sizes_descreen",
            "cover_text_conversion_ppocr", "cover_text_ppocr_failed", "ai_builtin_how_jpeg", "ai_builtin_how_descreen"
        )

        /** Abbreviations, the parent folder, and the period itself. */
        val NO_SENTENCE = setOf("pages_count_short", "sort_accessed_short", "sort_length_short", "sort_direction_short", "picker_parent", "sentence_ended")
    }
}
