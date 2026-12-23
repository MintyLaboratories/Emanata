package minty.emanata.util

import minty.emanata.testing.IcuRegex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The app's regexes use no syntax Android's ICU engine may refuse ([IcuRegex]): the JVM's takes it, so no other test would fail. */
class RegexSyntaxTest {

    /** A `Regex(` call: its pattern as a raw string (1) or a plain one (2), when it starts with a literal, and the end of that argument (3), when the literal is all of it. */
    private val call = Regex("\\bRegex\\(\\s*(?:(?:\"\"\"(.*?)\"\"\"(?!\")|\"((?:\\\\.|[^\"\\\\])*)\")(\\s*[,)])?)?", RegexOption.DOT_MATCHES_ALL)
    private val template = Regex("\\$(?:\\{[^\\}]*\\}|[A-Za-z_]\\w*)")

    /** The pattern [match] passes, its string templates read as "1" (a count or a letter alike); null when it is not one literal. */
    private fun pattern(match: MatchResult): String? {
        if (match.groups[3] == null) return null
        val raw = match.groups[1]?.value
        val plain = match.groups[2]?.value
        val text = raw ?: plain?.replace(Regex("\\\\(.)")) { it.groupValues[1].let { c -> if (c in "ntr") " " else c } } ?: return null
        return template.replace(text, "1")
    }

    @Test
    fun everyPatternInTheAppIsSyntaxAndroidTakes() {
        var checked = 0
        val problems = File("src/main/java").walk().filter { it.extension == "kt" }.flatMap { file ->
            val text = file.readText()
            val found = call.findAll(text).toList()
            checked += found.size
            found.flatMap { match ->
                val at = "${file.name}:${text.substring(0, match.range.first).count { it == '\n' } + 1}"
                val pattern = pattern(match)
                if (pattern == null) listOf("$at: not one literal, so not checked") else IcuRegex.problems(pattern).map { "$at: $it in $pattern" }
            } + Regex("\\.toRegex\\(|\\bPattern\\.compile\\(").findAll(text).map { "${file.name}: ${it.value} instead of Regex(…), so not checked" }
        }.toList()
        assertEquals(emptyList<String>(), problems)
        assertTrue("$checked patterns", checked > 50)
    }

    @Test
    fun theCheckTellsWhatAndroidRefuses() {
        // The pattern that crashed on the device is caught; quantifiers and quoting are not.
        assertTrue(IcuRegex.problems("\\[[^\\]]*]|\\{[^}]*}").isNotEmpty())
        assertTrue(IcuRegex.problems("a}").isNotEmpty())
        assertTrue(IcuRegex.problems("(?U)\\w+").isNotEmpty())
        assertTrue(IcuRegex.problems("\\p{javaLowerCase}").isNotEmpty())
        for (ok in listOf("\\d{2}", "\\d{2,}", "x{1,3}", "\\{a\\}", "\\Q{}\\E", "(?i)a", "(?:a)", "(?<n>a)", "\\p{L}")) {
            assertEquals(ok, emptyList<String>(), IcuRegex.problems(ok))
        }
    }

    @Test
    fun patternsAreReadFromTheSourceAsTheAppSeesThem() {
        fun read(source: String) = pattern(call.find(source)!!)
        assertEquals("\\{a\"\\}", read("Regex(\"\\\\{a\\\"\\\\}\")"))
        assertEquals("a\"{1}1", read("Regex(\n    \"\"\"a\"{\$COUNT}\${x.y}\"\"\")"))
        assertEquals("a", read("Regex(\"a\", RegexOption.IGNORE_CASE)"))
        assertEquals(null, read("Regex(name)"))
        // Joined to more, the part after the literal would go unread.
        assertEquals(null, read("Regex(\"a\" + \"}\")"))
        assertEquals(null, read("Regex(\"\"\"a\"\"\" + \"\"\"}\"\"\")"))
        assertEquals(null, read("Regex(\"a\" +\n    OTHER.pattern)"))
    }
}
