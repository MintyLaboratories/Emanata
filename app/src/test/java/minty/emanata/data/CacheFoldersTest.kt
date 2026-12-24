package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.files.FileWork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Everything the app puts in its cache or no-backup folder is either emptied by Clear cache
 * ([BookCaches.clear]) or listed here with why not, so that no new folder grows unseen.
 *
 * Read from the sources, which name each as `File(…cacheDir, NAME)`; another way to a path in there
 * fails too ([OTHER_WAYS]). A folder handed on under another name is not followed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CacheFoldersTest {

    /** What Clear cache leaves alone. */
    private val kept = mapOf(
        "cache/calibration" to "the pages calibration times, one of each size",
        "cache/crop_src.png" to "the picture being cropped",
        "cache/incoming" to "the document another app handed in, while it is read",
        "cache/shader-programs" to "the AI shaders' compiled programs, one file for each chain",
        "cache/shared" to "the page and thumbnail last shared, deleted at start",
        "no-backup/ai-models" to "the user's models",
        "no-backup/calibration.json" to "what calibration found",
        "no-backup/calibration-skip.txt" to "the calibration the user kept",
        "no-backup/convert_rates.txt" to "how fast conversions ran, for estimates",
        "no-backup/page-times" to "how long AI pages took, for estimates",
        "no-backup/share-uploads" to "uploads to undo if they were cut off",
        "no-backup/tile-choices" to "tile sizes found for the AI models",
        "no-backup/untold-outcomes" to "how conversions ended, until shown"
    )

    /** Names worked out as the app runs: what stands for them here. */
    private val made = mapOf(
        "Thumbs.kt: focusFile(version)" to listOf(Thumbs.focusFile("1")),
        "App.kt: dir" to emptyList() // TEMP_DIRS: deletes, makes none
    )

    private val sources = File("src/main/java").walk().filter { it.extension == "kt" }.associate { it.name to it.readText() }

    /** The names given to files and folders right in the cache or no-backup folder in [text], the source of [file]; `?` before one that can't be told. */
    private fun namesIn(file: String, text: String): List<String> = SITE.findAll(text).flatMap { site ->
        val root = if (site.groupValues[1] == "noBackupFilesDir") "no-backup" else if (site.groupValues[1] == "cacheDir") "cache" else site.groupValues[1]
        val argument = argumentAt(text, site.range.last + 1)
        val constant = Regex("\\bconst val ${Regex.escape(argument)} = \"([^\"]+)\"").find(text)?.groupValues?.get(1)
        val names = when {
            LITERAL.matches(argument) -> listOf(argument.trim('"'))
            constant != null -> listOf(constant)
            else -> made["$file: $argument"] ?: listOf("? $file: $argument")
        }
        names.map { "$root/${it.substringBefore('/')}" }
    }.toList()

    /** The argument of a call in [text] that starts at [from], up to the comma or bracket that ends it. */
    private fun argumentAt(text: String, from: Int): String {
        var depth = 0
        for (i in from until text.length) when (text[i]) {
            '(' -> depth++
            ')' -> if (depth-- == 0) return text.substring(from, i).trim()
            ',' -> if (depth == 0) return text.substring(from, i).trim()
        }
        return text.substring(from)
    }

    @Test
    fun clearCacheEmptiesEveryFolderButThoseListed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FileWork.reset()
        val named = sources.flatMap { (file, text) -> namesIn(file, text) }.toSortedSet()
        assertTrue("$named", named.size > 20 && "cache/covers" in named)
        val roots = mapOf("cache" to context.cacheDir, "no-backup" to context.noBackupFilesDir)
        // Stores hold files, or a folder for each book: one of each in every folder.
        val probes = named.associateWith { name ->
            val at = File(roots[name.substringBefore('/')] ?: return@associateWith emptyList(), name.substringAfter('/'))
            val files = if ('.' in at.name) listOf(at) else listOf(File(at, "00000000000000aa-0.bin"), File(at, "00000000000000bb/0.bin"))
            files.onEach {
                it.parentFile!!.mkdirs()
                it.writeBytes(ByteArray(100))
            }
        }
        BookCaches.clear(context)
        val left = probes.filterValues { files -> files.all(File::exists) }.keys
        assertEquals("not emptied by BookCaches.clear", kept.keys.toSortedSet(), left.toSortedSet())
    }

    @Test
    fun noOtherWayLeadsIntoTheseFolders() {
        val found = sources.flatMap { (file, text) -> OTHER_WAYS.findAll(text).map { "$file: ${it.value.replace(Regex("\\s+"), " ")}" } }.toSortedSet()
        val known = sortedSetOf(
            "LiveTheme.kt: createTempFile(\"theme\", \".arsc\", context.cacheDir", // deleted at once
            "ViewerActivity.kt: cacheDir.absolutePath", // asks whether a book lies in there
            "ViewerActivity.kt: externalCacheDir?.parentFile" // the app's folder, never opened as a book
        )
        assertEquals(known, found)
    }

    @Test
    fun aNewFolderIsSeen() {
        val text = """
            private const val DIR = "new-store/inner"
            val a = File(File(context.cacheDir, DIR), "x")
            val b = File(app.noBackupFilesDir, "literal")
            val c = File(
                context.applicationContext.cacheDir, nameOf(book, 1)
            )
        """
        assertEquals(listOf("cache/new-store", "no-backup/literal", "cache/? New.kt: nameOf(book, 1)"), namesIn("New.kt", text))
        for (way in listOf("cacheDir.resolve(\"x\")", "File(\"\$cacheDir/x\")", "context.noBackupFilesDir.toPath()", "val root = context.cacheDir\n", "createTempFile(\"a\", null, cacheDir)")) {
            assertTrue(way, OTHER_WAYS.containsMatchIn(way))
        }
        assertTrue(!OTHER_WAYS.containsMatchIn("val cacheDir = context.cacheDir\nopen(file, cacheDir)\n"))
    }

    private companion object {
        const val FOLDER = "(?:cacheDir|noBackupFilesDir|externalCacheDir|codeCacheDir)"

        val SITE = Regex("\\bFile\\(\\s*(?:[\\w()]+\\.)*(cacheDir|noBackupFilesDir|externalCacheDir|codeCacheDir)\\s*,")

        val LITERAL = Regex("\"[^\"$]+\"")

        /** A path into the folders made without `File(folder, name)`, or a folder kept under another name. */
        val OTHER_WAYS = Regex(
            "\\b$FOLDER\\s*[?!]*\\.\\s*(?:resolve\\w*|toPath|toURI|toUri|path|absolutePath|canonicalPath|absoluteFile|canonicalFile|parentFile)\\b" +
                "|\\$\\{?(?:\\w+\\.)*$FOLDER\\b" +
                "|createTempFile\\([^)\\n]*\\b$FOLDER\\b" +
                "|\\b(?:val|var) (?!cacheDir\\b)\\w+(?:: File\\??)?(?: get\\(\\))? = (?:[\\w()]+\\.)*$FOLDER\\s*\\n"
        )
    }
}
