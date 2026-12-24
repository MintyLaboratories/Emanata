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
 * Read from the sources, which name each as `File(…cacheDir, NAME)`. Anything else done with these
 * folders fails too, but for handing one on under its own name ([otherUses]).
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

    /** Every source by file name, without comments. */
    private val sources = File("src/main/java").walk().filter { it.extension == "kt" }.map { it.name to withoutComments(it.readText()) }.toList()

    private fun withoutComments(text: String) = TOKEN.replace(text) { if (it.value.startsWith("/")) " " else it.value }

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

    /** The name before the round bracket that [at] is in, of the function called or declared there; null in none. */
    private fun functionAround(text: String, at: Int): String? {
        var depth = 0
        for (i in at - 1 downTo 0) when (text[i]) {
            ')', ']', '}' -> depth++
            '(', '[', '{' -> if (depth-- == 0) {
                return if (text[i] == '(') text.substring(maxOf(0, i - 100), i).takeLastWhile { it.isLetterOrDigit() || it == '_' } else null
            }
        }
        return null
    }

    /** The functions and classes in [texts] with a parameter named as one of the folders: that name, and theirs. */
    private fun taking(texts: List<String>): Set<Pair<String, String>> = texts.flatMap { text ->
        DECLARED.findAll(text).mapNotNull { found -> functionAround(text, found.range.first)?.let { found.groupValues[1] to it } }
    }.toSet()

    /**
     * The lines of [text] that use one of the folders in any way but these: `File(folder, NAME)`; a value
     * or parameter with the folder's own name; an argument for such a parameter, of a function in
     * [taking] (told by its name alone); a listing.
     */
    private fun otherUses(text: String, taking: Set<Pair<String, String>>): List<String> {
        val fine = HashSet<Int>()
        SITE.findAll(text).forEach { fine += it.groups[1]!!.range.first }
        DECLARED.findAll(text).forEach { fine += it.range.first }
        SAME_NAME.findAll(text).forEach { fine += listOf(it.range.first, it.groups[2]!!.range.first) }
        return MENTION.findAll(text).filter { found ->
            val name = found.groups[1]!!
            val before = text.substring(0, found.range.first).trimEnd().lastOrNull()
            val after = text.substring(found.range.last + 1).trimStart()
            val argument = (before == '(' || before == ',') && (after.startsWith(',') || after.startsWith(')'))
            name.range.first !in fine && !LISTED.matchesAt(after, 0) && !(argument && name.value to functionAround(text, found.range.first) in taking)
        }.map { found ->
            val at = found.groups[1]!!.range.first
            text.substring(text.lastIndexOf('\n', at) + 1).substringBefore('\n').trim()
        }.toList()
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
    fun nothingElseIsDoneWithTheseFolders() {
        val taking = taking(sources.map { it.second })
        val known = listOf(
            // Says which drive is full.
            "ModelImports.kt: if (!dir.mkdirs()) return ImportState.Failed(storing(context.noBackupFilesDir))",
            // Deleted at once.
            "LiveTheme.kt: val file = File.createTempFile(\"theme\", \".arsc\", context.cacheDir)",
            // Never deletes or opens as a book what is the app's own.
            "DropDialog.kt: return listOf(File(context.applicationInfo.dataDir), context.filesDir, context.cacheDir).none { dir ->",
            "ViewerActivity.kt: val own = listOfNotNull(dataDir, externalCacheDir?.parentFile).map { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }",
            // Asks whether a book lies in there.
            "ViewerActivity.kt: private fun handedIn(f: File): Boolean = f.absolutePath.startsWith(cacheDir.absolutePath + File.separator)",
            "ListActivity.kt: private fun isOwnCopy(path: String): Boolean = Transfer.isWithin(path, cacheDir.absolutePath)"
        )
        val found = sources.flatMap { (file, text) -> otherUses(text, taking).map { "$file: $it" } }
        assertEquals(known.sorted().joinToString("\n"), found.sorted().joinToString("\n"))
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
    }

    @Test
    fun anotherWayIntoAFolderIsSeen() {
        val fine = """
            class Store(private val cacheDir: File) {
                fun dirIn(cacheDir: File = app.cacheDir) = File(cacheDir, DIR)
                fun trim() = File(context?.cacheDir, "x")
            }
            val cacheDir = context!!.cacheDir // kept: File(it, "x")
            val a = Store(requireContext().cacheDir).dirIn(
                cacheDir
            )
            val b = dirIn(cacheDir = app.cacheDir)
            cacheDir.listFiles { f -> f.isFile }?.forEach { it.delete() }
            val c = "https://example.com" /* cacheDir.resolve("x") */
        """
        val taking = taking(listOf(fine))
        assertEquals(setOf("cacheDir" to "Store", "cacheDir" to "dirIn"), taking)
        assertEquals(emptyList<String>(), otherUses(withoutComments(fine), taking))
        val others = listOf(
            "cacheDir.resolve(\"x\")", "File(\"\$cacheDir/x\")", "File(\"\${context.cacheDir}/x\")", "context.noBackupFilesDir.toPath()",
            "createTempFile(\"a\", null, cacheDir)", "File(context.externalCacheDir ?: context.cacheDir, \"x\")",
            "context.cacheDir.let { File(it, \"x\") }", "with(cacheDir) { File(this, \"x\") }", "with(context) { cacheDir }",
            "val root by lazy { context.cacheDir }", "File(parent = cacheDir, child = \"x\")", "val root = context.cacheDir // why",
            "val root = context!!.cacheDir", "val root = context?.cacheDir", "val root: File get() = cacheDir", "fun root() = cacheDir",
            "val cacheDir = context.externalCacheDir ?: other", "val cacheDir = context.cacheDir.resolve(\"x\")", "val cacheDir = context.cacheDir\n    ?.resolve(\"x\")",
            "listOf(cacheDir).map { File(it, \"x\") }", "dirIn(context.noBackupFilesDir)", "context.getCacheDir()", "context.externalCacheDirs.first()"
        )
        val unseen = others.filter { otherUses(withoutComments("$it\nnext()\n"), taking).isEmpty() }
        assertEquals(emptyList<String>(), unseen)
    }

    private companion object {
        const val FOLDER = "cacheDir|noBackupFilesDir|externalCacheDirs?|codeCacheDir|get(?:Cache|NoBackupFiles|ExternalCache|CodeCache)Dirs?"

        /** What a folder is asked of, as `context.applicationContext.`. */
        const val OWNER = """(?:\w+(?:\(\))?(?:!!|\?)?\.)*"""

        /** Strings and characters, so that a comment is not looked for in them, and comments. */
        val TOKEN = Regex("\"\"\"[\\s\\S]*?\"\"\"|\"[^\"\\\\\n]*+(?:\\\\.[^\"\\\\\n]*+)*+\"|'(?:\\\\.|[^'\\\\\n])'|/\\*[\\s\\S]*?\\*/|//[^\n]*")

        val SITE = Regex("""\bFile\(\s*$OWNER($FOLDER)\s*,""")

        val LITERAL = Regex("\"[^\"$]+\"")

        val MENTION = Regex("""\b$OWNER($FOLDER)\b""")

        /** A parameter or value with a folder's name. */
        val DECLARED = Regex("""\b($FOLDER)\s*:\s*File\b""")

        /** A folder given to a value or parameter of its own name, and nothing more done to it. */
        val SAME_NAME = Regex("""\b($FOLDER)\b(?:\s*:\s*File)?\s*=\s*$OWNER(\1)\b(?=\s*[,)]|[ \t\r]*\n(?!\s*[.?!]))""")

        val LISTED = Regex("""\??\.\s*listFiles\b""")
    }
}
