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
    fun translationUrlPointsToTheStringFile() {
        val q = query(Feedback.translationUrl(env, "fr-FR", "French (France)"))
        assertEquals("lang/French (France): ", q["title"])
        val body = q["body"]!!
        assertTrue(body, body.startsWith("**Language:** fr-FR (French (France))\n\n**App version:** Emanata 1.3 (release)\n\n## Changes\n"))
        assertTrue(body, body.trimEnd().endsWith(" " + Feedback.STRINGS_URL))
        assertFalse(body, body.contains("export", ignoreCase = true) || body.contains("attach", ignoreCase = true))
        val path = Feedback.STRINGS_URL.removePrefix("${Notices.SOURCE_URL}/blob/main/")
        assertTrue(path, File("../$path").isFile)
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
            Feedback.translationTitle("<Language>") to skeleton(Feedback.translationBody(env, "fr", "French")),
            template("translation.md")
        )
    }
}
