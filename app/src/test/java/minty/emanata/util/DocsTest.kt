package minty.emanata.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class DocsTest {

    /** The repository's top-level Markdown documents and the manual in docs/. */
    private val docs: List<File> by lazy {
        val files = File("..").listFiles { f -> f.name.endsWith(".md") }!!.toList() +
            File("../docs").listFiles { f -> f.name.endsWith(".md") }!!.toList()
        files.sortedBy { it.path }
    }

    /** Targets of the Markdown links and HTML image sources in [text] that point into the repository. */
    private fun localTargets(text: String): List<String> {
        val links = Regex("""\]\(([^)\s]+)\)""").findAll(text).map { it.groupValues[1] }
        val images = Regex("""<img [^>]*src="([^"]+)"""").findAll(text).map { it.groupValues[1] }
        return (links + images).filterNot { it.startsWith("https://") || it.startsWith("http://") || it.startsWith("#") }.toList()
    }

    @Test
    fun everyLocalLinkInTheDocsReachesAFile() {
        assertTrue(docs.map { it.name }.containsAll(listOf("README.md", "PRIVACY.md", "THIRD-PARTY-NOTICES.md", "development.md")))
        val broken = docs.flatMap { doc ->
            localTargets(doc.readText()).filterNot { File(doc.parentFile, it.substringBefore('#')).exists() }.map { "${doc.name}: $it" }
        }
        assertEquals(emptyList<String>(), broken)
    }

    /** The anchors GitHub gives [text]'s headings; a repeated one gets -1, -2 and so on. */
    private fun anchors(text: String): Set<String> {
        val seen = HashMap<String, Int>()
        return text.replace(Regex("(?ms)^```.*?^```"), "").lines().filter { it.matches(Regex("#{1,6} .*")) }.map { heading ->
            val title = heading.trimStart('#').replace(Regex("""\[([^\]]*)]\([^)]*\)"""), "$1").trim().lowercase(Locale.ROOT)
            val anchor = title.replace(Regex("""[^\p{L}\p{N}_ -]"""), "").replace(' ', '-')
            val before = seen.merge(anchor, 1, Int::plus)!! - 1
            if (before == 0) anchor else "$anchor-$before"
        }.toSet()
    }

    @Test
    fun everyLinkToASectionReachesItsHeading() {
        val sections = docs.flatMap { doc ->
            Regex("""]\(([^)\s#]*)#([^)\s]+)\)""").findAll(doc.readText()).map { Triple(doc, it.groupValues[1], it.groupValues[2]) }
                .filter { (_, file, _) -> file.isEmpty() || !file.startsWith("http") && file.endsWith(".md") }
        }
        assertTrue("${sections.size}", sections.size > 100)
        val broken = sections.filterNot { (doc, file, anchor) ->
            anchor in anchors((if (file.isEmpty()) doc else File(doc.parentFile, file)).readText())
        }.map { (doc, file, anchor) -> "${doc.name}: $file#$anchor" }
        assertEquals(emptyList<String>(), broken)
    }

    @Test
    fun theReadmeExplainsExactlyTheManifestsPermissions() {
        val asked = Regex("""<uses-permission\s+android:name="android\.permission\.(\w+)"""")
            .findAll(File("src/main/AndroidManifest.xml").readText()).map { it.groupValues[1] }.toSet()
        val rows = File("../README.md").readText().substringAfter("\n## Permissions\n").substringBefore("\n## ")
            .lines().filter { it.startsWith("| `") }
        val named = rows.flatMap { row -> Regex("`(\\w+)`").findAll(row.substring(1).substringBefore('|')).map { it.groupValues[1] } }
        assertTrue("$asked", "INTERNET" in asked)
        assertEquals(asked, named.toSet())
    }

    @Test
    fun theReadmeLinksEveryDocumentAndEveryManualPage() {
        val readme = localTargets(File("../README.md").readText())
        for (doc in listOf("PRIVACY.md", "SECURITY.md", "THIRD-PARTY-NOTICES.md")) assertTrue(doc, doc in readme)
        for (page in File("../docs").list { _, n -> n.endsWith(".md") }!!) assertTrue(page, "docs/$page" in readme)
    }
}
