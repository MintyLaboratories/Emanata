package minty.emanata.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLDecoder

class FeedbackTest {
    private val env = FeedbackEnv("1.3", "release", "14", 34, "Maker Phone", "1080x2400 @ 420 dpi", "en-US")

    /** The `title` and `body` query values of an issue [url], decoded. */
    private fun query(url: String): Map<String, String> {
        assertTrue(url, url.startsWith("${Notices.SOURCE_URL}/issues/new?"))
        return url.substringAfter('?').split('&').associate { p ->
            p.substringBefore('=') to URLDecoder.decode(p.substringAfter('='), "UTF-8")
        }
    }

    @Test
    fun bugUrlCarriesTitleAndFullEnvironment() {
        val q = query(Feedback.bugUrl(env))
        assertEquals("bug/", q["title"])
        assertTrue(q["body"]!!.startsWith(
            "**Environment:** Emanata 1.3 (release), Android 14 (API 34), Maker Phone, 1080x2400 @ 420 dpi, en-US\n\n## Steps\n1.\n2.\n"
        ))
        assertFalse(Feedback.bugUrl(env).contains('+') || Feedback.bugUrl(env).contains(' '))
    }

    @Test
    fun featureUrlHasOnlyTheVersions() {
        val q = query(Feedback.featureUrl(env))
        assertEquals("feat/", q["title"])
        assertTrue(q["body"]!!.startsWith("**Environment:** Emanata 1.3 (release), Android 14 (API 34)\n\n## Idea"))
        assertFalse(q["body"]!!.contains("Maker Phone"))
    }

    @Test
    fun translationInlinesSmallEditsAndAttachesLargeOnes() {
        val small = query(Feedback.translationUrl(env, "fr-FR", "French (France)", "{\"ok\": \"D'accord\"}"))
        assertEquals("lang/French (France): ", small["title"])
        assertTrue(small["body"]!!.startsWith("**Language:** fr-FR (French (France))\n\n**App version:** Emanata 1.3 (release)\n\n## Changes"))
        assertTrue(small["body"]!!.contains("```\n{\"ok\": \"D'accord\"}\n```"))

        val bigUrl = Feedback.translationUrl(env, "fr-FR", "French (France)", "x".repeat(Feedback.MAX_URL))
        assertTrue(bigUrl.length <= Feedback.MAX_URL)
        val big = query(bigUrl)["body"]!!
        assertTrue(big.endsWith(Feedback.ATTACH + "\n"))
        assertFalse(big.contains("xxx"))
    }

    @Test
    fun inlinedEditsKeepTheirBackticks() {
        val body = Feedback.translationBody(env, "de", "German", "a ``` b")
        assertTrue(body, body.contains("````\na ``` b\n````"))
    }

    /** [md] without front matter, each `**Label:** value` line cut to its label. */
    private fun skeleton(md: String): List<String> =
        md.replace("\r\n", "\n").let { if (it.startsWith("---\n")) it.substringAfter("\n---\n") else it }.trim().lines()
            .map { Regex("^(\\*\\*[^*]+:\\*\\*).*").find(it)?.groupValues?.get(1) ?: it }

    private fun template(name: String): Pair<String, List<String>> {
        val text = File("../.github/ISSUE_TEMPLATE/$name").readText()
        val title = Regex("(?m)^title: \"(.*)\"$").find(text)!!.groupValues[1]
        return title to skeleton(text)
    }

    @Test
    fun issueTemplatesMatchTheAppsBodies() {
        assertEquals(Feedback.BUG_TITLE to skeleton(Feedback.bugBody(env)), template("bug_report.md"))
        assertEquals(Feedback.FEATURE_TITLE to skeleton(Feedback.featureBody(env)), template("feature_request.md"))
        assertEquals(
            Feedback.translationTitle("<Language>") to skeleton(Feedback.translationBody(env, "fr", "French", null)),
            template("translation.md")
        )
    }
}
