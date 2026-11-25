package minty.emanata.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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
        assertTrue(docs.map { it.name }.containsAll(listOf("README.md", "ARCHITECTURE.md", "BUILDING.md", "PRIVACY.md", "THIRD-PARTY-NOTICES.md")))
        val broken = docs.flatMap { doc ->
            localTargets(doc.readText()).filterNot { File(doc.parentFile, it.substringBefore('#')).exists() }.map { "${doc.name}: $it" }
        }
        assertEquals(emptyList<String>(), broken)
    }

    @Test
    fun theReadmeLinksEveryDocumentAndTheManualLinksEveryPage() {
        val readme = localTargets(File("../README.md").readText())
        for (doc in listOf("BUILDING.md", "ARCHITECTURE.md", "PRIVACY.md", "THIRD-PARTY-NOTICES.md", "docs/README.md")) assertTrue(doc, doc in readme)
        val index = localTargets(File("../docs/README.md").readText())
        for (page in File("../docs").list { _, n -> n.endsWith(".md") && n != "README.md" }!!) assertTrue(page, page in index)
    }
}
