package minty.emanata.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The English texts keep to docs/translating.md: contractions, no space before a percent sign, On and Off. */
class EnglishTextTest {
    private val texts: List<String> = listOf("strings.xml", "strings_color_picker.xml").flatMap { file ->
        TEXT.findAll(File("src/main/res/values/$file").readText()).map { it.groupValues[1] }
    }

    private fun found(wrong: Regex) = texts.filter(wrong::containsMatchIn)

    @Test
    fun negativesAreContracted() = assertEquals(emptyList<String>(), found(Regex("""\b(can ?|(is|are|was|were|do|does|did|has|have|could|would|will|should) )not\b""", RegexOption.IGNORE_CASE)))

    @Test
    fun percentSignsFollowTheirNumber() = assertEquals(emptyList<String>(), found(Regex(""" %%""")))

    @Test
    fun switchesAreOnAndOff() = assertEquals(emptyList<String>(), found(Regex("""\b(en|dis)abled\b""", RegexOption.IGNORE_CASE)))

    private companion object {
        val TEXT = Regex("""<(?:string name|item quantity)="[^"]+"[^>]*>([^<]*)<""")
    }
}
